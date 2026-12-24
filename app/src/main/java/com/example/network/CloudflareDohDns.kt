package com.example.network

import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Resolves hostnames via Cloudflare DNS-over-HTTPS (1.1.1.1) JSON API with TTL caching,
 * in-flight request coalescing, a global circuit breaker, and automatic fallback to system DNS.
 */
class CloudflareDohDns(
    private val isEnabledProvider: () -> Boolean
) : Dns {

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long
    )

    private data class DohResolution(
        val addresses: List<InetAddress>,
        val minTtlSeconds: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val bypassedHosts = ConcurrentHashMap<String, Long>()
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<DohResolution?>>()
    private val consecutiveFailures = AtomicInteger(0)
    private val circuitOpenUntilMs = AtomicLong(0L)

    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .build()
    }

    fun invalidateAndBypassHost(hostname: String, bypassDurationMs: Long = 5 * 60_000L) {
        val clean = hostname.trim().lowercase()
        if (clean.isBlank()) return
        cache.remove(clean)
        bypassedHosts[clean] = System.currentTimeMillis() + bypassDurationMs
    }

    fun trimCache() {
        val now = System.currentTimeMillis()
        cache.entries.removeIf { it.value.expiresAtMs <= now }
        bypassedHosts.entries.removeIf { it.value <= now }
        if (cache.size > MAX_CACHE_ENTRIES / 2) {
            val dropCount = cache.size - (MAX_CACHE_ENTRIES / 2)
            cache.entries.sortedBy { it.value.expiresAtMs }.take(dropCount).forEach { cache.remove(it.key) }
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val normalized = hostname.trim().lowercase()
        if (!isEnabledProvider() || normalized == "1.1.1.1" || normalized == "cloudflare-dns.com") {
            return Dns.SYSTEM.lookup(hostname)
        }
        // Skip valid IPv4/IPv6 literals
        if (isIpLiteral(normalized)) {
            return Dns.SYSTEM.lookup(hostname)
        }

        val now = System.currentTimeMillis()
        if (circuitOpenUntilMs.get() > now) {
            return Dns.SYSTEM.lookup(hostname)
        }

        val bypassUntil = bypassedHosts[normalized]
        if (bypassUntil != null) {
            if (bypassUntil > now) return Dns.SYSTEM.lookup(hostname)
            bypassedHosts.remove(normalized)
        }

        val cached = cache[normalized]
        if (cached != null && cached.expiresAtMs > now && cached.addresses.isNotEmpty()) {
            return cached.addresses
        }

        // Coalesce concurrent lookups for the same hostname so only one DoH request hits 1.1.1.1
        val createdFuture = CompletableFuture<DohResolution?>()
        val existingFuture = inFlight.putIfAbsent(normalized, createdFuture)
        val resolved = if (existingFuture != null) {
            runCatching { existingFuture.get(4000, TimeUnit.MILLISECONDS) }.getOrNull()
        } else {
            try {
                val res = runCatching { queryCloudflareJson(hostname) }.getOrNull()
                if (res != null && res.addresses.isNotEmpty()) {
                    consecutiveFailures.set(0)
                    circuitOpenUntilMs.set(0L)
                } else {
                    val fails = consecutiveFailures.incrementAndGet()
                    if (fails >= CIRCUIT_FAILURE_THRESHOLD) {
                        circuitOpenUntilMs.set(System.currentTimeMillis() + CIRCUIT_COOLDOWN_MS)
                    }
                }
                createdFuture.complete(res)
                res
            } catch (t: Throwable) {
                val fails = consecutiveFailures.incrementAndGet()
                if (fails >= CIRCUIT_FAILURE_THRESHOLD) {
                    circuitOpenUntilMs.set(System.currentTimeMillis() + CIRCUIT_COOLDOWN_MS)
                }
                createdFuture.complete(null)
                null
            } finally {
                inFlight.remove(normalized, createdFuture)
            }
        }

        if (resolved != null && resolved.addresses.isNotEmpty()) {
            val ttlMs = resolved.minTtlSeconds.coerceIn(MIN_TTL_SEC, MAX_TTL_SEC) * 1000L
            if (cache.size >= MAX_CACHE_ENTRIES) {
                cache.entries.removeIf { it.value.expiresAtMs <= now }
                if (cache.size >= MAX_CACHE_ENTRIES) {
                    val toEvict = (MAX_CACHE_ENTRIES / 4).coerceAtLeast(1)
                    cache.entries
                        .sortedBy { it.value.expiresAtMs }
                        .take(toEvict)
                        .forEach { cache.remove(it.key) }
                }
            }
            cache[normalized] = CacheEntry(resolved.addresses, now + ttlMs)
            return resolved.addresses
        }

        return Dns.SYSTEM.lookup(hostname)
    }

    private fun queryCloudflareJson(hostname: String): DohResolution {
        val aResult = queryDnsRecord(hostname, "A", 1)
        if (aResult.addresses.isNotEmpty()) return aResult
        return queryDnsRecord(hostname, "AAAA", 28)
    }

    private fun queryDnsRecord(hostname: String, typeName: String, expectedType: Int): DohResolution {
        val encodedName = URLEncoder.encode(hostname.trim(), "UTF-8")
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$encodedName&type=$typeName",
            "https://[2606:4700:4700::1111]/dns-query?name=$encodedName&type=$typeName"
        )
        var lastResult = DohResolution(emptyList(), DEFAULT_TTL_SEC)
        for (url in endpoints) {
            val res = runCatching { executeDohQuery(url, expectedType) }.getOrNull()
            if (res != null && res.addresses.isNotEmpty()) return res
            if (res != null) lastResult = res
        }
        return lastResult
    }

    private fun executeDohQuery(url: String, expectedType: Int): DohResolution {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .get()
            .build()

        return bootstrapClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return DohResolution(emptyList(), DEFAULT_TTL_SEC)
            val source = response.body?.source() ?: return DohResolution(emptyList(), DEFAULT_TTL_SEC)
            val maxBytes = 64L * 1024L
            source.request(maxBytes)
            val body = source.buffer.readByteString(minOf(source.buffer.size, maxBytes)).utf8()
            if (body.isBlank()) return DohResolution(emptyList(), DEFAULT_TTL_SEC)
            val json = JSONObject(body)
            val answers = json.optJSONArray("Answer") ?: return DohResolution(emptyList(), DEFAULT_TTL_SEC)
            val list = mutableListOf<InetAddress>()
            var minTtl = Long.MAX_VALUE
            for (i in 0 until answers.length()) {
                val ans = answers.optJSONObject(i) ?: continue
                if (ans.optInt("type") == expectedType) {
                    val ip = ans.optString("data")
                    if (ip.isNotBlank()) {
                        runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { addr ->
                            list.add(addr)
                            val ttl = ans.optLong("TTL", DEFAULT_TTL_SEC)
                            if (ttl > 0L) minTtl = minOf(minTtl, ttl)
                        }
                    }
                }
            }
            val finalTtl = if (minTtl == Long.MAX_VALUE) DEFAULT_TTL_SEC else minTtl
            DohResolution(list, finalTtl)
        }
    }

    companion object {
        private const val MIN_TTL_SEC = 30L
        private const val MAX_TTL_SEC = 600L
        private const val DEFAULT_TTL_SEC = 120L
        private const val MAX_CACHE_ENTRIES = 256
        private const val CIRCUIT_FAILURE_THRESHOLD = 3
        private const val CIRCUIT_COOLDOWN_MS = 2 * 60_000L
        private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

        private fun isIpLiteral(host: String): Boolean {
            if (host.contains(':')) return true
            if (!IPV4_REGEX.matches(host)) return false
            return host.split('.').all { it.toIntOrNull() in 0..255 }
        }
    }
}
