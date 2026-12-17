package com.example.network

import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Resolves hostnames via Cloudflare DNS-over-HTTPS (1.1.1.1) JSON API with TTL caching
 * and automatic fallback to system DNS.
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

    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (!isEnabledProvider() || hostname == "1.1.1.1" || hostname == "cloudflare-dns.com") {
            return Dns.SYSTEM.lookup(hostname)
        }
        // Skip IP literals
        if (hostname.all { it.isDigit() || it == '.' } || hostname.contains(':')) {
            return Dns.SYSTEM.lookup(hostname)
        }

        val now = System.currentTimeMillis()
        val cached = cache[hostname]
        if (cached != null && cached.expiresAtMs > now && cached.addresses.isNotEmpty()) {
            return cached.addresses
        }

        val resolved = runCatching { queryCloudflareJson(hostname) }.getOrNull()
        if (resolved != null && resolved.addresses.isNotEmpty()) {
            val ttlMs = resolved.minTtlSeconds.coerceIn(MIN_TTL_SEC, MAX_TTL_SEC) * 1000L
            if (cache.size >= MAX_CACHE_ENTRIES) {
                cache.entries.removeIf { it.value.expiresAtMs <= now }
                if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
            }
            cache[hostname] = CacheEntry(resolved.addresses, now + ttlMs)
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
        val request = Request.Builder()
            .url("https://1.1.1.1/dns-query?name=$encodedName&type=$typeName")
            .header("Accept", "application/dns-json")
            .get()
            .build()

        return runCatching {
            bootstrapClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return DohResolution(emptyList(), DEFAULT_TTL_SEC)
                val body = response.body?.string() ?: return DohResolution(emptyList(), DEFAULT_TTL_SEC)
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
        }.getOrDefault(DohResolution(emptyList(), DEFAULT_TTL_SEC))
    }

    companion object {
        private const val MIN_TTL_SEC = 30L
        private const val MAX_TTL_SEC = 600L
        private const val DEFAULT_TTL_SEC = 120L
        private const val MAX_CACHE_ENTRIES = 256
    }
}
