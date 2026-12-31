package com.example.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.example.data.preferences.UdmSettings
import com.example.network.CloudflareDohDns
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.URI
import java.net.URLDecoder
import java.net.UnknownHostException
import java.util.Calendar
import kotlinx.coroutines.Job
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody

internal object DownloadNetworkProber {

    private val HLS_BW_REGEX = Regex("BANDWIDTH=(\\d+)")
    private val HLS_EXTINF_REGEX = Regex("#EXTINF:([0-9.]+)")
    private val DISP_RFC5987_REGEX = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
    private val DISP_QUOTED_REGEX = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)

    private val BLOCKED_REQUEST_HEADERS = hashSetOf(
        "host", "range", "if-range", "if-modified-since", "if-none-match",
        "accept-encoding", "content-length", "connection", "upgrade",
        "transfer-encoding", "keep-alive", "te", "trailer"
    )

    fun sanitizeHeaders(
        raw: Map<String, String>,
        includeDerivedOrigin: Boolean = true
    ): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val cleaned = buildMap {
            raw.forEach { (k, v) ->
                val low = k.trim().lowercase()
                if (v.isNotBlank() && low !in BLOCKED_REQUEST_HEADERS && !low.startsWith("sec-fetch-")) {
                    put(k.trim(), v.trim())
                }
            }
        }.toMutableMap()
        val hasOrigin = cleaned.keys.any { it.equals("Origin", ignoreCase = true) }
        if (includeDerivedOrigin && !hasOrigin) {
            val ref = cleaned.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
            deriveOrigin(ref)?.let { cleaned["Origin"] = it }
        }
        return cleaned
    }

    fun deriveOrigin(url: String): String? {
        if (url.isBlank()) return null
        return runCatching {
            val uri = URI(url.trim())
            val scheme = uri.scheme?.lowercase() ?: return@runCatching null
            if (scheme != "http" && scheme != "https") return@runCatching null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val portPart = if (uri.port > 0 &&
                !((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80))
            ) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        }.getOrNull()
    }

    fun buildSystemDnsClient(base: OkHttpClient): OkHttpClient =
        base.newBuilder().dns(Dns.SYSTEM).retryOnConnectionFailure(true).build()

    fun isConnectOrDnsFailure(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is ConnectException || cur is UnknownHostException || cur is NoRouteToHostException) {
                return true
            }
            val msg = cur.message.orEmpty()
            if (msg.contains("Failed to connect", ignoreCase = true) ||
                msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("Network is unreachable", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun bypassDohForUrl(client: OkHttpClient, url: String) {
        val doh = client.dns as? CloudflareDohDns ?: return
        val host = runCatching { URI(url).host }.getOrNull() ?: return
        doh.invalidateAndBypassHost(host)
    }

    fun probeDownloadMetadata(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient
    ): DownloadMetadataProbe {
        val safeHeaders = sanitizeHeaders(headers)
        val cleanLower = url.lowercase().substringBefore('?').substringBefore('#')
        val isDashUrl = cleanLower.endsWith(".mpd")
        if (isDashUrl) {
            val dashProbe = probeDashMetadata(url, safeHeaders, client)
                ?: if (client.proxy == null && client.dns is CloudflareDohDns) {
                    bypassDohForUrl(client, url)
                    probeDashMetadata(url, safeHeaders, buildSystemDnsClient(client))
                } else null
            if (dashProbe != null) {
                return dashProbe
            }
        }
        val isHlsUrl = cleanLower.endsWith(".m3u8")
        if (isHlsUrl) {
            val hlsProbe = probeHlsMetadata(url, safeHeaders, client)
                ?: if (client.proxy == null && client.dns is CloudflareDohDns) {
                    bypassDohForUrl(client, url)
                    probeHlsMetadata(url, safeHeaders, buildSystemDnsClient(client))
                } else null
            if (hlsProbe != null && hlsProbe.contentLength > 0L) {
                return hlsProbe
            }
        }
        var probe = probeServer(url, safeHeaders, client)
        if (probe.contentLength <= 0L && probe.responseHeaders.isEmpty() &&
            client.proxy == null && client.dns is CloudflareDohDns
        ) {
            bypassDohForUrl(client, url)
            probe = probeServer(url, safeHeaders, buildSystemDnsClient(client))
        }
        val ctype = probe.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value?.lowercase().orEmpty()
        if (ctype.contains("dash+xml")) {
            val dashProbe = probeDashMetadata(url, safeHeaders, client)
            if (dashProbe != null) {
                return dashProbe
            }
        }
        val isHls = isHlsUrl || isDashUrl || ctype.contains("mpegurl") || ctype.contains("dash+xml")
        if (isHls && !isDashUrl && probe.contentLength <= 0L) {
            val hlsProbe = probeHlsMetadata(url, safeHeaders, client)
            if (hlsProbe != null) {
                return hlsProbe
            }
        }
        return DownloadMetadataProbe(
            contentLength = probe.contentLength,
            acceptRanges = probe.acceptRanges,
            etag = probe.etag,
            suggestedName = probe.suggestedName,
            isHls = isHls,
            responseHeaders = probe.responseHeaders,
            lastModified = probe.lastModified
        )
    }

    fun probeHlsMetadata(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient
    ): DownloadMetadataProbe? {
        return runCatching {
            val req = Request.Builder().url(url).get().apply {
                headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }.build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = readBoundedUtf8(resp.body, maxBytes = 2 * 1024 * 1024) ?: return null
                if (!body.contains("#EXTM3U")) return null

                var totalDuration = 0.0
                var bandwidth = 1_600_000L

                when (val parsed = com.maglev.engine.httpdl.MaglevHlsParser.parse(body, url)) {
                    is com.maglev.engine.httpdl.MaglevHlsParser.ParseResult.Ok -> when (val doc = parsed.doc) {
                        is com.maglev.engine.httpdl.MaglevHlsParser.Doc.MediaDoc -> {
                            totalDuration = doc.plan.durationSec
                        }
                        is com.maglev.engine.httpdl.MaglevHlsParser.Doc.MasterDoc -> {
                            val best = doc.master.variants.maxWithOrNull(
                                compareBy({ it.height ?: 0 }, { it.bandwidth })
                            )
                            if (best != null) {
                                if (best.bandwidth > 0L) bandwidth = best.bandwidth
                                val subReq = Request.Builder().url(best.uri).get().apply {
                                    headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
                                }.build()
                                client.newCall(subReq).execute().use { subResp ->
                                    if (subResp.isSuccessful) {
                                        val subBody = readBoundedUtf8(subResp.body, maxBytes = 2 * 1024 * 1024).orEmpty()
                                        val subParsed = com.maglev.engine.httpdl.MaglevHlsParser.parse(subBody, best.uri)
                                        if (subParsed is com.maglev.engine.httpdl.MaglevHlsParser.ParseResult.Ok &&
                                            subParsed.doc is com.maglev.engine.httpdl.MaglevHlsParser.Doc.MediaDoc
                                        ) {
                                            totalDuration = subParsed.doc.plan.durationSec
                                        }
                                    }
                                }
                            }
                        }
                    }
                    is com.maglev.engine.httpdl.MaglevHlsParser.ParseResult.Err -> {
                        // Fall back to duration estimation if live playlist without #EXT-X-ENDLIST
                        HLS_BW_REGEX.find(body)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { bandwidth = it }
                        for (match in HLS_EXTINF_REGEX.findAll(body)) {
                            totalDuration += match.groupValues[1].toDoubleOrNull() ?: 0.0
                        }
                    }
                }

                val estimatedSize = if (totalDuration > 0.0) {
                    (totalDuration * (bandwidth / 8.0)).toLong().coerceAtLeast(512L * 1024L)
                } else -1L

                DownloadMetadataProbe(
                    contentLength = estimatedSize,
                    acceptRanges = true,
                    etag = resp.header("ETag") ?: "",
                    suggestedName = null,
                    isHls = true,
                    responseHeaders = buildMap {
                        for (i in 0 until resp.headers.size) {
                            put(resp.headers.name(i), resp.headers.value(i))
                        }
                    }
                )
            }
        }.getOrNull()
    }

    fun probeDashMetadata(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient
    ): DownloadMetadataProbe? {
        return runCatching {
            val req = Request.Builder().url(url).get().apply {
                headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }.build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = readBoundedUtf8(resp.body, maxBytes = 2 * 1024 * 1024) ?: return null
                if (!body.contains("<MPD", ignoreCase = true)) return null
                val parsed = DashManifestParser.parse(url, body)
                val bestVideo = DashManifestParser.selectVideoRepresentation(parsed.videoRepresentations, "Best")
                val bestAudio = DashManifestParser.selectAudioRepresentation(parsed.audioRepresentations, "")
                val totalBandwidth = (bestVideo?.bandwidth ?: 0L) + (bestAudio?.bandwidth ?: 0L)
                val estimatedSize = if (!parsed.isLive && parsed.durationSec > 0.0 && totalBandwidth > 0L) {
                    (parsed.durationSec * (totalBandwidth / 8.0)).toLong().coerceAtLeast(256L * 1024L)
                } else {
                    -1L
                }
                DownloadMetadataProbe(
                    contentLength = estimatedSize,
                    acceptRanges = !parsed.isLive,
                    etag = resp.header("ETag") ?: "",
                    suggestedName = null,
                    isHls = true,
                    responseHeaders = buildMap {
                        for (i in 0 until resp.headers.size) {
                            put(resp.headers.name(i), resp.headers.value(i))
                        }
                    }
                )
            }
        }.getOrNull()
    }

    private fun readBoundedUtf8(body: ResponseBody?, maxBytes: Int): String? {
        val stream = body?.byteStream() ?: return null
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        stream.use { input ->
            while (total < maxBytes) {
                val read = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (read == -1) break
                out.write(buf, 0, read)
                total += read
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    fun probeServer(
        url: String,
        headers: Map<String, String>,
        httpClient: OkHttpClient,
        parentJob: Job? = null,
        allowPlainGetFallbackOn403: Boolean = false
    ): ProbeResult {
        val isSigned = com.example.network.HttpCompatibility.isSignedMediaUrl(url)
        val mergedHeaders = com.example.network.HttpCompatibility.mergeLiveCookiesForUrl(url, headers)
        val hasExplicitOrigin = mergedHeaders.keys.any { it.equals("Origin", ignoreCase = true) }
        val safeHeaders = sanitizeHeaders(mergedHeaders, includeDerivedOrigin = !isSigned)
        val hadCookie = safeHeaders.keys.any { it.equals("Cookie", ignoreCase = true) && !safeHeaders[it].isNullOrBlank() }
        val hadReferer = safeHeaders.keys.any { it.equals("Referer", ignoreCase = true) && !safeHeaders[it].isNullOrBlank() }
        val hadOrigin = safeHeaders.keys.any { it.equals("Origin", ignoreCase = true) && !safeHeaders[it].isNullOrBlank() }

        val headReq = Request.Builder().url(url).head().apply {
            safeHeaders.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            header("Accept-Encoding", "identity")
        }.build()

        val headCall = httpClient.newCall(headReq)
        val headCancelHandle = parentJob?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { headCall.cancel() }
        }
        try {
            val headOutcome = runCatching {
                headCall.execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403 || resp.code == 404 || resp.code == 405 || resp.code == 410) {
                        // Many signed CDNs reject HEAD while allowing GET Range requests; fall through to GET probe.
                        return@use null
                    }
                    if (resp.isSuccessful) {
                        val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        val ranges = resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                        val etag = resp.header("ETag") ?: ""
                        val lastMod = resp.header("Last-Modified") ?: ""
                        val disp = resp.header("Content-Disposition")
                        val name = parseContentDispositionFileName(disp)
                        val respMap = buildMap {
                            for (i in 0 until resp.headers.size) {
                                put(resp.headers.name(i), resp.headers.value(i))
                            }
                        }
                        if (len > 0L && ranges) return@use ProbeResult(len, true, etag, name, respMap, lastMod, httpCode = resp.code)
                    }
                    null
                }
            }.getOrNull()
            if (headOutcome != null) return headOutcome
        } finally {
            headCancelHandle?.dispose()
        }

        if (parentJob?.isCancelled == true) {
            return ProbeResult(-1L, false, "", null, probeFailed = true)
        }

        val rangeReq = Request.Builder().url(url)
            .apply {
                safeHeaders.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }
            .header("Range", "bytes=0-0")
            .header("Accept-Encoding", "identity")
            .build()

        val rangeCall = httpClient.newCall(rangeReq)
        val rangeCancelHandle = parentJob?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { rangeCall.cancel() }
        }
        val rangeResult = try {
            runCatching {
                rangeCall.execute().use { resp ->
                    val respMap = buildMap {
                        for (i in 0 until resp.headers.size) {
                            put(resp.headers.name(i), resp.headers.value(i))
                        }
                    }
                    if (!resp.isSuccessful && resp.code != 206 && resp.code != 416) {
                        val diagnosis = if (resp.code == 401 || resp.code == 403 || resp.code == 410) {
                            val snippet = com.example.network.HttpCompatibility.readBoundedErrorSnippet(resp.body)
                            com.example.network.HttpCompatibility.classifyHttpForbidden(
                                httpCode = resp.code,
                                requestUrl = url,
                                hadRange = true,
                                hadCookie = hadCookie,
                                hadReferer = hadReferer,
                                hadOrigin = hadOrigin,
                                responseHeaders = respMap,
                                bodySnippet = snippet
                            )
                        } else null
                        return@use ProbeResult(
                            contentLength = -1L,
                            acceptRanges = false,
                            etag = "",
                            suggestedName = null,
                            responseHeaders = respMap,
                            probeFailed = true,
                            httpCode = resp.code,
                            accessDiagnosis = diagnosis
                        )
                    }
                    val cr = resp.header("Content-Range")
                    val crDetails = DownloadHelpers.parseContentRangeDetails(cr)
                    val total = crDetails.total
                        ?: resp.header("Content-Length")?.toLongOrNull()
                        ?: -1L
                    val validPartialRange = resp.code == 206 &&
                        crDetails.start == 0L &&
                        (crDetails.end == null || crDetails.end >= crDetails.start) &&
                        (crDetails.total == null || crDetails.total > 0L)
                    val acceptRanges = validPartialRange ||
                        (resp.code != 206 && resp.header("Accept-Ranges")?.contains("bytes", true) == true)
                    val disp = resp.header("Content-Disposition")
                    val name = parseContentDispositionFileName(disp)
                    ProbeResult(
                        contentLength = total,
                        acceptRanges = acceptRanges,
                        etag = resp.header("ETag") ?: "",
                        suggestedName = name,
                        responseHeaders = respMap,
                        lastModified = resp.header("Last-Modified") ?: "",
                        probeFailed = false,
                        httpCode = resp.code
                    )
                }
            }.getOrDefault(ProbeResult(-1L, false, "", null, probeFailed = true))
        } finally {
            rangeCancelHandle?.dispose()
        }

        val shouldTryPlainGet = rangeResult.probeFailed &&
            parentJob?.isCancelled != true &&
            !com.example.network.HttpCompatibility.hasExpiredTimestampInUrl(url) &&
            (
                (allowPlainGetFallbackOn403 && (rangeResult.httpCode == 403 || rangeResult.httpCode == 416)) ||
                    rangeResult.accessDiagnosis?.category == com.example.network.HttpCompatibility.HttpAccessCategory.RANGE_NOT_ALLOWED
            )
        if (!shouldTryPlainGet) return rangeResult

        val plainHeaders = if (!hasExplicitOrigin) {
            safeHeaders.filterKeys { !it.equals("Origin", ignoreCase = true) }
        } else {
            safeHeaders
        }
        val plainReq = Request.Builder().url(url).get()
            .apply {
                plainHeaders.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }
            .build()
        val plainCall = httpClient.newCall(plainReq)
        val plainCancelHandle = parentJob?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { plainCall.cancel() }
        }
        return try {
            runCatching {
                plainCall.execute().use { resp ->
                    val respMap = buildMap {
                        for (i in 0 until resp.headers.size) {
                            put(resp.headers.name(i), resp.headers.value(i))
                        }
                    }
                    if (!resp.isSuccessful) {
                        val diagnosis = if (resp.code == 401 || resp.code == 403 || resp.code == 410) {
                            val snippet = com.example.network.HttpCompatibility.readBoundedErrorSnippet(resp.body)
                            com.example.network.HttpCompatibility.classifyHttpForbidden(
                                httpCode = resp.code,
                                requestUrl = url,
                                hadRange = false,
                                hadCookie = hadCookie,
                                hadReferer = hadReferer,
                                hadOrigin = plainHeaders.keys.any { it.equals("Origin", ignoreCase = true) },
                                responseHeaders = respMap,
                                bodySnippet = snippet
                            )
                        } else null
                        return@use rangeResult.copy(
                            httpCode = resp.code,
                            responseHeaders = respMap,
                            accessDiagnosis = diagnosis ?: rangeResult.accessDiagnosis
                        )
                    }
                    val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val disp = resp.header("Content-Disposition")
                    val name = parseContentDispositionFileName(disp)
                    ProbeResult(
                        contentLength = total,
                        acceptRanges = false,
                        etag = resp.header("ETag") ?: "",
                        suggestedName = name,
                        responseHeaders = respMap,
                        lastModified = resp.header("Last-Modified") ?: "",
                        probeFailed = false,
                        httpCode = resp.code
                    )
                }
            }.getOrDefault(rangeResult)
        } finally {
            plainCancelHandle?.dispose()
        }
    }

    fun parseContentDispositionFileName(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        return com.maglev.engine.httpdl.MaglevContentDisposition.parseFilename(disposition)
    }

    fun isAnyNetworkConnected(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    fun isCurrentlyOnMeteredNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    fun checkEnvironmentGuards(context: Context, settings: UdmSettings, itemWifiOnly: Boolean = false): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = cm?.activeNetwork
        val caps = cm?.getNetworkCapabilities(activeNetwork)
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (activeNetwork == null || caps == null || !hasInternet) {
            return "No internet connection"
        }
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

        if ((itemWifiOnly || settings.networkMode == "Wi-Fi only") && !isWifi) {
            return "Waiting for Wi-Fi"
        }
        if (settings.networkMode == "Unmetered only" && !isUnmetered) {
            return "Waiting for unmetered network"
        }

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        val charging = bm?.isCharging == true
        if (settings.onlyWhenCharging && !charging) {
            return "Waiting for charger"
        }
        if (pct in 1 until settings.pauseBelowBatteryPct && !charging) {
            return "Paused: battery below ${settings.pauseBelowBatteryPct}%"
        }

        if (settings.schedulingEnabled && !isWithinSchedule(settings.scheduleStartTime, settings.scheduleEndTime)) {
            return "Scheduled for ${settings.scheduleStartTime}–${settings.scheduleEndTime}"
        }
        return null
    }

    fun isWithinSchedule(start: String, end: String): Boolean {
        val now = Calendar.getInstance()
        val curMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val sMin = parseMinutes(start) ?: return true
        val eMin = parseMinutes(end) ?: return true
        return if (sMin <= eMin) curMin in sMin..eMin else (curMin >= sMin || curMin <= eMin)
    }

    private fun parseMinutes(hhmm: String): Int? {
        val parts = hhmm.split(':')
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        return h * 60 + m
    }
}
