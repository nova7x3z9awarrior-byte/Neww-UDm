package com.example.network

import java.net.InetAddress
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
        if (!resolved.isNullOrEmpty()) {
            cache[hostname] = CacheEntry(resolved, now + 120_000L)
            return resolved
        }

        return Dns.SYSTEM.lookup(hostname)
    }

    private fun queryCloudflareJson(hostname: String): List<InetAddress> {
        val list = mutableListOf<InetAddress>()
        list.addAll(queryDnsRecord(hostname, "A", 1))
        if (list.isEmpty()) {
            list.addAll(queryDnsRecord(hostname, "AAAA", 28))
        }
        return list
    }

    private fun queryDnsRecord(hostname: String, typeName: String, expectedType: Int): List<InetAddress> {
        val request = Request.Builder()
            .url("https://1.1.1.1/dns-query?name=$hostname&type=$typeName")
            .header("Accept", "application/dns-json")
            .get()
            .build()

        return runCatching {
            bootstrapClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val body = response.body?.string() ?: return emptyList()
                val json = JSONObject(body)
                val answers = json.optJSONArray("Answer") ?: return emptyList()
                val list = mutableListOf<InetAddress>()
                for (i in 0 until answers.length()) {
                    val ans = answers.optJSONObject(i) ?: continue
                    if (ans.optInt("type") == expectedType) {
                        val ip = ans.optString("data")
                        if (ip.isNotBlank()) {
                            runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { list.add(it) }
                        }
                    }
                }
                list
            }
        }.getOrDefault(emptyList())
    }
}
