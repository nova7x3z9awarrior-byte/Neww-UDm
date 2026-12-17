package com.example.browser

import com.example.data.preferences.SearchSourceItem
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

enum class MediaCategory(val label: String) {
    VIDEO("Video"),
    IMAGE("Image"),
    AUDIO("Audio"),
    OTHER("Other")
}

data class SubtitleTrack(
    val url: String,
    val label: String,
    val language: String = "en",
    val mimeType: String = "text/vtt"
)

data class DetectedMediaItem(
    val id: String,
    val name: String,
    val url: String,
    val pageUrl: String,
    val category: MediaCategory,
    val format: String,
    val resolution: String = "",
    val bandwidth: Long = 0L,
    val sizeBytes: Long = -1L,
    val headers: Map<String, String> = emptyMap(),
    val isHls: Boolean = false,
    val isDash: Boolean = false,
    val subtitles: List<SubtitleTrack> = emptyList(),
    val detectedAt: Long = System.currentTimeMillis()
)

class MediaExtractorEngine(
    private val clientProvider: () -> OkHttpClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tabMediaMap = ConcurrentHashMap<String, MutableList<DetectedMediaItem>>()
    private val tabSubtitlesMap = ConcurrentHashMap<String, MutableList<SubtitleTrack>>()
    private val probedUrls = ConcurrentHashMap<String, Boolean>()

    private val _mediaByTab = MutableStateFlow<Map<String, List<DetectedMediaItem>>>(emptyMap())
    val mediaByTab: StateFlow<Map<String, List<DetectedMediaItem>>> = _mediaByTab.asStateFlow()

    fun clearForTab(tabId: String) {
        tabMediaMap.remove(tabId)
        tabSubtitlesMap.remove(tabId)
        probedUrls.keys.removeIf { it.startsWith("$tabId|") }
        emitUpdate()
    }

    fun getMediaForTab(tabId: String): List<DetectedMediaItem> =
        sortDetectedMedia(tabMediaMap[tabId]?.toList() ?: emptyList())

    fun getSubtitlesForTab(tabId: String): List<SubtitleTrack> =
        tabSubtitlesMap[tabId]?.toList().orEmpty()

    private fun isSourceEnabled(sources: List<SearchSourceItem>, keyword: String): Boolean {
        if (sources.isEmpty()) return true
        return sources.firstOrNull { it.name.contains(keyword, ignoreCase = true) }?.enabled ?: true
    }

    fun inspectNetworkRequest(
        tabId: String,
        url: String,
        pageUrl: String,
        headers: Map<String, String>,
        searchSources: List<SearchSourceItem> = emptyList(),
        subtitlesEnabled: Boolean = true
    ) {
        if (url.startsWith("data:") || url.startsWith("blob:") || url.length < 10) return
        val lower = url.lowercase()
        val path = lower.substringBefore('?')

        if (subtitlesEnabled && (path.endsWith(".vtt") || path.endsWith(".srt"))) {
            val subMime = if (path.endsWith(".srt")) "application/x-subrip" else "text/vtt"
            val name = path.substringAfterLast('/').ifBlank { "Subtitles" }
            addSubtitleForTab(tabId, SubtitleTrack(url = url, label = name, mimeType = subMime))
            return
        }

        // Ignore individual HLS transport chunks if they look like numbered segments
        if (isLikelyHlsSegment(lower) && hasHlsInTab(tabId)) return

        val detected = classifyUrl(url, pageUrl, headers)
        if (detected == null) {
            // Extensionless CDN stream check when "Direct Media Headers" is enabled
            if (isSourceEnabled(searchSources, "Direct Media Headers") && isExtensionlessMediaCandidate(lower)) {
                val probeKey = "$tabId|$url"
                if (probedUrls.putIfAbsent(probeKey, true) == null) {
                    scope.launch { probeExtensionlessStream(tabId, url, pageUrl, headers) }
                }
            }
            return
        }

        if (!isCategoryAndFormatAllowed(detected, searchSources)) return

        if (detected.isHls) {
            val probeKey = "$tabId|$url"
            if (probedUrls.putIfAbsent(probeKey, true) == null) {
                addOrUpdateItem(tabId, detected)
                scope.launch { expandHlsPlaylist(tabId, detected, subtitlesEnabled) }
            }
        } else if (detected.isDash) {
            val probeKey = "$tabId|$url"
            if (probedUrls.putIfAbsent(probeKey, true) == null) {
                addOrUpdateItem(tabId, detected)
            }
        } else {
            val probeKey = "$tabId|$url"
            if (probedUrls.putIfAbsent(probeKey, true) == null) {
                addOrUpdateItem(tabId, detected)
                if (isSourceEnabled(searchSources, "Direct Media Headers") &&
                    (detected.category == MediaCategory.VIDEO || detected.category == MediaCategory.AUDIO)
                ) {
                    scope.launch { probeContentLength(tabId, detected) }
                }
            }
        }
    }

    fun onDomMediaDetected(
        tabId: String,
        url: String,
        pageUrl: String,
        mimeHint: String,
        titleHint: String,
        headers: Map<String, String>,
        fromFetchOrXhr: Boolean = false,
        searchSources: List<SearchSourceItem> = emptyList(),
        subtitlesEnabled: Boolean = true
    ) {
        if (url.isBlank() || url.startsWith("blob:") || url.startsWith("data:")) return
        if (fromFetchOrXhr && !isSourceEnabled(searchSources, "Fetch & XHR")) return
        if (!fromFetchOrXhr && !isSourceEnabled(searchSources, "DOM Hook")) return

        val cleanUrl = resolveUrl(pageUrl, url) ?: url
        val lower = cleanUrl.lowercase().substringBefore('?')
        if (subtitlesEnabled && (lower.endsWith(".vtt") || lower.endsWith(".srt"))) {
            val subMime = if (lower.endsWith(".srt")) "application/x-subrip" else "text/vtt"
            addSubtitleForTab(tabId, SubtitleTrack(url = cleanUrl, label = titleHint.ifBlank { "Subtitles" }, mimeType = subMime))
            return
        }

        val item = classifyUrl(cleanUrl, pageUrl, headers, mimeHint, titleHint) ?: return
        if (!isCategoryAndFormatAllowed(item, searchSources)) return

        val probeKey = "$tabId|$cleanUrl"
        if (probedUrls.putIfAbsent(probeKey, true) == null) {
            addOrUpdateItem(tabId, item)
            if (item.isHls) {
                scope.launch { expandHlsPlaylist(tabId, item, subtitlesEnabled) }
            } else if (isSourceEnabled(searchSources, "Direct Media Headers") &&
                (item.category == MediaCategory.VIDEO || item.category == MediaCategory.AUDIO)
            ) {
                scope.launch { probeContentLength(tabId, item) }
            }
        }
    }

    private fun isCategoryAndFormatAllowed(item: DetectedMediaItem, sources: List<SearchSourceItem>): Boolean {
        if (item.isHls && !isSourceEnabled(sources, "HLS")) return false
        if (item.isDash && !isSourceEnabled(sources, "DASH")) return false
        if ((item.category == MediaCategory.AUDIO || item.category == MediaCategory.OTHER) &&
            !isSourceEnabled(sources, "Audio & Document")
        ) {
            return false
        }
        return true
    }

    private fun isExtensionlessMediaCandidate(lowerUrl: String): Boolean {
        if (lowerUrl.endsWith(".js") || lowerUrl.endsWith(".css") || lowerUrl.endsWith(".html") ||
            lowerUrl.endsWith(".json") || lowerUrl.endsWith(".woff2") || lowerUrl.endsWith(".svg")
        ) return false
        return lowerUrl.contains("videoplayback") ||
            lowerUrl.contains("mime=video") ||
            lowerUrl.contains("mime=audio") ||
            lowerUrl.contains("/stream") ||
            lowerUrl.contains("/manifest") ||
            lowerUrl.contains("/playlist") ||
            lowerUrl.contains("master.txt")
    }

    private fun probeExtensionlessStream(
        tabId: String,
        url: String,
        pageUrl: String,
        headers: Map<String, String>
    ) {
        runCatching {
            val req = Request.Builder().url(url).head().apply {
                headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }.build()
            clientProvider().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val ctype = resp.header("Content-Type")?.lowercase().orEmpty()
                val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                val isHls = ctype.contains("mpegurl")
                val isDash = ctype.contains("dash+xml")
                if (isHls || isDash || ctype.startsWith("video/") || ctype.startsWith("audio/")) {
                    val cat = if (ctype.startsWith("audio/")) MediaCategory.AUDIO else MediaCategory.VIDEO
                    val fmt = when {
                        isHls -> "HLS"
                        isDash -> "DASH"
                        ctype.contains("webm") -> "WEBM"
                        ctype.contains("matroska") -> "MKV"
                        ctype.startsWith("audio/") -> "AUDIO"
                        else -> "MP4"
                    }
                    val ext = if (fmt == "HLS" || fmt == "DASH" || fmt == "MP4") "mp4" else fmt.lowercase()
                    val item = DetectedMediaItem(
                        id = "m_${url.hashCode().toUInt()}",
                        name = "stream_${System.currentTimeMillis() % 100000}.$ext",
                        url = url,
                        pageUrl = pageUrl,
                        category = cat,
                        format = fmt,
                        sizeBytes = len,
                        headers = headers,
                        isHls = isHls,
                        isDash = isDash,
                        subtitles = getSubtitlesForTab(tabId)
                    )
                    addOrUpdateItem(tabId, item)
                    if (isHls) expandHlsPlaylist(tabId, item, true)
                }
            }
        }
    }

    private fun hasHlsInTab(tabId: String): Boolean =
        tabMediaMap[tabId]?.any { it.isHls } == true

    private fun isLikelyHlsSegment(lowerUrl: String): Boolean {
        val path = lowerUrl.substringBefore('?')
        if (!path.endsWith(".ts") && !path.endsWith(".m4s")) return false
        return path.contains("seg") || path.contains("chunk") || path.contains("frag") ||
            Regex(".*[-_/]\\d{1,5}\\.(ts|m4s)$").matches(path)
    }

    private fun classifyUrl(
        url: String,
        pageUrl: String,
        headers: Map<String, String>,
        mimeHint: String = "",
        titleHint: String = ""
    ): DetectedMediaItem? {
        val path = runCatching { URI(url).path?.lowercase() ?: "" }.getOrDefault(url.lowercase().substringBefore('?'))
        val lower = url.lowercase()
        val mimeLower = mimeHint.lowercase()

        val isHls = path.endsWith(".m3u8") || lower.contains(".m3u8?") || mimeLower.contains("mpegurl")
        val isDash = path.endsWith(".mpd") || lower.contains(".mpd?") || mimeLower.contains("dash+xml")

        val videoExts = listOf(".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".flv", ".3gp")
        val audioExts = listOf(".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav")
        val imageExts = listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp")
        val otherExts = listOf(".zip", ".rar", ".7z", ".pdf", ".apk")

        val matchedVideoExt = videoExts.firstOrNull { path.endsWith(it) }
        val matchedAudioExt = audioExts.firstOrNull { path.endsWith(it) }
        val matchedImageExt = imageExts.firstOrNull { path.endsWith(it) }
        val matchedOtherExt = otherExts.firstOrNull { path.endsWith(it) }

        val category: MediaCategory
        val format: String
        when {
            isHls -> {
                category = MediaCategory.VIDEO
                format = "HLS"
            }
            isDash -> {
                category = MediaCategory.VIDEO
                format = "DASH"
            }
            matchedVideoExt != null || mimeLower.startsWith("video/") || lower.contains("mime=video") -> {
                category = MediaCategory.VIDEO
                format = (matchedVideoExt ?: ".mp4").removePrefix(".").uppercase()
            }
            matchedAudioExt != null || mimeLower.startsWith("audio/") || lower.contains("mime=audio") -> {
                category = MediaCategory.AUDIO
                format = (matchedAudioExt ?: ".mp3").removePrefix(".").uppercase()
            }
            matchedImageExt != null || mimeLower.startsWith("image/") -> {
                category = MediaCategory.IMAGE
                format = (matchedImageExt ?: ".jpg").removePrefix(".").uppercase()
            }
            matchedOtherExt != null -> {
                category = MediaCategory.OTHER
                format = matchedOtherExt.removePrefix(".").uppercase()
            }
            else -> return null
        }

        val rawName = extractFileName(url, titleHint, format)
        return DetectedMediaItem(
            id = "m_${url.hashCode().toUInt()}",
            name = rawName,
            url = url,
            pageUrl = pageUrl,
            category = category,
            format = format,
            headers = headers,
            isHls = isHls,
            isDash = isDash
        )
    }

    private fun extractFileName(url: String, titleHint: String, format: String): String {
        val fromPath = runCatching {
            URI(url).path?.substringAfterLast('/')?.takeIf { it.isNotBlank() && it.contains('.') }
        }.getOrNull()
        if (!fromPath.isNullOrBlank()) {
            return if (format == "HLS" && fromPath.endsWith(".m3u8", true)) {
                val base = titleHint.take(40).replace(Regex("[^a-zA-Z0-9._ -]"), "").trim()
                if (base.isNotBlank()) "$base.mp4" else fromPath.replace(".m3u8", ".mp4", true)
            } else {
                fromPath.take(72)
            }
        }
        val cleanTitle = titleHint.take(40).replace(Regex("[^a-zA-Z0-9._ -]"), "").trim()
        val ext = when (format) {
            "HLS", "DASH" -> "mp4"
            else -> format.lowercase()
        }
        return if (cleanTitle.isNotBlank()) "$cleanTitle.$ext" else "media_${System.currentTimeMillis() % 100000}.$ext"
    }

    private fun probeContentLength(tabId: String, item: DetectedMediaItem) {
        runCatching {
            val reqBuilder = Request.Builder().url(item.url).head()
            item.headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
            clientProvider().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                val ctype = resp.header("Content-Type")?.lowercase() ?: ""
                val updatedCategory = when {
                    ctype.startsWith("video/") -> MediaCategory.VIDEO
                    ctype.startsWith("audio/") -> MediaCategory.AUDIO
                    ctype.startsWith("image/") -> MediaCategory.IMAGE
                    else -> item.category
                }
                if (len > 0 || updatedCategory != item.category) {
                    addOrUpdateItem(tabId, item.copy(sizeBytes = len, category = updatedCategory))
                }
            }
        }
    }

    private fun expandHlsPlaylist(tabId: String, master: DetectedMediaItem, subtitlesEnabled: Boolean) {
        runCatching {
            val reqBuilder = Request.Builder().url(master.url).get()
            master.headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
            val body = clientProvider().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching
                resp.body?.string() ?: return@runCatching
            }

            if (subtitlesEnabled && body.contains("#EXT-X-MEDIA:") && body.contains("TYPE=SUBTITLES")) {
                body.lines().filter { it.trim().startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=SUBTITLES") }.forEach { line ->
                    val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                    val lang = Regex("LANGUAGE=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1) ?: "en"
                    val name = Regex("NAME=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1) ?: lang
                    if (!uri.isNullOrBlank()) {
                        val subUrl = resolveUrl(master.url, uri) ?: uri
                        addSubtitleForTab(tabId, SubtitleTrack(subUrl, name, lang, "text/vtt"))
                    }
                }
            }

            if (body.contains("#EXT-X-STREAM-INF")) {
                val lines = body.lines()
                val variants = mutableListOf<DetectedMediaItem>()
                var pendingInfo: String? = null
                for (line in lines) {
                    val trimmed = line.trim()
                    if (trimmed.startsWith("#EXT-X-STREAM-INF:")) {
                        pendingInfo = trimmed
                    } else if (trimmed.isNotBlank() && !trimmed.startsWith("#") && pendingInfo != null) {
                        val variantUrl = resolveUrl(master.url, trimmed) ?: trimmed
                        val res = Regex("RESOLUTION=(\\d+x\\d+)").find(pendingInfo)?.groupValues?.getOrNull(1)
                        val height = res?.substringAfter('x')?.let { "${it}p" } ?: ""
                        val bw = Regex("BANDWIDTH=(\\d+)").find(pendingInfo)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                        val labelRes = height.ifBlank {
                            if (bw > 0) "${bw / 1000}kbps" else "Stream"
                        }
                        val baseName = master.name.removeSuffix(".mp4").removeSuffix(".m3u8")
                        variants.add(
                            master.copy(
                                id = "m_${variantUrl.hashCode().toUInt()}",
                                name = "${baseName}_$labelRes.mp4",
                                url = variantUrl,
                                resolution = labelRes,
                                bandwidth = bw,
                                format = "HLS $labelRes",
                                subtitles = getSubtitlesForTab(tabId)
                            )
                        )
                        pendingInfo = null
                    }
                }
                if (variants.isNotEmpty()) {
                    val list = tabMediaMap.getOrPut(tabId) { mutableListOf() }
                    synchronized(list) {
                        list.removeAll { it.id == master.id }
                        variants.forEach { v ->
                            if (list.none { it.url == v.url }) {
                                list.add(v)
                            }
                        }
                    }
                    emitUpdate()
                }
            } else if (body.contains("#EXTINF:")) {
                val totalSec = Regex("#EXTINF:([0-9.]+)").findAll(body)
                    .mapNotNull { it.groupValues[1].toDoubleOrNull() }
                    .sum()
                if (totalSec > 0.0) {
                    val estimatedBytes = (totalSec * 180_000.0).toLong()
                    addOrUpdateItem(tabId, master.copy(sizeBytes = estimatedBytes, resolution = "${totalSec.toInt()}s"))
                }
            }
        }
    }

    private fun addSubtitleForTab(tabId: String, track: SubtitleTrack) {
        val list = tabSubtitlesMap.getOrPut(tabId) { mutableListOf() }
        synchronized(list) {
            if (list.none { it.url == track.url }) list.add(track)
        }
    }

    private fun addOrUpdateItem(tabId: String, item: DetectedMediaItem) {
        val enriched = if (item.subtitles.isEmpty()) {
            val subs = getSubtitlesForTab(tabId)
            if (subs.isNotEmpty()) item.copy(subtitles = subs) else item
        } else item
        val list = tabMediaMap.getOrPut(tabId) { mutableListOf() }
        synchronized(list) {
            val idx = list.indexOfFirst { it.id == enriched.id || it.url == enriched.url }
            if (idx >= 0) {
                list[idx] = enriched
            } else {
                list.add(0, enriched)
            }
        }
        emitUpdate()
    }

    private fun emitUpdate() {
        _mediaByTab.value = tabMediaMap.mapValues { sortDetectedMedia(it.value.toList()) }
    }

    companion object {
        fun parseResolutionScore(item: DetectedMediaItem): Int {
            val fromRes = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE)
                .find(item.resolution)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (fromRes != null) return fromRes
            val fromDim = Regex("\\d{3,4}x(\\d{3,4})", RegexOption.IGNORE_CASE)
                .find(item.resolution)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (fromDim != null) return fromDim
            val fromName = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE)
                .find(item.name)?.groupValues?.getOrNull(1)?.toIntOrNull()
            return fromName ?: 0
        }

        fun sortDetectedMedia(items: List<DetectedMediaItem>): List<DetectedMediaItem> {
            return items.sortedWith { a, b ->
                val aSize = a.sizeBytes
                val bSize = b.sizeBytes
                val aRes = parseResolutionScore(a)
                val bRes = parseResolutionScore(b)

                if (aSize > 0L && bSize > 0L) {
                    val cmpSize = bSize.compareTo(aSize)
                    if (cmpSize != 0) return@sortedWith cmpSize
                }
                if (aRes != bRes) {
                    return@sortedWith bRes.compareTo(aRes)
                }
                if (a.bandwidth != b.bandwidth) {
                    return@sortedWith b.bandwidth.compareTo(a.bandwidth)
                }
                val cmpKnown = bSize.compareTo(aSize)
                if (cmpKnown != 0) return@sortedWith cmpKnown
                b.detectedAt.compareTo(a.detectedAt)
            }
        }

        fun resolveUrl(baseUrl: String, relative: String): String? = runCatching {
            URI(baseUrl).resolve(relative).toString()
        }.getOrNull()

        const val MEDIA_SNIFFER_JS = """
            (function() {
                if (window.__udmSnifferInstalled) return;
                window.__udmSnifferInstalled = true;
                var seen = {};
                function report(url, mime, isNetworkHook) {
                    if (!url || typeof url !== 'string') return;
                    if (url.indexOf('blob:') === 0 || url.indexOf('data:') === 0) return;
                    if (seen[url]) return;
                    seen[url] = true;
                    try {
                        if (window.UDMBridge && window.UDMBridge.onMediaDetected) {
                            window.UDMBridge.onMediaDetected(url, mime || '', document.title || '', !!isNetworkHook);
                        }
                    } catch (e) {}
                }
                function scanDom() {
                    try {
                        var vids = document.querySelectorAll('video, audio, source, track');
                        for (var i = 0; i < vids.length; i++) {
                            var el = vids[i];
                            var src = el.currentSrc || el.src || el.getAttribute('src');
                            if (src) {
                                var hint = el.type || (el.tagName === 'TRACK' ? 'text/vtt' : (el.tagName === 'AUDIO' ? 'audio/mpeg' : 'video/mp4'));
                                report(src, hint, false);
                            }
                        }
                    } catch (e) {}
                }
                scanDom();
                try {
                    var scanTimer = null;
                    var obs = new MutationObserver(function(muts) {
                        if (scanTimer || !muts || muts.length === 0) return;
                        scanTimer = setTimeout(function() {
                            scanTimer = null;
                            scanDom();
                        }, 400);
                    });
                    obs.observe(document.documentElement || document, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
                } catch (e) {}
                try {
                    var origFetch = window.fetch;
                    window.fetch = function(input, init) {
                        var u = (typeof input === 'string') ? input : (input && input.url);
                        if (u && /\.(m3u8|mpd|mp4|mkv|webm|mp3|m4a|vtt|srt)(\?|$)/i.test(u)) {
                            report(u, '', true);
                        }
                        return origFetch.apply(this, arguments);
                    };
                } catch (e) {}
                try {
                    var origOpen = XMLHttpRequest.prototype.open;
                    XMLHttpRequest.prototype.open = function(method, url) {
                        if (url && typeof url === 'string' && /\.(m3u8|mpd|mp4|mkv|webm|mp3|m4a|vtt|srt)(\?|$)/i.test(url)) {
                            report(url, '', true);
                        }
                        return origOpen.apply(this, arguments);
                    };
                } catch (e) {}
            })();
        """
    }
}
