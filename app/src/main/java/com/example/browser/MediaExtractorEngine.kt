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
    val isActiveStream: Boolean = false,
    val familyKey: String = "",
    val frameUrl: String = ""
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
    private val activeVideoFamilyByTab = ConcurrentHashMap<String, String>()
    private val activeFrameUrlByTab = ConcurrentHashMap<String, String>()
    private val activeIframesByTab = ConcurrentHashMap<String, Set<String>>()

    private val _mediaByTab = MutableStateFlow<Map<String, List<DetectedMediaItem>>>(emptyMap())
    val mediaByTab: StateFlow<Map<String, List<DetectedMediaItem>>> = _mediaByTab.asStateFlow()

    fun clearForTab(tabId: String) {
        tabMediaMap.remove(tabId)
        tabSubtitlesMap.remove(tabId)
        tabDomMediaUrls.remove(tabId)
        tabPageTitleMap.remove(tabId)
        activeVideoFamilyByTab.remove(tabId)
        activeFrameUrlByTab.remove(tabId)
        activeIframesByTab.remove(tabId)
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
            activeVideoFamilyByTab.remove(tabId)
            activeFrameUrlByTab.remove(tabId)
            activeIframesByTab.remove(tabId)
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
        subtitlesEnabled: Boolean = true,
        frameUrl: String = "",
        preferredSubtitleLang: String = "English"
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

        val normalizedFrame = normalizeFrameKey(frameUrl)
        val safeHeaders = sanitizeReplayHeaders(headers)
        val knownTitle = tabPageTitleMap[tabId].orEmpty()
        val detected = classifyUrl(url, pageUrl, safeHeaders, titleHint = knownTitle)?.copy(frameUrl = normalizedFrame)
        if (detected == null) {
            // Extensionless or disguised (.txt) stream check when "Direct Media Headers" is enabled.
            // Tokenized signed playlists are probed safely using HEAD (or Range 0-8191 sniff) so streams aren't missed.
            if (isSourceEnabled(searchSources, "Direct Media Headers") && isExtensionlessMediaCandidate(lower)) {
                val probeKey = "$tabId|$url"
                if (probedUrls.putIfAbsent(probeKey, true) == null) {
                    scope.launch { probeExtensionlessStream(tabId, url, pageUrl, safeHeaders, knownTitle, normalizedFrame) }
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
                scope.launch { expandHlsPlaylist(tabId, detected, subtitlesEnabled, preferredSubtitleLang) }
            } else if (normalizedFrame.isNotBlank()) {
                attachFrameUrlIfMissing(tabId, url, normalizedFrame)
            }
        } else if (detected.isDash) {
            val probeKey = "$tabId|$url"
            if (probedUrls.putIfAbsent(probeKey, true) == null) {
                addOrUpdateItem(tabId, detected)
            } else if (normalizedFrame.isNotBlank()) {
                attachFrameUrlIfMissing(tabId, url, normalizedFrame)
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
        isPlaying: Boolean = false,
        isTopFrame: Boolean = true,
        frameUrl: String = "",
        preferredSubtitleLang: String = "English"
    ) {
        if (url.isBlank() || url.startsWith("blob:") || url.startsWith("data:")) return
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        if (fromFetchOrXhr && !isSourceEnabled(searchSources, "Fetch & XHR")) return
        if (!fromFetchOrXhr && !isSourceEnabled(searchSources, "DOM Hook")) return

        val cleanedDomTitle = cleanPageTitle(titleHint)
        if (cleanedDomTitle.isNotBlank()) {
            if (isTopFrame) {
                tabPageTitleMap[tabId] = cleanedDomTitle
            } else {
                tabPageTitleMap.putIfAbsent(tabId, cleanedDomTitle)
            }
        }
        val effectiveTitle = tabPageTitleMap[tabId].orEmpty().ifBlank { cleanedDomTitle }

        val cleanUrl = resolveUrl(pageUrl, url) ?: url
        val lower = cleanUrl.lowercase().substringBefore('?')
        if (subtitlesEnabled && (lower.endsWith(".vtt") || lower.endsWith(".srt"))) {
            val subMime = if (lower.endsWith(".srt")) "application/x-subrip" else "text/vtt"
            addSubtitleForTab(tabId, SubtitleTrack(url = cleanUrl, label = titleHint.ifBlank { "Subtitles" }, mimeType = subMime))
            return
        }

        val normalizedFrame = normalizeFrameKey(frameUrl.ifBlank { if (isTopFrame) pageUrl else "" })
        val safeHeaders = sanitizeReplayHeaders(headers)
        val item = classifyUrl(cleanUrl, pageUrl, safeHeaders, mimeHint, effectiveTitle)
            ?.copy(isActiveStream = isPlaying || !fromFetchOrXhr, frameUrl = normalizedFrame) ?: return
        if (!isCategoryAndFormatAllowed(item, searchSources)) return

        val itemFamily = item.familyKey.ifBlank { mediaFamilyKey(item.url) }
        if (isPlaying && item.category == MediaCategory.VIDEO) {
            if (normalizedFrame.isNotBlank()) activeFrameUrlByTab[tabId] = normalizedFrame
            replaceActiveVideoFamily(tabId, itemFamily, keepUrl = cleanUrl)
        }

        val probeKey = "$tabId|$cleanUrl"
        if (probedUrls.putIfAbsent(probeKey, true) == null) {
            addOrUpdateItem(tabId, item.copy(familyKey = itemFamily))
            if (item.isHls) {
                scope.launch { expandHlsPlaylist(tabId, item.copy(familyKey = itemFamily), subtitlesEnabled, preferredSubtitleLang) }
            } else if (isSourceEnabled(searchSources, "Direct Media Headers") &&
                !isLikelySingleUseTokenUrl(cleanUrl.lowercase()) &&
                (item.category == MediaCategory.VIDEO || item.category == MediaCategory.AUDIO)
            ) {
                scope.launch { probeContentLength(tabId, item.copy(familyKey = itemFamily)) }
            }
        } else if (isPlaying) {
            promoteActiveStream(tabId, cleanUrl, itemFamily)
        }
    }

    /**
     * Called when the top page mounts/removes/swaps/hides <iframe> players (e.g. clicking Server 1 -> Server 2).
     * Immediately drops any detected video belonging to a server iframe that is no longer active/visible.
     */
    fun onActiveIframesChanged(tabId: String, pageUrl: String, activeIframeUrls: List<String>) {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val pageNorm = normalizeFrameKey(pageUrl)
        val nextSet = activeIframeUrls
            .map { normalizeFrameKey(resolveUrl(pageUrl, it) ?: it) }
            .filter { it.isNotBlank() }
            .toSet()
        val prevSet = activeIframesByTab.put(tabId, nextSet) ?: emptySet()
        val removedFrames = prevSet - nextSet
        if (removedFrames.isEmpty() && nextSet.isEmpty()) return

        val list = tabMediaMap[tabId] ?: return
        var changed = false
        val removedUrls = mutableListOf<String>()
        synchronized(list) {
            val didRemove = list.removeAll { item ->
                if (item.category != MediaCategory.VIDEO) return@removeAll false
                val itemFrame = normalizeFrameKey(item.frameUrl)
                if (itemFrame.isBlank() || itemFrame == pageNorm) return@removeAll false
                // Drop if this iframe was explicitly removed OR is absent from the current visible iframe set
                val noLongerMounted = itemFrame in removedFrames ||
                    (nextSet.isNotEmpty() && itemFrame !in nextSet && !isSameFrameOrigin(itemFrame, nextSet))
                if (noLongerMounted) removedUrls.add(item.url)
                noLongerMounted
            }
            if (didRemove) changed = true
        }
        if (changed) {
            removedUrls.forEach { probedUrls.remove("$tabId|$it") }
            val activeFrame = activeFrameUrlByTab[tabId]
            if (!activeFrame.isNullOrBlank() && activeFrame in removedFrames) {
                activeFrameUrlByTab.remove(tabId)
                activeVideoFamilyByTab.remove(tabId)
            }
            emitUpdate()
        }
    }

    /**
     * Called when playback starts inside ANY frame (even when <video>.src is a blob: URL from HLS.js/JWPlayer).
     * Clears videos from any previously active server iframe so only the currently playing server shows up.
     */
    fun onFramePlaybackActive(tabId: String, pageUrl: String, frameUrl: String, titleHint: String = "") {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val normalizedFrame = normalizeFrameKey(frameUrl)
        if (normalizedFrame.isBlank()) return
        val cleanedTitle = cleanPageTitle(titleHint)
        if (cleanedTitle.isNotBlank()) {
            tabPageTitleMap.putIfAbsent(tabId, cleanedTitle)
        }
        val prevFrame = activeFrameUrlByTab.put(tabId, normalizedFrame)
        if (prevFrame == normalizedFrame) return

        val list = tabMediaMap[tabId] ?: return
        var changed = false
        val removedUrls = mutableListOf<String>()
        synchronized(list) {
            val didRemove = list.removeAll { item ->
                if (item.category != MediaCategory.VIDEO) return@removeAll false
                val itemFrame = normalizeFrameKey(item.frameUrl)
                if (itemFrame.isBlank()) return@removeAll false
                val differentServer = itemFrame != normalizedFrame && !isSameFrameOrigin(itemFrame, setOf(normalizedFrame))
                if (differentServer) removedUrls.add(item.url)
                differentServer
            }
            if (didRemove) changed = true
        }
        if (changed) {
            removedUrls.forEach { probedUrls.remove("$tabId|$it") }
            activeVideoFamilyByTab.remove(tabId)
            emitUpdate()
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
        subtitlesEnabled: Boolean = true,
        preferredSubtitleLang: String = "English"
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

        val safeHeaders = sanitizeReplayHeaders(headers)
        if (resolvedPlaying.isNotBlank()) {
            onDomMediaDetected(
                tabId = tabId,
                url = resolvedPlaying,
                pageUrl = pageUrl,
                mimeHint = "",
                titleHint = titleHint,
                headers = safeHeaders,
                fromFetchOrXhr = false,
                searchSources = searchSources,
                subtitlesEnabled = subtitlesEnabled,
                isPlaying = true,
                isTopFrame = true,
                preferredSubtitleLang = preferredSubtitleLang
            )
        }

        val activeFamily = activeVideoFamilyByTab[tabId]
        val list = tabMediaMap[tabId]
        if (list != null && (removedDomUrls.isNotEmpty() || resolvedPlaying.isNotBlank() || resolvedActive.isNotEmpty())) {
            var changed = false
            synchronized(list) {
                if (removedDomUrls.isNotEmpty()) {
                    val removed = mutableListOf<String>()
                    val didRemove = list.removeAll { item ->
                        val itemFam = item.familyKey.ifBlank { mediaFamilyKey(item.url) }
                        val sameActiveFamily = !activeFamily.isNullOrBlank() && itemFam == activeFamily
                        val shouldDrop = item.url in removedDomUrls && item.url != resolvedPlaying && !sameActiveFamily
                        if (shouldDrop) removed.add(item.url)
                        shouldDrop
                    }
                    removed.forEach { probedUrls.remove("$tabId|$it") }
                    if (didRemove) changed = true
                }
                for (i in list.indices) {
                    val item = list[i]
                    val itemFam = item.familyKey.ifBlank { mediaFamilyKey(item.url) }
                    val activeNow = (resolvedPlaying.isNotBlank() && item.url == resolvedPlaying) ||
                        (!activeFamily.isNullOrBlank() && itemFam == activeFamily) ||
                        item.url in resolvedActive
                    if (item.isActiveStream != activeNow) {
                        list[i] = item.copy(isActiveStream = activeNow)
                        changed = true
                    }
                }
            }
            if (changed) emitUpdate()
        }
    }

    private fun replaceActiveVideoFamily(tabId: String, newFamilyKey: String, keepUrl: String = "") {
        if (newFamilyKey.isBlank()) return
        val prevFamily = activeVideoFamilyByTab.put(tabId, newFamilyKey)
        if (prevFamily == newFamilyKey) return
        val list = tabMediaMap[tabId] ?: return
        var changed = false
        val removedUrls = mutableListOf<String>()
        synchronized(list) {
            val didRemove = list.removeAll { item ->
                if (item.category != MediaCategory.VIDEO) return@removeAll false
                if (keepUrl.isNotBlank() && item.url == keepUrl) return@removeAll false
                val itemFam = item.familyKey.ifBlank { mediaFamilyKey(item.url) }
                val shouldDrop = itemFam != newFamilyKey
                if (shouldDrop) removedUrls.add(item.url)
                shouldDrop
            }
            if (didRemove) changed = true
        }
        removedUrls.forEach { probedUrls.remove("$tabId|$it") }
        if (changed) emitUpdate()
    }

    private fun promoteActiveStream(tabId: String, activeUrl: String, activeFamilyKey: String = "") {
        val fam = activeFamilyKey.ifBlank { mediaFamilyKey(activeUrl) }
        replaceActiveVideoFamily(tabId, fam, keepUrl = activeUrl)
        val list = tabMediaMap[tabId] ?: return
        var changed = false
        synchronized(list) {
            for (i in list.indices) {
                val cur = list[i]
                val curFam = cur.familyKey.ifBlank { mediaFamilyKey(cur.url) }
                val shouldBeActive = cur.url == activeUrl || (fam.isNotBlank() && curFam == fam)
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
        val path = lowerUrl.substringBefore('?')
        if (path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".html") ||
            path.endsWith(".json") || path.endsWith(".woff2") || path.endsWith(".svg")
        ) return false
        return lowerUrl.contains("videoplayback") ||
            lowerUrl.contains("mime=video") ||
            lowerUrl.contains("mime=audio") ||
            lowerUrl.contains("/stream") ||
            lowerUrl.contains("/manifest") ||
            lowerUrl.contains("/playlist") ||
            lowerUrl.contains("/hls/") ||
            lowerUrl.contains("/dash/") ||
            lowerUrl.contains("master.txt") ||
            lowerUrl.contains("index.txt") ||
            lowerUrl.contains("playlist.txt") ||
            lowerUrl.contains("stream.txt")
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
        titleHint: String = "",
        frameUrl: String = ""
    ) {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val lower = url.lowercase()
        val disguisedPlaylist = lower.contains("master.txt") || lower.contains("index.txt") ||
            lower.contains("playlist.txt") || lower.contains("stream.txt")
        fun emitProbed(ctype: String, dispName: String?, len: Long, sniffedHls: Boolean, sniffedDash: Boolean) {
            val isHls = sniffedHls || ctype.contains("mpegurl")
            val isDash = sniffedDash || ctype.contains("dash+xml")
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
                    headers = sanitizeReplayHeaders(headers),
                    isHls = isHls,
                    isDash = isDash,
                    subtitles = getSubtitlesForTab(tabId),
                    familyKey = mediaFamilyKey(url),
                    frameUrl = frameUrl
                )
                addOrUpdateItem(tabId, item)
                if (isHls) expandHlsPlaylist(tabId, item, true)
            }
        }
        var needRangeSniff = disguisedPlaylist
        runCatching {
            val req = Request.Builder().url(url).head().apply {
                headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }.build()
            clientProvider().newCall(req).execute().use { resp ->
                if (!isCurrentPageForTab(tabId, pageUrl)) return@use
                if (resp.isSuccessful) {
                    val ctype = resp.header("Content-Type")?.lowercase().orEmpty()
                    val dispName = parseContentDispositionFileName(resp.header("Content-Disposition"))
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    if (ctype.contains("mpegurl") || ctype.contains("dash+xml") ||
                        ctype.startsWith("video/") || ctype.startsWith("audio/")
                    ) {
                        needRangeSniff = false
                        emitProbed(ctype, dispName, len, false, false)
                    } else if (ctype.contains("text/plain") || ctype.contains("octet-stream") || ctype.isBlank()) {
                        needRangeSniff = true
                    }
                } else if (resp.code == 403 || resp.code == 405 || resp.code == 501) {
                    needRangeSniff = true
                }
            }
        }.onFailure {
            if (disguisedPlaylist) needRangeSniff = true
        }
        if (needRangeSniff && isCurrentPageForTab(tabId, pageUrl)) {
            runCatching {
                val rangeReq = Request.Builder().url(url).get().apply {
                    headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
                    header("Range", "bytes=0-8191")
                    header("Accept-Encoding", "identity")
                }.build()
                clientProvider().newCall(rangeReq).execute().use { resp ->
                    if (!isCurrentPageForTab(tabId, pageUrl) || (!resp.isSuccessful && resp.code != 206)) return@use
                    val ctype = resp.header("Content-Type")?.lowercase().orEmpty()
                    val dispName = parseContentDispositionFileName(resp.header("Content-Disposition"))
                    val cr = resp.header("Content-Range")
                    val len = cr?.substringAfter('/')?.toLongOrNull()
                        ?: resp.header("Content-Length")?.toLongOrNull()
                        ?: -1L
                    val bodyHead = if (ctype.startsWith("video/") || ctype.startsWith("audio/")) {
                        ""
                    } else {
                        val bytes = resp.body?.source()?.let { src ->
                            src.request(8192)
                            src.buffer.readByteArray(minOf(src.buffer.size, 8192L))
                        } ?: ByteArray(0)
                        String(bytes, Charsets.UTF_8)
                    }
                    val sniffedHls = bodyHead.trimStart().startsWith("#EXTM3U")
                    val sniffedDash = bodyHead.contains("<MPD", ignoreCase = true)
                    emitProbed(ctype, dispName, len, sniffedHls, sniffedDash)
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
            HLS_SEG_REGEX.matches(path)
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

        val isDisguisedTxtPlaylist = path.endsWith("master.txt") || path.endsWith("index.txt") ||
            path.endsWith("playlist.txt") || path.endsWith("stream.txt")
        val isHls = path.endsWith(".m3u8") || lower.contains(".m3u8?") || mimeLower.contains("mpegurl") ||
            (isDisguisedTxtPlaylist && (mimeLower.isBlank() || mimeLower.contains("text/plain") || mimeLower.contains("octet-stream")))
        val isDash = path.endsWith(".mpd") || lower.contains(".mpd?") || mimeLower.contains("dash+xml")

        val dot = path.lastIndexOf('.')
        val ext = if (dot != -1) path.substring(dot) else ""
        val matchedVideoExt = ext.takeIf { it in VIDEO_EXTS }
        val matchedAudioExt = ext.takeIf { it in AUDIO_EXTS }
        val matchedImageExt = ext.takeIf { it in IMAGE_EXTS }
        val matchedOtherExt = ext.takeIf { it in OTHER_EXTS }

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
            headers = sanitizeReplayHeaders(headers),
            isHls = isHls,
            isDash = isDash,
            familyKey = mediaFamilyKey(url)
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
            var len = -1L
            var ctype = ""
            var dispName: String? = null

            val headReq = Request.Builder().url(item.url).head()
            sanitizeReplayHeaders(item.headers).forEach { (k, v) -> if (v.isNotBlank()) headReq.header(k, v) }
            headReq.header("Accept-Encoding", "identity")
            runCatching {
                clientProvider().newCall(headReq.build()).execute().use { resp ->
                    if (resp.isSuccessful) {
                        len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        ctype = resp.header("Content-Type")?.lowercase() ?: ""
                        dispName = parseContentDispositionFileName(resp.header("Content-Disposition"))
                    }
                }
            }

            if (len <= 0L) {
                val rangeReq = Request.Builder().url(item.url)
                sanitizeReplayHeaders(item.headers).forEach { (k, v) -> if (v.isNotBlank()) rangeReq.header(k, v) }
                rangeReq.header("Range", "bytes=0-0")
                rangeReq.header("Accept-Encoding", "identity")
                runCatching {
                    clientProvider().newCall(rangeReq.build()).execute().use { resp ->
                        val cr = resp.header("Content-Range")
                        val rangeTotal = cr?.substringAfter('/')?.toLongOrNull()
                        val headerLen = resp.header("Content-Length")?.toLongOrNull()
                        len = rangeTotal ?: headerLen ?: -1L
                        if (ctype.isBlank()) ctype = resp.header("Content-Type")?.lowercase() ?: ""
                        if (dispName.isNullOrBlank()) dispName = parseContentDispositionFileName(resp.header("Content-Disposition"))
                    }
                }
            }

            val updatedCategory = when {
                ctype.startsWith("video/") -> MediaCategory.VIDEO
                ctype.startsWith("audio/") -> MediaCategory.AUDIO
                ctype.startsWith("image/") -> MediaCategory.IMAGE
                else -> item.category
            }
            val resolvedDisp = dispName
            val upgradedName = if (!resolvedDisp.isNullOrBlank() && !isGenericOrRandomFileName(resolvedDisp)) {
                resolvedDisp.replace(ILLEGAL_FILENAME_CHARS_REGEX, "_").take(84)
            } else {
                item.name
            }
            if (len > 0L || updatedCategory != item.category || upgradedName != item.name) {
                addOrUpdateItem(tabId, item.copy(name = upgradedName, sizeBytes = len, category = updatedCategory))
            }
        }
    }

    private fun expandHlsPlaylist(
        tabId: String,
        master: DetectedMediaItem,
        subtitlesEnabled: Boolean,
        preferredSubtitleLang: String = "English"
    ) {
        runCatching {
            val reqBuilder = Request.Builder().url(master.url).get()
            sanitizeReplayHeaders(master.headers).forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
            reqBuilder.header("Accept-Encoding", "identity")
            val body = clientProvider().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching
                resp.body?.string() ?: return@runCatching
            }

            if (subtitlesEnabled && body.contains("#EXT-X-MEDIA:") && body.contains("TYPE=SUBTITLES")) {
                val prefLower = preferredSubtitleLang.trim().lowercase()
                val prefCode = prefLower.take(2)
                val parsedSubs = body.lines()
                    .filter { it.trim().startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=SUBTITLES") }
                    .mapNotNull { line ->
                        val uri = HLS_URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                        if (uri.isNullOrBlank()) return@mapNotNull null
                        val lang = HLS_LANG_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1) ?: "en"
                        val name = HLS_NAME_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1) ?: lang
                        val subUrl = resolveUrl(master.url, uri) ?: uri
                        SubtitleTrack(subUrl, name, lang, "text/vtt")
                    }
                    .sortedByDescending { track ->
                        val l = track.language.lowercase()
                        val n = track.label.lowercase()
                        when {
                            prefLower.isNotBlank() && (n.contains(prefLower) || l == prefLower) -> 2
                            prefCode.isNotBlank() && l.startsWith(prefCode) -> 1
                            else -> 0
                        }
                    }
                parsedSubs.forEach { addSubtitleForTab(tabId, it) }
            }

            if (!isCurrentPageForTab(tabId, master.pageUrl)) return@runCatching
            val knownTitle = tabPageTitleMap[tabId].orEmpty()
            if (body.contains("#EXT-X-STREAM-INF")) {
                val masterFamily = master.familyKey.ifBlank { mediaFamilyKey(master.url) }
                val lines = body.lines()
                val variants = mutableListOf<DetectedMediaItem>()
                var pendingInfo: String? = null
                for (line in lines) {
                    val trimmed = line.trim()
                    if (trimmed.startsWith("#EXT-X-STREAM-INF:")) {
                        pendingInfo = trimmed
                    } else if (trimmed.isNotBlank() && !trimmed.startsWith("#") && pendingInfo != null) {
                        val variantUrl = resolveUrl(master.url, trimmed) ?: trimmed
                        val res = HLS_RES_ATTR_REGEX.find(pendingInfo)?.groupValues?.getOrNull(1)
                        val height = res?.substringAfter('x')?.let { "${it}p" } ?: ""
                        val bw = HLS_BW_ATTR_REGEX.find(pendingInfo)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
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
                                subtitles = getSubtitlesForTab(tabId),
                                familyKey = masterFamily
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
                val totalSec = HLS_EXTINF_REGEX.findAll(body)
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

    private fun attachFrameUrlIfMissing(tabId: String, url: String, frameUrl: String) {
        if (frameUrl.isBlank()) return
        val list = tabMediaMap[tabId] ?: return
        var changed = false
        synchronized(list) {
            for (i in list.indices) {
                val cur = list[i]
                if (cur.url == url && cur.frameUrl.isBlank()) {
                    list[i] = cur.copy(frameUrl = frameUrl)
                    changed = true
                }
            }
        }
        if (changed) emitUpdate()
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
                list[idx] = enrichedBase.copy(
                    isActiveStream = prev.isActiveStream || enrichedBase.isActiveStream,
                    familyKey = enrichedBase.familyKey.ifBlank { prev.familyKey },
                    frameUrl = enrichedBase.frameUrl.ifBlank { prev.frameUrl }
                )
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
        private val VIDEO_EXTS = hashSetOf(
            ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".flv", ".3gp",
            ".wmv", ".m2ts", ".ts", ".ogv", ".mpeg", ".mpg"
        )
        private val AUDIO_EXTS = hashSetOf(".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav", ".wma")
        private val IMAGE_EXTS = hashSetOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp")
        private val OTHER_EXTS = hashSetOf(".zip", ".rar", ".7z", ".pdf", ".apk")

        private val HLS_SEG_REGEX = Regex(".*[-_/]\\d{1,5}\\.(ts|m4s)$")
        private val ILLEGAL_FILENAME_CHARS_REGEX = Regex("[\\\\/:*?\"<>|]")
        private val DISPOSITION_PARAM_REGEX = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";\\r\\n]+)", RegexOption.IGNORE_CASE)
        private val HLS_URI_ATTR_REGEX = Regex("URI=\"([^\"]+)\"")
        private val HLS_LANG_ATTR_REGEX = Regex("LANGUAGE=\"([^\"]+)\"")
        private val HLS_NAME_ATTR_REGEX = Regex("NAME=\"([^\"]+)\"")
        private val HLS_RES_ATTR_REGEX = Regex("RESOLUTION=(\\d+x\\d+)")
        private val HLS_BW_ATTR_REGEX = Regex("BANDWIDTH=(\\d+)")
        private val HLS_EXTINF_REGEX = Regex("#EXTINF:([0-9.]+)")
        private val PLAYLIST_EXT_REGEX = Regex("\\.(m3u8|mpd)$", RegexOption.IGNORE_CASE)
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val MULTI_SPACE_REGEX = Regex("\\s{2,}")
        private val TITLE_SPLIT_REGEX = Regex("\\s+(?:-|—|\\||::|»)\\s+")
        private val SPAM_WORDS_REGEX = Regex("\\b(watch online|free streaming|online free|full movie download|stream hd)\\b", RegexOption.IGNORE_CASE)
        private val NON_ALNUM_TITLE_REGEX = Regex("[^a-zA-Z0-9._ -]")
        private val PAGE_EXT_REGEX = Regex("\\.(html?|php|aspx?|jsp)$", RegexOption.IGNORE_CASE)
        private val SEP_RUN_REGEX = Regex("[-_+]+")
        private val NON_ALNUM_SLUG_REGEX = Regex("[^a-zA-Z0-9. ]")
        private val RES_P_REGEX = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE)
        private val RES_DIM_REGEX = Regex("\\d{3,4}x(\\d{3,4})", RegexOption.IGNORE_CASE)
        private val QUERY_FILE_KEYS = hashSetOf("filename", "file", "name", "title", "dl", "response-content-disposition")

        private val UNSAFE_REPLAY_HEADERS = setOf(
            "host", "range", "if-range", "if-modified-since", "if-none-match",
            "accept-encoding", "content-length", "connection", "upgrade",
            "transfer-encoding", "keep-alive", "te", "trailer"
        )

        private val GENERIC_STEM_REGEX = Regex(
            "^(index|master|playlist|manifest|chunklist|prog_index|videoplayback|get_video|seg[-_a-z0-9]*|chunk[-_a-z0-9]*|media[-_0-9a-z]{0,8}|play[-_0-9a-z]{0,8}|vod[-_0-9a-z]{0,8}|enc[-_0-9a-z]{0,8}|out[-_0-9a-z]{0,8}|stream[-_a-z0-9]{0,8}|video[-_0-9]{0,6}|download[-_0-9]{0,6}|hls|dash|play|watch|clip|file|source|default|track|main|output|out|v\\d*|hd|sd)$",
            RegexOption.IGNORE_CASE
        )
        private val PURE_DIGITS_REGEX = Regex("^\\d{1,24}$")
        private val HEX_HASH_REGEX = Regex("^[a-f0-9]{8,}$", RegexOption.IGNORE_CASE)
        private val UUID_REGEX = Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$", RegexOption.IGNORE_CASE)
        private val QUALITY_TAG_SUFFIX_REGEX = Regex("[_.-](?:\\d{3,4}p|\\d{2,5}kbps|stream|high|medium|low|hd|sd)$", RegexOption.IGNORE_CASE)
        private val QUALITY_DIR_SEGMENT_REGEX = Regex("^(\\d{3,4}p|4k|uhd|fhd|hd|sd|high|medium|low|\\d{2,5}k)$", RegexOption.IGNORE_CASE)
        private val GENERIC_URL_SEGMENTS = setOf(
            "watch", "video", "videos", "embed", "e", "v", "play", "player", "movie", "movies",
            "episode", "episodes", "stream", "view", "viewkey", "dl", "download", "index",
            "index.html", "index.php", "watch.php", "embed.html", "media", "hls", "dash"
        )
        private val GENERIC_PAGE_TITLES = setOf(
            "watch", "home", "index", "video", "video player", "player", "embed", "embed player",
            "stream", "streaming", "404", "loading", "untitled", "error"
        )

        fun normalizeFrameKey(url: String): String {
            val clean = url.trim().substringBefore('#')
            if (clean.isBlank() || (!clean.startsWith("http://", true) && !clean.startsWith("https://", true))) {
                return ""
            }
            return runCatching {
                val uri = URI(clean)
                val scheme = uri.scheme?.lowercase() ?: ""
                val host = uri.host?.lowercase() ?: ""
                val path = (uri.path ?: "").trimEnd('/')
                "$scheme://$host$path"
            }.getOrDefault(clean.substringBefore('?').lowercase())
        }

        private fun isSameFrameOrigin(frameKey: String, candidateKeys: Set<String>): Boolean {
            val host = runCatching { URI(frameKey).host?.lowercase().orEmpty() }.getOrDefault("")
            if (host.isBlank()) return false
            return candidateKeys.any { cand ->
                runCatching { URI(cand).host?.lowercase() == host }.getOrDefault(false)
            }
        }

        fun sanitizeReplayHeaders(raw: Map<String, String>): Map<String, String> {
            if (raw.isEmpty()) return emptyMap()
            return buildMap {
                raw.forEach { (k, v) ->
                    val lower = k.trim().lowercase()
                    if (v.isNotBlank() && lower !in UNSAFE_REPLAY_HEADERS && !lower.startsWith("sec-fetch-")) {
                        put(k.trim(), v.trim())
                    }
                }
            }
        }

        fun mediaFamilyKey(url: String): String {
            return runCatching {
                val uri = URI(url)
                val host = uri.host?.lowercase().orEmpty()
                val rawPath = (uri.path ?: "").trimEnd('/')
                val lowerPath = rawPath.lowercase()
                val isPlaylist = lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".mpd") ||
                    url.lowercase().contains(".m3u8?") || url.lowercase().contains(".mpd?")
                val segments = rawPath.split('/').filter { it.isNotBlank() }
                if (segments.isEmpty()) return@runCatching host
                if (isPlaylist) {
                    val dirSegments = segments.dropLast(1).filterNot { QUALITY_DIR_SEGMENT_REGEX.matches(it) }
                    val leafStem = segments.last().substringBeforeLast('.').replace(QUALITY_TAG_SUFFIX_REGEX, "").lowercase()
                    val isGenericLeaf = GENERIC_STEM_REGEX.matches(leafStem) || leafStem.isBlank()
                    val suffix = if (isGenericLeaf) "" else "/$leafStem"
                    "$host/${dirSegments.joinToString("/")}$suffix".lowercase()
                } else {
                    val dirSegments = segments.dropLast(1).filterNot { QUALITY_DIR_SEGMENT_REGEX.matches(it) }
                    val stem = segments.last().substringBeforeLast('.').replace(QUALITY_TAG_SUFFIX_REGEX, "").lowercase()
                    "$host/${dirSegments.joinToString("/")}/$stem".lowercase()
                }
            }.getOrDefault(url.substringBefore('?').lowercase())
        }

        fun parseContentDispositionFileName(headerVal: String?): String? {
            if (headerVal.isNullOrBlank()) return null
            val match = DISPOSITION_PARAM_REGEX.find(headerVal) ?: return null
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
            val trimmed = rawTitle.replace(WHITESPACE_REGEX, " ").trim()
            if (trimmed.isBlank() || trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return ""
            val primary = trimmed
                .split(TITLE_SPLIT_REGEX)
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                ?: trimmed
            val cleaned = primary
                .replace(SPAM_WORDS_REGEX, "")
                .replace(NON_ALNUM_TITLE_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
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
                val noExt = decoded.replace(PAGE_EXT_REGEX, "").trim()
                val lower = noExt.lowercase()
                if (lower.isBlank() || lower in GENERIC_URL_SEGMENTS || lower.length <= 2) continue
                if (PURE_DIGITS_REGEX.matches(lower) || HEX_HASH_REGEX.matches(lower)) continue
                val words = noExt
                    .replace(SEP_RUN_REGEX, " ")
                    .replace(NON_ALNUM_SLUG_REGEX, " ")
                    .replace(MULTI_SPACE_REGEX, " ")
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
                val safe = candidate.replace(ILLEGAL_FILENAME_CHARS_REGEX, "_").trim()
                val normalized = if (forceMp4ForPlaylist && (safe.endsWith(".m3u8", true) || safe.endsWith(".mpd", true))) {
                    safe.replace(PLAYLIST_EXT_REGEX, ".$ext")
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
                for (pair in q.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    if (pair.substring(0, eq).lowercase() !in QUERY_FILE_KEYS) continue
                    val rawVal = java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim()
                    val dispMatch = DISPOSITION_PARAM_REGEX.find(rawVal)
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
            return "${withQual.replace(ILLEGAL_FILENAME_CHARS_REGEX, "_").trim().take(76)}.$ext"
        }

        fun parseResolutionScore(item: DetectedMediaItem): Int {
            val fromRes = RES_P_REGEX
                .find(item.resolution)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (fromRes != null) return fromRes
            val fromDim = RES_DIM_REGEX
                .find(item.resolution)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (fromDim != null) return fromDim
            val fromName = RES_P_REGEX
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

        const val MEDIA_SNIFFER_JS = MediaSnifferScript.MEDIA_SNIFFER_JS
    }
}
