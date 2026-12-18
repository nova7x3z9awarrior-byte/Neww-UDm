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
    val detectedAt: Long = System.currentTimeMillis(),
    val isActiveStream: Boolean = false
)

class MediaExtractorEngine(
    private val clientProvider: () -> OkHttpClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tabMediaMap = ConcurrentHashMap<String, MutableList<DetectedMediaItem>>()
    private val tabSubtitlesMap = ConcurrentHashMap<String, MutableList<SubtitleTrack>>()
    private val probedUrls = ConcurrentHashMap<String, Boolean>()
    private val currentPageByTab = ConcurrentHashMap<String, String>()
    private val tabDomMediaUrls = ConcurrentHashMap<String, Set<String>>()
    private val tabPageTitleMap = ConcurrentHashMap<String, String>()

    private val _mediaByTab = MutableStateFlow<Map<String, List<DetectedMediaItem>>>(emptyMap())
    val mediaByTab: StateFlow<Map<String, List<DetectedMediaItem>>> = _mediaByTab.asStateFlow()

    fun clearForTab(tabId: String) {
        tabMediaMap.remove(tabId)
        tabSubtitlesMap.remove(tabId)
        tabDomMediaUrls.remove(tabId)
        tabPageTitleMap.remove(tabId)
        currentPageByTab.remove(tabId)
        probedUrls.keys.removeIf { it.startsWith("$tabId|") }
        emitUpdate()
    }

    fun onPageNavigated(tabId: String, newPageUrl: String) {
        val nextKey = normalizePageKey(newPageUrl)
        if (nextKey.isBlank()) return
        val prevKey = currentPageByTab.put(tabId, nextKey)
        if (prevKey != null && prevKey != nextKey) {
            tabMediaMap.remove(tabId)
            tabSubtitlesMap.remove(tabId)
            tabDomMediaUrls.remove(tabId)
            tabPageTitleMap.remove(tabId)
            probedUrls.keys.removeIf { it.startsWith("$tabId|") }
            emitUpdate()
        }
    }

    fun onPageTitleUpdated(tabId: String, pageUrl: String, title: String) {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val cleaned = cleanPageTitle(title)
        if (cleaned.isBlank()) return
        val prev = tabPageTitleMap.put(tabId, cleaned)
        if (prev == cleaned) return
        val list = tabMediaMap[tabId] ?: return
        var changed = false
        synchronized(list) {
            for (i in list.indices) {
                val cur = list[i]
                if (isGenericOrRandomFileName(cur.name) ||
                    (cur.pageUrl.isNotBlank() && cur.name.startsWith(extractReadableTitleFromUrl(cur.pageUrl).take(24), ignoreCase = true))
                ) {
                    val renamed = resolveSmartMediaFileName(
                        mediaUrl = cur.url,
                        pageUrl = cur.pageUrl.ifBlank { pageUrl },
                        titleHint = cleaned,
                        format = cur.format,
                        quality = cur.resolution
                    )
                    if (renamed != cur.name && !isGenericOrRandomFileName(renamed)) {
                        list[i] = cur.copy(name = renamed)
                        changed = true
                    }
                }
            }
        }
        if (changed) emitUpdate()
    }

    private fun isCurrentPageForTab(tabId: String, pageUrl: String): Boolean {
        if (pageUrl.isBlank()) return true
        val activeKey = currentPageByTab[tabId] ?: return true
        return activeKey == normalizePageKey(pageUrl)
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
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val lower = url.lowercase()
        val path = lower.substringBefore('?')

        if (subtitlesEnabled && (path.endsWith(".vtt") || path.endsWith(".srt"))) {
            val subMime = if (path.endsWith(".srt")) "application/x-subrip" else "text/vtt"
            val name = path.substringAfterLast('/').ifBlank { "Subtitles" }
            addSubtitleForTab(tabId, SubtitleTrack(url = url, label = name, mimeType = subMime))
            return
        }

        // Ignore individual HLS transport chunks if they look like numbered segments
        if (isLikelyHlsSegment(lower)) return

        val knownTitle = tabPageTitleMap[tabId].orEmpty()
        val detected = classifyUrl(url, pageUrl, headers, titleHint = knownTitle)
        if (detected == null) {
            // Extensionless CDN stream check when "Direct Media Headers" is enabled
            if (isSourceEnabled(searchSources, "Direct Media Headers") && isExtensionlessMediaCandidate(lower) && !isLikelySingleUseTokenUrl(lower)) {
                val probeKey = "$tabId|$url"
                if (probedUrls.putIfAbsent(probeKey, true) == null) {
                    scope.launch { probeExtensionlessStream(tabId, url, pageUrl, headers, knownTitle) }
                }
            }
            return
        }

        // Ignore passive UI/decorative webpage images (icons, logos, avatars, sprites, thumbnails)
        if (detected.category == MediaCategory.IMAGE && isLikelyDecorativeImageUrl(lower)) {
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
                    !isLikelySingleUseTokenUrl(lower) &&
                    (detected.category == MediaCategory.VIDEO ||
                        detected.category == MediaCategory.AUDIO ||
                        detected.category == MediaCategory.IMAGE)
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
        subtitlesEnabled: Boolean = true,
        isPlaying: Boolean = false
    ) {
        if (url.isBlank() || url.startsWith("blob:") || url.startsWith("data:")) return
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        if (fromFetchOrXhr && !isSourceEnabled(searchSources, "Fetch & XHR")) return
        if (!fromFetchOrXhr && !isSourceEnabled(searchSources, "DOM Hook")) return

        val cleanedDomTitle = cleanPageTitle(titleHint)
        if (cleanedDomTitle.isNotBlank()) {
            tabPageTitleMap.putIfAbsent(tabId, cleanedDomTitle)
        }
        val effectiveTitle = cleanedDomTitle.ifBlank { tabPageTitleMap[tabId].orEmpty() }

        val cleanUrl = resolveUrl(pageUrl, url) ?: url
        val lower = cleanUrl.lowercase().substringBefore('?')
        if (subtitlesEnabled && (lower.endsWith(".vtt") || lower.endsWith(".srt"))) {
            val subMime = if (lower.endsWith(".srt")) "application/x-subrip" else "text/vtt"
            addSubtitleForTab(tabId, SubtitleTrack(url = cleanUrl, label = titleHint.ifBlank { "Subtitles" }, mimeType = subMime))
            return
        }

        val item = classifyUrl(cleanUrl, pageUrl, headers, mimeHint, effectiveTitle)
            ?.copy(isActiveStream = isPlaying || !fromFetchOrXhr) ?: return
        if (!isCategoryAndFormatAllowed(item, searchSources)) return

        val probeKey = "$tabId|$cleanUrl"
        if (probedUrls.putIfAbsent(probeKey, true) == null) {
            addOrUpdateItem(tabId, item)
            if (item.isHls) {
                scope.launch { expandHlsPlaylist(tabId, item, subtitlesEnabled) }
            } else if (isSourceEnabled(searchSources, "Direct Media Headers") &&
                !isLikelySingleUseTokenUrl(cleanUrl.lowercase()) &&
                (item.category == MediaCategory.VIDEO || item.category == MediaCategory.AUDIO)
            ) {
                scope.launch { probeContentLength(tabId, item) }
            }
        } else if (isPlaying) {
            promoteActiveStream(tabId, cleanUrl)
        }
    }

    fun onDomMediaSnapshot(
        tabId: String,
        pageUrl: String,
        activeUrls: List<String>,
        playingUrl: String,
        titleHint: String,
        headers: Map<String, String>,
        searchSources: List<SearchSourceItem> = emptyList(),
        subtitlesEnabled: Boolean = true
    ) {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val resolvedActive = activeUrls.mapNotNull { raw ->
            val trimmed = raw.trim()
            if (trimmed.isBlank() || trimmed.startsWith("blob:") || trimmed.startsWith("data:")) null
            else resolveUrl(pageUrl, trimmed) ?: trimmed
        }.toSet()
        val resolvedPlaying = playingUrl.trim().takeIf {
            it.isNotBlank() && !it.startsWith("blob:") && !it.startsWith("data:")
        }?.let { resolveUrl(pageUrl, it) ?: it }.orEmpty()

        val prevDomUrls = tabDomMediaUrls.put(tabId, resolvedActive) ?: emptySet()
        val removedDomUrls = prevDomUrls - resolvedActive

        if (resolvedPlaying.isNotBlank()) {
            onDomMediaDetected(
                tabId = tabId,
                url = resolvedPlaying,
                pageUrl = pageUrl,
                mimeHint = "",
                titleHint = titleHint,
                headers = headers,
                fromFetchOrXhr = false,
                searchSources = searchSources,
                subtitlesEnabled = subtitlesEnabled,
                isPlaying = true
            )
        }

        val list = tabMediaMap[tabId]
        if (list != null && (removedDomUrls.isNotEmpty() || resolvedPlaying.isNotBlank() || resolvedActive.isNotEmpty())) {
            var changed = false
            synchronized(list) {
                if (removedDomUrls.isNotEmpty()) {
                    val didRemove = list.removeAll { item ->
                        item.url in removedDomUrls && item.url != resolvedPlaying && !item.isHls && !item.isDash
                    }
                    if (didRemove) changed = true
                }
                for (i in list.indices) {
                    val item = list[i]
                    val activeNow = (resolvedPlaying.isNotBlank() && item.url == resolvedPlaying) ||
                        item.url in resolvedActive
                    if (item.isActiveStream != activeNow && !item.isHls && !item.isDash) {
                        list[i] = item.copy(isActiveStream = activeNow)
                        changed = true
                    }
                }
            }
            if (changed) emitUpdate()
        }
    }

    private fun promoteActiveStream(tabId: String, activeUrl: String) {
        val list = tabMediaMap[tabId] ?: return
        var changed = false
        synchronized(list) {
            for (i in list.indices) {
                val cur = list[i]
                val shouldBeActive = cur.url == activeUrl
                if (cur.isActiveStream != shouldBeActive) {
                    list[i] = cur.copy(
                        isActiveStream = shouldBeActive,
                        detectedAt = if (shouldBeActive) System.currentTimeMillis() else cur.detectedAt
                    )
                    changed = true
                }
            }
        }
        if (changed) emitUpdate()
    }

    private fun isLikelyDecorativeImageUrl(lowerUrl: String): Boolean {
        val path = lowerUrl.substringBefore('?')
        if (path.endsWith(".gif") || path.endsWith(".ico") || path.endsWith(".svg")) return true
        return lowerUrl.contains("favicon") ||
            lowerUrl.contains("/logo") ||
            lowerUrl.contains("logo.") ||
            lowerUrl.contains("/icon") ||
            lowerUrl.contains("icon.") ||
            lowerUrl.contains("sprite") ||
            lowerUrl.contains("avatar") ||
            lowerUrl.contains("emoji") ||
            lowerUrl.contains("badge") ||
            lowerUrl.contains("spinner") ||
            lowerUrl.contains("loader") ||
            lowerUrl.contains("1x1") ||
            lowerUrl.contains("pixel.")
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

    private fun isLikelySingleUseTokenUrl(lowerUrl: String): Boolean {
        val q = lowerUrl.substringAfter('?', "")
        if (q.isBlank()) return false
        return q.contains("hdnea=") ||
            q.contains("token=") ||
            q.contains("signature=") ||
            q.contains("sig=") ||
            q.contains("x-amz-signature=") ||
            q.contains("x-goog-signature=") ||
            q.contains("expires=") ||
            q.contains("auth=")
    }

    private fun probeExtensionlessStream(
        tabId: String,
        url: String,
        pageUrl: String,
        headers: Map<String, String>,
        titleHint: String = ""
    ) {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        runCatching {
            val req = Request.Builder().url(url).head().apply {
                headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }.build()
            clientProvider().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful || !isCurrentPageForTab(tabId, pageUrl)) return@use
                val ctype = resp.header("Content-Type")?.lowercase().orEmpty()
                val dispName = parseContentDispositionFileName(resp.header("Content-Disposition"))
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
                    val resolvedName = resolveSmartMediaFileName(
                        mediaUrl = url,
                        pageUrl = pageUrl,
                        titleHint = titleHint.ifBlank { tabPageTitleMap[tabId].orEmpty() },
                        format = fmt,
                        dispositionName = dispName
                    )
                    val item = DetectedMediaItem(
                        id = "m_${url.hashCode().toUInt()}",
                        name = resolvedName,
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

        val videoExts = listOf(
            ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".flv", ".3gp",
            ".wmv", ".m2ts", ".ts", ".ogv", ".mpeg", ".mpg"
        )
        val audioExts = listOf(".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav", ".wma")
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

        val rawName = resolveSmartMediaFileName(
            mediaUrl = url,
            pageUrl = pageUrl,
            titleHint = titleHint,
            format = format
        )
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

    private fun extractFileNameFromQuery(url: String): String? = runCatching {
        val q = URI(url).rawQuery ?: return@runCatching null
        val keys = setOf("filename", "file", "name", "title", "dl", "response-content-disposition")
        for (pair in q.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq).lowercase()
            if (k !in keys) continue
            val rawVal = java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim()
            val dispMatch = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";]+)", RegexOption.IGNORE_CASE).find(rawVal)
            val candidate = (dispMatch?.groupValues?.getOrNull(1) ?: rawVal)
                .substringAfterLast('/')
                .trim('"', '\'', ' ')
            if (candidate.isNotBlank() && candidate.contains('.')) {
                return@runCatching candidate.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(84)
            }
        }
        null
    }.getOrNull()

    private fun probeContentLength(tabId: String, item: DetectedMediaItem) {
        runCatching {
            val reqBuilder = Request.Builder().url(item.url).head()
            item.headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
            clientProvider().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                val ctype = resp.header("Content-Type")?.lowercase() ?: ""
                val dispName = parseContentDispositionFileName(resp.header("Content-Disposition"))
                val updatedCategory = when {
                    ctype.startsWith("video/") -> MediaCategory.VIDEO
                    ctype.startsWith("audio/") -> MediaCategory.AUDIO
                    ctype.startsWith("image/") -> MediaCategory.IMAGE
                    else -> item.category
                }
                val upgradedName = if (!dispName.isNullOrBlank() && !isGenericOrRandomFileName(dispName)) {
                    dispName.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(84)
                } else {
                    item.name
                }
                if (len > 0 || updatedCategory != item.category || upgradedName != item.name) {
                    addOrUpdateItem(tabId, item.copy(name = upgradedName, sizeBytes = len, category = updatedCategory))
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

            if (!isCurrentPageForTab(tabId, master.pageUrl)) return@runCatching
            val knownTitle = tabPageTitleMap[tabId].orEmpty()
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
                        val resolvedVariantName = resolveSmartMediaFileName(
                            mediaUrl = master.url,
                            pageUrl = master.pageUrl,
                            titleHint = knownTitle,
                            format = "HLS",
                            quality = height.ifBlank { labelRes },
                            dispositionName = if (!isGenericOrRandomFileName(master.name)) master.name else null
                        )
                        variants.add(
                            master.copy(
                                id = "m_${variantUrl.hashCode().toUInt()}",
                                name = resolvedVariantName,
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
                if (variants.isNotEmpty() && isCurrentPageForTab(tabId, master.pageUrl)) {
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
                if (totalSec > 0.0 && isCurrentPageForTab(tabId, master.pageUrl)) {
                    val estimatedBytes = (totalSec * 180_000.0).toLong()
                    val refreshedName = if (isGenericOrRandomFileName(master.name) && knownTitle.isNotBlank()) {
                        resolveSmartMediaFileName(master.url, master.pageUrl, knownTitle, master.format, master.resolution)
                    } else master.name
                    addOrUpdateItem(tabId, master.copy(name = refreshedName, sizeBytes = estimatedBytes, resolution = "${totalSec.toInt()}s"))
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
        if (!isCurrentPageForTab(tabId, item.pageUrl)) return
        val enrichedBase = if (item.subtitles.isEmpty()) {
            val subs = getSubtitlesForTab(tabId)
            if (subs.isNotEmpty()) item.copy(subtitles = subs) else item
        } else item
        val list = tabMediaMap.getOrPut(tabId) { mutableListOf() }
        synchronized(list) {
            val idx = list.indexOfFirst { it.id == enrichedBase.id || it.url == enrichedBase.url }
            if (idx >= 0) {
                val prev = list[idx]
                list[idx] = enrichedBase.copy(isActiveStream = prev.isActiveStream || enrichedBase.isActiveStream)
            } else {
                list.add(0, enrichedBase)
            }
        }
        emitUpdate()
    }

    private fun emitUpdate() {
        _mediaByTab.value = tabMediaMap.mapValues { sortDetectedMedia(it.value.toList()) }
    }

    companion object {
        private val GENERIC_STEM_REGEX = Regex(
            "^(index|master|playlist|manifest|chunklist|prog_index|stream[-_a-z0-9]{0,8}|video[-_0-9]{0,6}|media[-_0-9]{0,6}|download[-_0-9]{0,6}|hls|dash|play|watch|clip|file|source|default|track|main|output|out|v\\d*|hd|sd)$",
            RegexOption.IGNORE_CASE
        )
        private val PURE_DIGITS_REGEX = Regex("^\\d{1,24}$")
        private val HEX_HASH_REGEX = Regex("^[a-f0-9]{8,}$", RegexOption.IGNORE_CASE)
        private val UUID_REGEX = Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$", RegexOption.IGNORE_CASE)
        private val QUALITY_TAG_SUFFIX_REGEX = Regex("[_.-](?:\\d{3,4}p|\\d{2,5}kbps|stream)$", RegexOption.IGNORE_CASE)
        private val GENERIC_URL_SEGMENTS = setOf(
            "watch", "video", "videos", "embed", "e", "v", "play", "player", "movie", "movies",
            "episode", "episodes", "stream", "view", "viewkey", "dl", "download", "index",
            "index.html", "index.php", "watch.php", "embed.html", "media", "hls", "dash"
        )
        private val GENERIC_PAGE_TITLES = setOf(
            "watch", "home", "index", "video", "player", "embed", "stream", "404", "loading", "untitled"
        )

        fun parseContentDispositionFileName(headerVal: String?): String? {
            if (headerVal.isNullOrBlank()) return null
            val match = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";\\r\\n]+)", RegexOption.IGNORE_CASE).find(headerVal)
                ?: return null
            val raw = match.groupValues.getOrNull(1)?.trim('"', '\'', ' ') ?: return null
            val decoded = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            return decoded.substringAfterLast('/').trim().takeIf { it.isNotBlank() }
        }

        fun isGenericOrRandomFileName(fileName: String): Boolean {
            val baseRaw = fileName.trim().substringAfterLast('/').substringBefore('?')
            if (baseRaw.isBlank()) return true
            val stemNoExt = baseRaw.substringBeforeLast('.').trim()
            val coreStem = stemNoExt.replace(QUALITY_TAG_SUFFIX_REGEX, "").trim('_', '-', '.', ' ')
            if (coreStem.isBlank()) return true
            if (GENERIC_STEM_REGEX.matches(coreStem)) return true
            if (PURE_DIGITS_REGEX.matches(coreStem)) return true
            if (UUID_REGEX.matches(coreStem)) return true
            if (HEX_HASH_REGEX.matches(coreStem) && coreStem.any { it.isDigit() }) return true
            // Dense opaque CDN token (12+ chars, no spaces, has digits, mixed case/no clear word boundaries)
            if (coreStem.length >= 12 && !coreStem.contains(' ') && !coreStem.contains('.') && !coreStem.contains('-')) {
                val digitCount = coreStem.count { it.isDigit() }
                val hasUpperAndLower = coreStem.any { it.isUpperCase() } && coreStem.any { it.isLowerCase() }
                if ((hasUpperAndLower && digitCount >= 3 && !coreStem.contains('_')) || digitCount >= coreStem.length / 2) {
                    return true
                }
            }
            return false
        }

        fun cleanPageTitle(rawTitle: String): String {
            val trimmed = rawTitle.replace(Regex("\\s+"), " ").trim()
            if (trimmed.isBlank() || trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return ""
            val primary = trimmed
                .split(Regex("\\s+(?:-|—|\\||::|»)\\s+"))
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                ?: trimmed
            val cleaned = primary
                .replace(Regex("\\b(watch online|free streaming|online free|full movie download|stream hd)\\b", RegexOption.IGNORE_CASE), "")
                .replace(Regex("[^a-zA-Z0-9._ -]"), " ")
                .replace(Regex("\\s{2,}"), " ")
                .trim(' ', '-', '_', '.')
            if (cleaned.length < 3) return ""
            if (cleaned.lowercase() in GENERIC_PAGE_TITLES) return ""
            return cleaned.take(56)
        }

        fun extractReadableTitleFromUrl(pageUrl: String): String {
            if (pageUrl.isBlank()) return ""
            val path = runCatching { URI(pageUrl).path }.getOrNull() ?: return ""
            val segments = path.split('/').filter { it.isNotBlank() }
            for (seg in segments.asReversed()) {
                val decoded = runCatching { java.net.URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)
                val noExt = decoded.replace(Regex("\\.(html?|php|aspx?|jsp)$", RegexOption.IGNORE_CASE), "").trim()
                val lower = noExt.lowercase()
                if (lower.isBlank() || lower in GENERIC_URL_SEGMENTS || lower.length <= 2) continue
                if (PURE_DIGITS_REGEX.matches(lower) || HEX_HASH_REGEX.matches(lower)) continue
                val words = noExt
                    .replace(Regex("[-_+]+"), " ")
                    .replace(Regex("[^a-zA-Z0-9. ]"), " ")
                    .replace(Regex("\\s{2,}"), " ")
                    .trim()
                if (words.length >= 3 && words.any { it.isLetter() } && !isGenericOrRandomFileName(words)) {
                    return words.split(' ')
                        .filter { it.isNotBlank() }
                        .joinToString(" ") { w ->
                            w.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                        }
                        .take(56)
                }
            }
            return ""
        }

        fun resolveSmartMediaFileName(
            mediaUrl: String,
            pageUrl: String,
            titleHint: String,
            format: String,
            quality: String = "",
            dispositionName: String? = null
        ): String {
            val ext = when (format.uppercase()) {
                "HLS", "DASH" -> "mp4"
                else -> format.substringBefore(' ').lowercase().ifBlank { "mp4" }
            }
            val cleanQuality = quality.trim().takeIf {
                it.isNotBlank() && !it.equals("Stream", ignoreCase = true)
            }.orEmpty()

            fun withQualityAndSanitize(candidate: String, forceMp4ForPlaylist: Boolean): String {
                val safe = candidate.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
                val normalized = if (forceMp4ForPlaylist && (safe.endsWith(".m3u8", true) || safe.endsWith(".mpd", true))) {
                    safe.replace(Regex("\\.(m3u8|mpd)$", RegexOption.IGNORE_CASE), ".$ext")
                } else safe
                val stem = normalized.substringBeforeLast('.', normalized)
                val finalExt = if (normalized.contains('.')) normalized.substringAfterLast('.') else ext
                val withQual = if (cleanQuality.isNotBlank() && !stem.contains(cleanQuality, ignoreCase = true)) {
                    "${stem}_$cleanQuality"
                } else stem
                return "${withQual.take(76)}.$finalExt"
            }

            // 1. Preserve genuine Content-Disposition filename if present
            if (!dispositionName.isNullOrBlank() && !isGenericOrRandomFileName(dispositionName)) {
                return withQualityAndSanitize(dispositionName, format == "HLS" || format == "DASH")
            }

            // 2. Check query/path filename from mediaUrl — preserve it when it is genuinely descriptive
            val fromQuery = runCatching {
                val q = URI(mediaUrl).rawQuery ?: return@runCatching null
                val keys = setOf("filename", "file", "name", "title", "dl", "response-content-disposition")
                for (pair in q.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    if (pair.substring(0, eq).lowercase() !in keys) continue
                    val rawVal = java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim()
                    val dispMatch = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";]+)", RegexOption.IGNORE_CASE).find(rawVal)
                    val cand = (dispMatch?.groupValues?.getOrNull(1) ?: rawVal).substringAfterLast('/').trim('"', '\'', ' ')
                    if (cand.isNotBlank() && cand.contains('.')) return@runCatching cand
                }
                null
            }.getOrNull()

            val fromPath = runCatching {
                val rawSeg = URI(mediaUrl).path?.substringAfterLast('/') ?: ""
                val decoded = runCatching { java.net.URLDecoder.decode(rawSeg, "UTF-8") }.getOrDefault(rawSeg)
                decoded.takeIf { it.isNotBlank() && it.contains('.') }
            }.getOrNull()

            val urlFile = fromQuery ?: fromPath
            if (!urlFile.isNullOrBlank() && !isGenericOrRandomFileName(urlFile)) {
                return withQualityAndSanitize(urlFile, format == "HLS" || format == "DASH")
            }

            // 3. Generic/random filename (index, master, playlist, stream1a, hash) -> derive from page URL slug + metadata/title + quality
            val fromPageSlug = extractReadableTitleFromUrl(pageUrl)
            val fromTitle = cleanPageTitle(titleHint)
            val chosenBase = when {
                fromTitle.isNotBlank() -> fromTitle
                fromPageSlug.isNotBlank() -> fromPageSlug
                else -> "video_${kotlin.math.abs(mediaUrl.hashCode()) % 100000}"
            }
            val withQual = if (cleanQuality.isNotBlank() && !chosenBase.contains(cleanQuality, ignoreCase = true)) {
                "${chosenBase}_$cleanQuality"
            } else chosenBase
            return "${withQual.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(76)}.$ext"
        }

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

        fun normalizePageKey(url: String): String {
            val clean = url.trim().substringBefore('#')
            if (clean.isBlank() || (!clean.startsWith("http://", true) && !clean.startsWith("https://", true))) {
                return ""
            }
            return runCatching {
                val uri = URI(clean)
                val scheme = uri.scheme?.lowercase() ?: ""
                val host = uri.host?.lowercase() ?: ""
                val path = (uri.path ?: "").let { if (it == "/") "" else it }
                val query = uri.rawQuery?.let { "?$it" } ?: ""
                "$scheme://$host$path$query"
            }.getOrDefault(clean)
        }

        fun sortDetectedMedia(items: List<DetectedMediaItem>): List<DetectedMediaItem> {
            return items.sortedWith { a, b ->
                if (a.isActiveStream != b.isActiveStream) {
                    return@sortedWith if (a.isActiveStream) -1 else 1
                }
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
                var lastHref = String((window.location && window.location.href) || '');
                function syncUrlChange() {
                    try {
                        var nowHref = String((window.location && window.location.href) || '');
                        if (nowHref && nowHref !== lastHref) {
                            lastHref = nowHref;
                            seen = {};
                            if (window.UDMBridge && window.UDMBridge.onPageUrlChanged) {
                                window.UDMBridge.onPageUrlChanged(nowHref);
                            }
                        }
                    } catch (e) {}
                }
                function getMetaTitle() {
                    try {
                        var og = document.querySelector('meta[property="og:title"], meta[name="twitter:title"], meta[name="title"]');
                        var ogContent = og && og.getAttribute ? (og.getAttribute('content') || '') : '';
                        return (ogContent || document.title || '').trim();
                    } catch (e) { return document.title || ''; }
                }
                function report(url, mime, isNetworkHook, isPlaying) {
                    if (!url || typeof url !== 'string') return;
                    if (url.indexOf('blob:') === 0 || url.indexOf('data:') === 0) return;
                    if (seen[url] && !isPlaying) return;
                    seen[url] = true;
                    try {
                        if (window.UDMBridge && window.UDMBridge.onMediaDetected) {
                            window.UDMBridge.onMediaDetected(url, mime || '', getMetaTitle(), !!isNetworkHook);
                        }
                    } catch (e) {}
                }
                function scanDom(playingUrl) {
                    try {
                        syncUrlChange();
                        var activeMediaUrls = [];
                        var detectedPlaying = playingUrl || '';
                        var vids = document.querySelectorAll('video, audio, source, track');
                        for (var i = 0; i < vids.length; i++) {
                            var el = vids[i];
                            var src = el.currentSrc || el.src || el.getAttribute('src');
                            if (src) {
                                var hint = el.type || (el.tagName === 'TRACK' ? 'text/vtt' : (el.tagName === 'AUDIO' ? 'audio/mpeg' : 'video/mp4'));
                                var isElPlaying = (el.tagName === 'VIDEO' || el.tagName === 'AUDIO') && !el.paused && !el.ended;
                                if (isElPlaying && !detectedPlaying) detectedPlaying = src;
                                if (el.tagName !== 'TRACK' && src.indexOf('blob:') !== 0 && src.indexOf('data:') !== 0) {
                                    activeMediaUrls.push(src);
                                }
                                report(src, hint, false, isElPlaying);
                            }
                        }
                        if (window.UDMBridge && window.UDMBridge.onDomMediaSnapshot) {
                            window.UDMBridge.onDomMediaSnapshot(
                                activeMediaUrls.join('\n'),
                                detectedPlaying,
                                getMetaTitle()
                            );
                        }
                    } catch (e) {}
                }
                scanDom('');
                try {
                    var onPlayEvent = function(ev) {
                        var t = ev && ev.target;
                        if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
                            var s = t.currentSrc || t.src || t.getAttribute('src') || '';
                            scanDom(s);
                        }
                    };
                    document.addEventListener('play', onPlayEvent, true);
                    document.addEventListener('playing', onPlayEvent, true);
                    document.addEventListener('loadedmetadata', onPlayEvent, true);
                    window.addEventListener('popstate', function() { scanDom(''); }, true);
                } catch (e) {}
                try {
                    var scanTimer = null;
                    var obs = new MutationObserver(function(muts) {
                        if (scanTimer || !muts || muts.length === 0) return;
                        scanTimer = setTimeout(function() {
                            scanTimer = null;
                            scanDom('');
                        }, 400);
                    });
                    obs.observe(document.documentElement || document, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
                } catch (e) {}
                var mediaRe = /(\.(m3u8|mpd|mp4|m4v|mkv|webm|mov|avi|flv|3gp|wmv|ts|m2ts|ogv|mpeg|mpg|mp3|m4a|aac|ogg|opus|flac|wav|vtt|srt)(\?|$)|mime=(video|audio)|\/(manifest|playlist|master\.m3u8))/i;
                try {
                    var origFetch = window.fetch;
                    window.fetch = function(input, init) {
                        var u = (typeof input === 'string') ? input : (input && input.url);
                        if (u && mediaRe.test(u)) {
                            report(u, '', true, false);
                        }
                        return origFetch.apply(this, arguments);
                    };
                } catch (e) {}
                try {
                    var origOpen = XMLHttpRequest.prototype.open;
                    XMLHttpRequest.prototype.open = function(method, url) {
                        if (url && typeof url === 'string' && mediaRe.test(url)) {
                            report(url, '', true, false);
                        }
                        return origOpen.apply(this, arguments);
                    };
                } catch (e) {}
            })();
        """
    }
}
