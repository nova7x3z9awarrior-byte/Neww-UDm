package com.example.browser

import android.util.Log
import com.example.data.preferences.SearchSourceItem
import com.example.download.DashManifestParser
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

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
    private val tabMetadataMap = ConcurrentHashMap<String, PageMediaMetadata>()
    private val activeVideoFamilyByTab = ConcurrentHashMap<String, String>()
    private val activeFrameUrlByTab = ConcurrentHashMap<String, String>()
    private val activeIframesByTab = ConcurrentHashMap<String, Set<String>>()
    private val tabJobs = ConcurrentHashMap<String, MutableSet<Job>>()
    private val recentNetworkByTab = ConcurrentHashMap<String, ArrayDeque<RecentNetworkCandidate>>()

    private data class RecentNetworkCandidate(
        val url: String,
        val headers: Map<String, String>,
        val frameUrl: String,
        val tsMs: Long
    )

    private val _mediaByTab = MutableStateFlow<Map<String, List<DetectedMediaItem>>>(emptyMap())
    val mediaByTab: StateFlow<Map<String, List<DetectedMediaItem>>> = _mediaByTab.asStateFlow()

    private fun launchForTab(tabId: String, block: suspend CoroutineScope.() -> Unit) {
        val set = tabJobs.getOrPut(tabId) { java.util.Collections.synchronizedSet(hashSetOf()) }
        var jobRef: Job? = null
        val job = scope.launch {
            try {
                block()
            } finally {
                jobRef?.let { set.remove(it) }
            }
        }
        jobRef = job
        set.add(job)
    }

    private fun cancelTabJobs(tabId: String) {
        val set = tabJobs.remove(tabId) ?: return
        val snapshot = synchronized(set) { set.toList() }
        snapshot.forEach { runCatching { it.cancel() } }
    }

    fun clearForTab(tabId: String) {
        cancelTabJobs(tabId)
        tabMediaMap.remove(tabId)
        tabSubtitlesMap.remove(tabId)
        tabDomMediaUrls.remove(tabId)
        tabPageTitleMap.remove(tabId)
        tabMetadataMap.remove(tabId)
        activeVideoFamilyByTab.remove(tabId)
        activeFrameUrlByTab.remove(tabId)
        activeIframesByTab.remove(tabId)
        currentPageByTab.remove(tabId)
        recentNetworkByTab.remove(tabId)
        probedUrls.keys.removeIf { it.startsWith("$tabId|") }
        emitUpdate()
    }

    fun onPageNavigated(tabId: String, newPageUrl: String) {
        val nextKey = normalizePageKey(newPageUrl)
        if (nextKey.isBlank()) return
        val prevKey = currentPageByTab.put(tabId, nextKey)
        if (prevKey != null && prevKey != nextKey) {
            cancelTabJobs(tabId)
            tabMediaMap.remove(tabId)
            tabSubtitlesMap.remove(tabId)
            tabDomMediaUrls.remove(tabId)
            tabPageTitleMap.remove(tabId)
            tabMetadataMap.remove(tabId)
            activeVideoFamilyByTab.remove(tabId)
            activeFrameUrlByTab.remove(tabId)
            activeIframesByTab.remove(tabId)
            recentNetworkByTab.remove(tabId)
            probedUrls.keys.removeIf { it.startsWith("$tabId|") }
            emitUpdate()
        }
    }

    fun onPageTitleUpdated(tabId: String, pageUrl: String, title: String) {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val cleaned = cleanPageTitle(title)
        if (cleaned.isBlank()) return
        val prev = tabPageTitleMap.put(tabId, cleaned)
        val existingMeta = tabMetadataMap[tabId] ?: PageMediaMetadata()
        tabMetadataMap[tabId] = existingMeta.copy(pageTitle = cleaned)
        if (prev == cleaned) return
        upgradeGenericItemTitles(tabId, pageUrl, tabMetadataMap[tabId] ?: PageMediaMetadata(pageTitle = cleaned))
    }

    fun onPageMetadataUpdated(tabId: String, pageUrl: String, metadata: PageMediaMetadata) {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val prev = tabMetadataMap[tabId] ?: PageMediaMetadata()
        val merged = PageMediaMetadata(
            mediaSpecificTitle = metadata.mediaSpecificTitle.ifBlank { prev.mediaSpecificTitle },
            jsonLdTitle = metadata.jsonLdTitle.ifBlank { prev.jsonLdTitle },
            ogTitle = metadata.ogTitle.ifBlank { prev.ogTitle },
            playerConfigTitle = metadata.playerConfigTitle.ifBlank { prev.playerConfigTitle },
            manifestTitle = metadata.manifestTitle.ifBlank { prev.manifestTitle },
            responseDispositionName = metadata.responseDispositionName.ifBlank { prev.responseDispositionName },
            elementTitle = metadata.elementTitle.ifBlank { prev.elementTitle },
            pageTitle = cleanPageTitle(metadata.pageTitle).ifBlank { prev.pageTitle },
            durationSec = if (metadata.durationSec > 0.0) metadata.durationSec else prev.durationSec,
            playerType = metadata.playerType.ifBlank { prev.playerType },
            frameUrl = metadata.frameUrl.ifBlank { prev.frameUrl }
        )
        tabMetadataMap[tabId] = merged
        upgradeGenericItemTitles(tabId, pageUrl, merged)
    }

    private fun upgradeGenericItemTitles(tabId: String, pageUrl: String, meta: PageMediaMetadata) {
        val list = tabMediaMap[tabId] ?: return
        var changed = false
        synchronized(list) {
            for (i in list.indices) {
                val cur = list[i]
                if (isGenericOrRandomFileName(cur.name) ||
                    (cur.pageUrl.isNotBlank() && cur.name.startsWith(extractReadableTitleFromUrl(cur.pageUrl).take(24), ignoreCase = true))
                ) {
                    val renamed = MediaMetadataResolver.resolveSmartFileName(
                        url = cur.url,
                        metadata = meta,
                        fallbackExt = formatToExtension(cur.format, cur.category),
                        resolution = cur.resolution,
                        language = cur.language
                    )
                    if (renamed != cur.name && !isGenericOrRandomFileName(renamed)) {
                        list[i] = cur.copy(
                            name = renamed,
                            durationSec = if (cur.durationSec <= 0.0 && meta.durationSec > 0.0) meta.durationSec else cur.durationSec,
                            playerType = cur.playerType.ifBlank { meta.playerType }
                        )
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
        preferredSubtitleLang: String = "English",
        resourceMimeHint: String = "",
        allowExtensionlessProbe: Boolean = false
    ) {
        if (url.startsWith("data:") || url.startsWith("blob:") || url.length < 10) return
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val lower = url.lowercase(Locale.ROOT)
        val path = lower.substringBefore('?').substringBefore('#')

        if (MediaMetadataResolver.isLikelyAdOrTrackingOrThumbnail(url, resourceMimeHint)) return

        if (subtitlesEnabled && (path.endsWith(".vtt") || path.endsWith(".srt") || path.endsWith(".ttml"))) {
            val subMime = when {
                path.endsWith(".srt") -> "application/x-subrip"
                path.endsWith(".ttml") -> "application/ttml+xml"
                else -> "text/vtt"
            }
            val name = path.substringAfterLast('/').ifBlank { "Subtitles" }
            addSubtitleForTab(tabId, SubtitleTrack(url = url, label = name, mimeType = subMime))
            return
        }

        if (MediaMetadataResolver.isStreamSegmentUrl(url, resourceMimeHint)) {
            return
        }

        val normalizedFrame = normalizeFrameKey(frameUrl)
        val safeHeaders = sanitizeReplayHeaders(headers)
        recordRecentNetworkCandidate(tabId, url, safeHeaders, normalizedFrame)

        val meta = tabMetadataMap[tabId] ?: PageMediaMetadata(pageTitle = tabPageTitleMap[tabId].orEmpty())
        val detected = classifyUrl(
            url = url,
            pageUrl = pageUrl,
            headers = safeHeaders,
            mimeHint = resourceMimeHint,
            titleHint = meta.pageTitle,
            metadata = meta,
            detectionSource = DetectionSource.NETWORK_INTERCEPT,
            tabId = tabId
        )?.copy(frameUrl = normalizedFrame)

        if (detected == null) {
            val shouldProbe = isSourceEnabled(searchSources, "Direct Media Headers") &&
                (allowExtensionlessProbe || isExtensionlessMediaCandidate(lower))
            if (shouldProbe) {
                val probeKey = "$tabId|probe|${MediaMetadataResolver.canonicalizeMediaUrl(url)}"
                if (probedUrls.putIfAbsent(probeKey, true) == null) {
                    launchForTab(tabId) {
                        probeExtensionlessStream(
                            tabId = tabId,
                            url = url,
                            pageUrl = pageUrl,
                            headers = safeHeaders,
                            titleHint = meta.pageTitle,
                            frameUrl = normalizedFrame,
                            detectionSource = DetectionSource.RESPONSE_PROBE,
                            subtitlesEnabled = subtitlesEnabled,
                            preferredSubtitleLang = preferredSubtitleLang
                        )
                    }
                }
            }
            return
        }

        if (detected.category == MediaCategory.IMAGE && isLikelyDecorativeImageUrl(lower)) {
            return
        }
        if (!isCategoryAndFormatAllowed(detected, searchSources)) return

        val dedupKey = "$tabId|${MediaMetadataResolver.computeDuplicateKey(detected)}"
        if (detected.isHls) {
            if (probedUrls.putIfAbsent(dedupKey, true) == null) {
                addOrUpdateItem(tabId, detected)
                launchForTab(tabId) { expandHlsPlaylist(tabId, detected, subtitlesEnabled, preferredSubtitleLang) }
            } else if (normalizedFrame.isNotBlank()) {
                attachFrameUrlIfMissing(tabId, detected.url, normalizedFrame)
            }
        } else if (detected.isDash) {
            if (probedUrls.putIfAbsent(dedupKey, true) == null) {
                addOrUpdateItem(tabId, detected)
                launchForTab(tabId) { inspectDashManifest(tabId, detected, preferredSubtitleLang) }
            } else if (normalizedFrame.isNotBlank()) {
                attachFrameUrlIfMissing(tabId, detected.url, normalizedFrame)
            }
        } else {
            if (probedUrls.putIfAbsent(dedupKey, true) == null) {
                addOrUpdateItem(tabId, detected)
                if (isSourceEnabled(searchSources, "Direct Media Headers") &&
                    !isLikelySingleUseTokenUrl(lower) &&
                    (detected.category == MediaCategory.VIDEO ||
                        detected.category == MediaCategory.AUDIO ||
                        detected.category == MediaCategory.IMAGE)
                ) {
                    launchForTab(tabId) { probeContentLength(tabId, detected) }
                }
            }
        }
    }

    /**
     * Called when MediaSource / SourceBuffer / URL.createObjectURL(MediaSource) activity is observed in JS.
     * Never exposes raw blob: URLs as downloadable targets; instead enriches and probes correlated network requests.
     */
    fun onMseMediaActivity(
        tabId: String,
        pageUrl: String,
        frameUrl: String,
        mimeCodecs: List<String>,
        recentUrls: List<String>,
        playerType: String = "",
        elementTitle: String = "",
        durationSec: Double = 0.0,
        headers: Map<String, String> = emptyMap(),
        searchSources: List<SearchSourceItem> = emptyList(),
        subtitlesEnabled: Boolean = true,
        preferredSubtitleLang: String = "English"
    ) {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val normalizedFrame = normalizeFrameKey(frameUrl.ifBlank { pageUrl })
        if (elementTitle.isNotBlank() || playerType.isNotBlank() || durationSec > 0.0) {
            onPageMetadataUpdated(
                tabId,
                pageUrl,
                PageMediaMetadata(
                    elementTitle = elementTitle,
                    playerType = playerType,
                    durationSec = durationSec,
                    frameUrl = normalizedFrame
                )
            )
        }

        val parsedVideoCodec = mimeCodecs.firstOrNull { it.contains("video/", true) || it.contains("avc1", true) || it.contains("hvc1", true) || it.contains("vp9", true) || it.contains("av01", true) }
            ?.substringAfter("codecs=", "")?.trim('"', '\'', ' ') ?: ""
        val parsedAudioCodec = mimeCodecs.firstOrNull { it.contains("audio/", true) || it.contains("mp4a", true) || it.contains("opus", true) || it.contains("vorbis", true) }
            ?.substringAfter("codecs=", "")?.trim('"', '\'', ' ') ?: ""

        // Correlate existing detected candidates on this frame/tab
        val list = tabMediaMap[tabId]
        var updatedExisting = false
        if (list != null) {
            synchronized(list) {
                for (i in list.indices) {
                    val cur = list[i]
                    if (cur.category == MediaCategory.VIDEO || cur.category == MediaCategory.AUDIO) {
                        val sameFrame = cur.frameUrl.isBlank() || normalizedFrame.isBlank() || cur.frameUrl == normalizedFrame
                        if (sameFrame && (!cur.mseCorrelated || cur.videoCodec.isBlank())) {
                            val nextItem = cur.copy(
                                mseCorrelated = true,
                                isActiveStream = true,
                                videoCodec = cur.videoCodec.ifBlank { parsedVideoCodec },
                                audioCodec = cur.audioCodec.ifBlank { parsedAudioCodec },
                                playerType = cur.playerType.ifBlank { playerType },
                                durationSec = if (cur.durationSec <= 0.0) durationSec else cur.durationSec,
                                confidenceScore = maxOf(cur.confidenceScore, 88)
                            )
                            list[i] = nextItem
                            updatedExisting = true
                        }
                    }
                }
            }
        }
        if (updatedExisting) emitUpdate()

        val recentDeq = recentNetworkByTab[tabId]?.toList().orEmpty()
        val combinedCandidates = LinkedHashSet<String>()
        recentUrls.forEach { raw ->
            val clean = raw.trim()
            if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
                combinedCandidates.add(clean)
            }
        }
        val nowMs = System.currentTimeMillis()
        recentDeq.filter { nowMs - it.tsMs <= 10_000L }.forEach { combinedCandidates.add(it.url) }

        val safeHeaders = sanitizeReplayHeaders(headers)
        for (candUrl in combinedCandidates.take(6)) {
            if (MediaMetadataResolver.isLikelyAdOrTrackingOrThumbnail(candUrl) ||
                MediaMetadataResolver.isStreamSegmentUrl(candUrl)
            ) continue
            val probeKey = "$tabId|mse|${MediaMetadataResolver.canonicalizeMediaUrl(candUrl)}"
            if (probedUrls.putIfAbsent(probeKey, true) == null) {
                launchForTab(tabId) {
                    probeExtensionlessStream(
                        tabId = tabId,
                        url = candUrl,
                        pageUrl = pageUrl,
                        headers = safeHeaders,
                        titleHint = elementTitle,
                        frameUrl = normalizedFrame,
                        detectionSource = DetectionSource.MEDIA_SOURCE_MSE,
                        subtitlesEnabled = subtitlesEnabled,
                        preferredSubtitleLang = preferredSubtitleLang,
                        videoCodecHint = parsedVideoCodec,
                        audioCodecHint = parsedAudioCodec,
                        playerTypeHint = playerType,
                        durationHint = durationSec,
                        mseCorrelated = true
                    )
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
        preferredSubtitleLang: String = "English",
        detectionSource: DetectionSource = if (fromFetchOrXhr) DetectionSource.FETCH_XHR_HOOK else DetectionSource.DOM_MEDIA,
        playerType: String = "",
        durationSec: Double = 0.0,
        dispositionName: String? = null
    ) {
        if (url.isBlank() || url.startsWith("blob:") || url.startsWith("data:")) return
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        if (fromFetchOrXhr && !isSourceEnabled(searchSources, "Fetch & XHR")) return
        if (!fromFetchOrXhr && !isSourceEnabled(searchSources, "DOM Hook")) return
        if (MediaMetadataResolver.isLikelyAdOrTrackingOrThumbnail(url, mimeHint)) return

        val cleanedDomTitle = cleanPageTitle(titleHint)
        if (cleanedDomTitle.isNotBlank()) {
            if (isTopFrame) {
                tabPageTitleMap[tabId] = cleanedDomTitle
                tabMetadataMap[tabId] = (tabMetadataMap[tabId] ?: PageMediaMetadata()).copy(pageTitle = cleanedDomTitle)
            } else {
                tabPageTitleMap.putIfAbsent(tabId, cleanedDomTitle)
            }
        }
        val meta = tabMetadataMap[tabId] ?: PageMediaMetadata(pageTitle = tabPageTitleMap[tabId].orEmpty().ifBlank { cleanedDomTitle })

        val cleanUrl = resolveUrl(pageUrl, url) ?: url
        val lower = cleanUrl.lowercase(Locale.ROOT).substringBefore('?').substringBefore('#')
        if (subtitlesEnabled && (lower.endsWith(".vtt") || lower.endsWith(".srt") || lower.endsWith(".ttml"))) {
            val subMime = when {
                lower.endsWith(".srt") -> "application/x-subrip"
                lower.endsWith(".ttml") -> "application/ttml+xml"
                else -> "text/vtt"
            }
            addSubtitleForTab(tabId, SubtitleTrack(url = cleanUrl, label = titleHint.ifBlank { "Subtitles" }, mimeType = subMime))
            return
        }

        if (MediaMetadataResolver.isStreamSegmentUrl(cleanUrl, mimeHint)) return

        val normalizedFrame = normalizeFrameKey(frameUrl.ifBlank { if (isTopFrame) pageUrl else "" })
        val safeHeaders = sanitizeReplayHeaders(headers)
        val effectiveSource = if (!isTopFrame && normalizedFrame.isNotBlank() && normalizedFrame != normalizeFrameKey(pageUrl)) {
            DetectionSource.IFRAME_EMBED
        } else {
            detectionSource
        }

        val classified = classifyUrl(
            url = cleanUrl,
            pageUrl = pageUrl,
            headers = safeHeaders,
            mimeHint = mimeHint,
            titleHint = meta.pageTitle,
            metadata = meta.copy(responseDispositionName = dispositionName.orEmpty().ifBlank { meta.responseDispositionName }),
            detectionSource = effectiveSource,
            tabId = tabId
        )

        if (classified == null) {
            if (fromFetchOrXhr && isSourceEnabled(searchSources, "Direct Media Headers")) {
                val probeKey = "$tabId|probe|${MediaMetadataResolver.canonicalizeMediaUrl(cleanUrl)}"
                if (probedUrls.putIfAbsent(probeKey, true) == null) {
                    launchForTab(tabId) {
                        probeExtensionlessStream(
                            tabId = tabId,
                            url = cleanUrl,
                            pageUrl = pageUrl,
                            headers = safeHeaders,
                            titleHint = meta.pageTitle,
                            frameUrl = normalizedFrame,
                            detectionSource = effectiveSource,
                            subtitlesEnabled = subtitlesEnabled,
                            preferredSubtitleLang = preferredSubtitleLang,
                            playerTypeHint = playerType,
                            durationHint = durationSec
                        )
                    }
                }
            }
            return
        }

        val item = classified.copy(
            isActiveStream = isPlaying || !fromFetchOrXhr,
            frameUrl = normalizedFrame,
            playerType = playerType.ifBlank { classified.playerType },
            durationSec = if (durationSec > 0.0) durationSec else classified.durationSec
        )
        if (!isCategoryAndFormatAllowed(item, searchSources)) return

        val itemFamily = item.familyKey.ifBlank { mediaFamilyKey(item.url) }
        if (isPlaying && item.category == MediaCategory.VIDEO) {
            if (normalizedFrame.isNotBlank()) activeFrameUrlByTab[tabId] = normalizedFrame
            replaceActiveVideoFamily(tabId, itemFamily, keepUrl = cleanUrl)
        }

        val dedupKey = "$tabId|${MediaMetadataResolver.computeDuplicateKey(item)}"
        if (probedUrls.putIfAbsent(dedupKey, true) == null) {
            addOrUpdateItem(tabId, item.copy(familyKey = itemFamily))
            when {
                item.isHls -> launchForTab(tabId) {
                    expandHlsPlaylist(tabId, item.copy(familyKey = itemFamily), subtitlesEnabled, preferredSubtitleLang)
                }
                item.isDash -> launchForTab(tabId) {
                    inspectDashManifest(tabId, item.copy(familyKey = itemFamily), preferredSubtitleLang)
                }
                isSourceEnabled(searchSources, "Direct Media Headers") &&
                    !isLikelySingleUseTokenUrl(cleanUrl.lowercase(Locale.ROOT)) &&
                    (item.category == MediaCategory.VIDEO || item.category == MediaCategory.AUDIO) -> launchForTab(tabId) {
                    probeContentLength(tabId, item.copy(familyKey = itemFamily))
                }
            }
        } else if (isPlaying) {
            promoteActiveStream(tabId, cleanUrl, itemFamily)
        }
    }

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
        val removedItems = mutableListOf<DetectedMediaItem>()
        synchronized(list) {
            val didRemove = list.removeAll { item ->
                if (item.category != MediaCategory.VIDEO) return@removeAll false
                val itemFrame = normalizeFrameKey(item.frameUrl)
                if (itemFrame.isBlank() || itemFrame == pageNorm) return@removeAll false
                val noLongerMounted = itemFrame in removedFrames ||
                    (nextSet.isNotEmpty() && itemFrame !in nextSet && !isSameFrameOrigin(itemFrame, nextSet))
                if (noLongerMounted) removedItems.add(item)
                noLongerMounted
            }
            if (didRemove) changed = true
        }
        if (changed) {
            removedItems.forEach { probedUrls.remove("$tabId|${MediaMetadataResolver.computeDuplicateKey(it)}") }
            val activeFrame = activeFrameUrlByTab[tabId]
            if (!activeFrame.isNullOrBlank() && activeFrame in removedFrames) {
                activeFrameUrlByTab.remove(tabId)
                activeVideoFamilyByTab.remove(tabId)
            }
            emitUpdate()
        }
    }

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
        val removedItems = mutableListOf<DetectedMediaItem>()
        synchronized(list) {
            val didRemove = list.removeAll { item ->
                if (item.category != MediaCategory.VIDEO) return@removeAll false
                val itemFrame = normalizeFrameKey(item.frameUrl)
                if (itemFrame.isBlank()) return@removeAll false
                val differentServer = itemFrame != normalizedFrame && !isSameFrameOrigin(itemFrame, setOf(normalizedFrame))
                if (differentServer) removedItems.add(item)
                differentServer
            }
            if (didRemove) changed = true
        }
        if (changed) {
            removedItems.forEach { probedUrls.remove("$tabId|${MediaMetadataResolver.computeDuplicateKey(it)}") }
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
                    val removed = mutableListOf<DetectedMediaItem>()
                    val didRemove = list.removeAll { item ->
                        val itemFam = item.familyKey.ifBlank { mediaFamilyKey(item.url) }
                        val sameActiveFamily = !activeFamily.isNullOrBlank() && itemFam == activeFamily
                        val shouldDrop = item.url in removedDomUrls && item.url != resolvedPlaying && !sameActiveFamily
                        if (shouldDrop) removed.add(item)
                        shouldDrop
                    }
                    removed.forEach { probedUrls.remove("$tabId|${MediaMetadataResolver.computeDuplicateKey(it)}") }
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

    private fun recordRecentNetworkCandidate(
        tabId: String,
        url: String,
        headers: Map<String, String>,
        frameUrl: String
    ) {
        val deq = recentNetworkByTab.getOrPut(tabId) { ArrayDeque() }
        synchronized(deq) {
            while (deq.size >= 24) deq.removeFirst()
            deq.addLast(RecentNetworkCandidate(url, headers, frameUrl, System.currentTimeMillis()))
        }
    }

    private fun replaceActiveVideoFamily(tabId: String, newFamilyKey: String, keepUrl: String = "") {
        if (newFamilyKey.isBlank()) return
        val prevFamily = activeVideoFamilyByTab.put(tabId, newFamilyKey)
        if (prevFamily == newFamilyKey) return
        val list = tabMediaMap[tabId] ?: return
        var changed = false
        val removedItems = mutableListOf<DetectedMediaItem>()
        synchronized(list) {
            val didRemove = list.removeAll { item ->
                if (item.category != MediaCategory.VIDEO) return@removeAll false
                if (keepUrl.isNotBlank() && item.url == keepUrl) return@removeAll false
                val itemFam = item.familyKey.ifBlank { mediaFamilyKey(item.url) }
                val shouldDrop = itemFam != newFamilyKey
                if (shouldDrop) removedItems.add(item)
                shouldDrop
            }
            if (didRemove) changed = true
        }
        removedItems.forEach { probedUrls.remove("$tabId|${MediaMetadataResolver.computeDuplicateKey(it)}") }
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
        val path = lowerUrl.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('/', "").substringAfterLast('.', "")
        if (ext in STATIC_NON_MEDIA_EXTENSIONS) return false
        if (lowerUrl.contains("videoplayback") ||
            lowerUrl.contains("mime=video") ||
            lowerUrl.contains("mime=audio") ||
            lowerUrl.contains("/stream") ||
            lowerUrl.contains("/manifest") ||
            lowerUrl.contains("/playlist") ||
            lowerUrl.contains("/hls/") ||
            lowerUrl.contains("/dash/") ||
            lowerUrl.contains("/video/") ||
            lowerUrl.contains("/audio/") ||
            lowerUrl.contains("/media/") ||
            lowerUrl.contains("/get_video") ||
            lowerUrl.contains("/get_file") ||
            lowerUrl.contains("/download") ||
            lowerUrl.contains("/dl/") ||
            lowerUrl.contains("master.txt") ||
            lowerUrl.contains("index.txt") ||
            lowerUrl.contains("playlist.txt") ||
            lowerUrl.contains("stream.txt")
        ) {
            return true
        }
        // True extensionless API endpoints (e.g. https://api.example.com/v2/file/948192?token=...)
        return ext.isBlank() && path.length > 10 && !path.endsWith("/")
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

    private suspend fun probeExtensionlessStream(
        tabId: String,
        url: String,
        pageUrl: String,
        headers: Map<String, String>,
        titleHint: String = "",
        frameUrl: String = "",
        detectionSource: DetectionSource = DetectionSource.RESPONSE_PROBE,
        subtitlesEnabled: Boolean = true,
        preferredSubtitleLang: String = "English",
        videoCodecHint: String = "",
        audioCodecHint: String = "",
        playerTypeHint: String = "",
        durationHint: Double = 0.0,
        mseCorrelated: Boolean = false
    ) {
        if (!isCurrentPageForTab(tabId, pageUrl)) return
        val probe = MediaProber.probeMedia(
            url = url,
            rawHeaders = headers,
            clientProvider = clientProvider,
            forceSignatureSniff = true
        ) ?: return

        if (!isCurrentPageForTab(tabId, pageUrl)) return
        if (!probe.isPlayableMedia) return
        if (probe.isSegmentOnly) return

        val meta = (tabMetadataMap[tabId] ?: PageMediaMetadata()).copy(
            pageTitle = titleHint.ifBlank { tabPageTitleMap[tabId].orEmpty() },
            responseDispositionName = probe.suggestedFileName.orEmpty()
        )
        val finalUrl = probe.finalUrl.ifBlank { url }
        val resolvedName = MediaMetadataResolver.resolveSmartFileName(
            url = finalUrl,
            metadata = meta,
            fallbackExt = formatToExtension(probe.format, probe.category)
        )
        val safeHeaders = sanitizeReplayHeaders(headers)
        val referer = safeHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: pageUrl
        val ua = safeHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty()
        val inferredQuality = MediaMetadataResolver.inferQualityFromHints(
            url = finalUrl,
            name = resolvedName,
            category = probe.category,
            format = probe.format
        )
        val score = MediaMetadataResolver.scoreCandidate(
            url = finalUrl,
            category = probe.category,
            isHls = probe.isHls,
            isDash = probe.isDash,
            sizeBytes = probe.contentLength,
            bandwidth = 0L,
            resolution = inferredQuality,
            mseCorrelated = mseCorrelated,
            detectionSource = detectionSource,
            mimeType = probe.mimeType,
            name = resolvedName
        )

        val item = DetectedMediaItem(
            id = "m_${finalUrl.hashCode().toUInt()}",
            name = resolvedName,
            url = finalUrl,
            pageUrl = pageUrl,
            category = probe.category,
            format = probe.format,
            resolution = inferredQuality,
            sizeBytes = probe.contentLength,
            headers = safeHeaders,
            isHls = probe.isHls,
            isDash = probe.isDash,
            subtitles = getSubtitlesForTab(tabId),
            familyKey = mediaFamilyKey(finalUrl),
            frameUrl = frameUrl,
            mimeType = probe.mimeType,
            videoCodec = videoCodecHint,
            audioCodec = audioCodecHint,
            durationSec = durationHint,
            referer = referer,
            userAgent = ua,
            playerType = playerTypeHint.ifBlank { meta.playerType },
            detectionSource = detectionSource,
            confidenceScore = score,
            canonicalKey = MediaMetadataResolver.canonicalizeMediaUrl(finalUrl),
            mseCorrelated = mseCorrelated,
            tabId = tabId
        )
        addOrUpdateItem(tabId, item)
        if (probe.isHls) {
            expandHlsPlaylist(tabId, item, subtitlesEnabled, preferredSubtitleLang)
        } else if (probe.isDash) {
            inspectDashManifest(tabId, item, preferredSubtitleLang)
        }
    }

    private fun classifyUrl(
        url: String,
        pageUrl: String,
        headers: Map<String, String>,
        mimeHint: String = "",
        titleHint: String = "",
        metadata: PageMediaMetadata = PageMediaMetadata(),
        detectionSource: DetectionSource = DetectionSource.NETWORK_INTERCEPT,
        tabId: String = ""
    ): DetectedMediaItem? {
        val path = runCatching { URI(url).path?.lowercase(Locale.ROOT) ?: "" }
            .getOrDefault(url.lowercase(Locale.ROOT).substringBefore('?'))
        val lower = url.lowercase(Locale.ROOT)
        val mimeLower = mimeHint.lowercase(Locale.ROOT)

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
        val resolvedMime: String
        when {
            isHls -> {
                category = MediaCategory.VIDEO
                format = "HLS"
                resolvedMime = "application/vnd.apple.mpegurl"
            }
            isDash -> {
                category = MediaCategory.VIDEO
                format = "DASH"
                resolvedMime = "application/dash+xml"
            }
            matchedVideoExt != null || mimeLower.startsWith("video/") || lower.contains("mime=video") -> {
                category = MediaCategory.VIDEO
                format = when {
                    matchedVideoExt != null -> matchedVideoExt.removePrefix(".").uppercase(Locale.ROOT)
                    mimeLower.contains("webm") -> "WEBM"
                    mimeLower.contains("matroska") -> "MKV"
                    mimeLower.contains("quicktime") -> "MOV"
                    mimeLower.contains("x-m4v") -> "M4V"
                    else -> "MP4"
                }
                resolvedMime = mimeLower.ifBlank { "video/${format.lowercase(Locale.ROOT)}" }
            }
            matchedAudioExt != null || mimeLower.startsWith("audio/") || lower.contains("mime=audio") -> {
                category = MediaCategory.AUDIO
                format = when {
                    matchedAudioExt != null -> matchedAudioExt.removePrefix(".").uppercase(Locale.ROOT)
                    mimeLower.contains("opus") -> "OPUS"
                    mimeLower.contains("ogg") -> "OGG"
                    mimeLower.contains("flac") -> "FLAC"
                    mimeLower.contains("wav") -> "WAV"
                    mimeLower.contains("aac") -> "AAC"
                    mimeLower.contains("mp4") -> "M4A"
                    else -> "MP3"
                }
                resolvedMime = mimeLower.ifBlank { "audio/${format.lowercase(Locale.ROOT)}" }
            }
            matchedImageExt != null || mimeLower.startsWith("image/") -> {
                category = MediaCategory.IMAGE
                format = (matchedImageExt ?: ".jpg").removePrefix(".").uppercase(Locale.ROOT)
                resolvedMime = mimeLower.ifBlank { "image/${format.lowercase(Locale.ROOT)}" }
            }
            matchedOtherExt != null -> {
                category = MediaCategory.OTHER
                format = matchedOtherExt.removePrefix(".").uppercase(Locale.ROOT)
                resolvedMime = mimeLower
            }
            else -> return null
        }

        val effectiveMeta = metadata.copy(pageTitle = metadata.pageTitle.ifBlank { titleHint })
        val rawName = if (hasAdvancedMetadata(effectiveMeta)) {
            MediaMetadataResolver.resolveSmartFileName(
                url = url,
                metadata = effectiveMeta,
                fallbackExt = formatToExtension(format, category)
            )
        } else {
            resolveSmartMediaFileName(
                mediaUrl = url,
                pageUrl = pageUrl,
                titleHint = titleHint,
                format = format
            )
        }
        val cleanHeaders = sanitizeReplayHeaders(headers)
        val referer = cleanHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: pageUrl
        val ua = cleanHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty()
        val inferredQuality = MediaMetadataResolver.inferQualityFromHints(
            url = url,
            name = rawName,
            category = category,
            format = format
        )
        val score = MediaMetadataResolver.scoreCandidate(
            url = url,
            category = category,
            isHls = isHls,
            isDash = isDash,
            sizeBytes = -1L,
            bandwidth = 0L,
            resolution = inferredQuality,
            mseCorrelated = false,
            detectionSource = detectionSource,
            mimeType = resolvedMime,
            name = rawName
        )

        return DetectedMediaItem(
            id = "m_${url.hashCode().toUInt()}",
            name = rawName,
            url = url,
            pageUrl = pageUrl,
            category = category,
            format = format,
            resolution = inferredQuality,
            headers = cleanHeaders,
            isHls = isHls,
            isDash = isDash,
            familyKey = mediaFamilyKey(url),
            mimeType = resolvedMime,
            referer = referer,
            userAgent = ua,
            playerType = metadata.playerType,
            detectionSource = detectionSource,
            confidenceScore = score,
            canonicalKey = MediaMetadataResolver.canonicalizeMediaUrl(url),
            durationSec = metadata.durationSec,
            tabId = tabId
        )
    }

    private fun hasAdvancedMetadata(meta: PageMediaMetadata): Boolean =
        meta.mediaSpecificTitle.isNotBlank() ||
            meta.jsonLdTitle.isNotBlank() ||
            meta.ogTitle.isNotBlank() ||
            meta.playerConfigTitle.isNotBlank() ||
            meta.manifestTitle.isNotBlank() ||
            meta.responseDispositionName.isNotBlank() ||
            meta.elementTitle.isNotBlank()

    private suspend fun probeContentLength(tabId: String, item: DetectedMediaItem) {
        val probe = MediaProber.probeMedia(
            url = item.url,
            rawHeaders = item.headers,
            clientProvider = clientProvider,
            forceSignatureSniff = false
        ) ?: return

        if (probe.isHtmlOrError || probe.isSegmentOnly) {
            // Remove false-positive HTML page or raw chunk if misdetected from extension
            removeCandidateById(tabId, item.id)
            return
        }

        val updatedCategory = if (probe.category != MediaCategory.OTHER) probe.category else item.category
        val updatedFormat = if (probe.format.isNotBlank() && probe.format != "MEDIA") probe.format else item.format
        val resolvedDisp = probe.suggestedFileName
        val upgradedName = if (!resolvedDisp.isNullOrBlank() && !isGenericOrRandomFileName(resolvedDisp)) {
            resolvedDisp.replace(ILLEGAL_FILENAME_CHARS_REGEX, "_").take(84)
        } else {
            item.name
        }
        val newScore = MediaMetadataResolver.scoreCandidate(
            url = item.url,
            category = updatedCategory,
            isHls = item.isHls || probe.isHls,
            isDash = item.isDash || probe.isDash,
            sizeBytes = probe.contentLength,
            bandwidth = item.bandwidth,
            resolution = item.resolution,
            mseCorrelated = item.mseCorrelated,
            detectionSource = item.detectionSource,
            mimeType = probe.mimeType.ifBlank { item.mimeType },
            name = upgradedName
        )

        if (probe.contentLength > 0L || updatedCategory != item.category || upgradedName != item.name || newScore != item.confidenceScore) {
            addOrUpdateItem(
                tabId,
                item.copy(
                    name = upgradedName,
                    sizeBytes = if (probe.contentLength > 0L) probe.contentLength else item.sizeBytes,
                    category = updatedCategory,
                    format = updatedFormat,
                    mimeType = probe.mimeType.ifBlank { item.mimeType },
                    confidenceScore = newScore
                )
            )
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
            if (!body.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")) {
                Log.d(TAG, "Ignoring non-M3U8 HLS response for ${MediaMetadataResolver.redactSensitiveUrl(master.url)}")
                return@runCatching
            }

            // Detect DRM-only HLS encryption cleanly without circumventing
            val isDrmLocked = body.contains("METHOD=SAMPLE-AES", ignoreCase = true) ||
                body.contains("com.apple.streamingkeydelivery", ignoreCase = true) ||
                body.contains("urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed", ignoreCase = true)
            if (isDrmLocked) {
                Log.i(TAG, "Skipping DRM-protected HLS stream: ${MediaMetadataResolver.redactSensitiveUrl(master.url)}")
                removeCandidateById(tabId, master.id)
                return@runCatching
            }

            val parsedAudioLangs = body.lines()
                .filter { it.trim().startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO", ignoreCase = true) }
                .mapNotNull { line ->
                    val name = HLS_NAME_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                    val lang = HLS_LANG_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                    listOfNotNull(name, lang?.uppercase(Locale.ROOT)).distinct().joinToString(" ").takeIf { it.isNotBlank() }
                }
                .distinct()

            if (subtitlesEnabled && body.contains("#EXT-X-MEDIA:") && body.contains("TYPE=SUBTITLES", ignoreCase = true)) {
                val prefLower = preferredSubtitleLang.trim().lowercase(Locale.ROOT)
                val prefCode = prefLower.take(2)
                val parsedSubs = body.lines()
                    .filter { it.trim().startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=SUBTITLES", ignoreCase = true) }
                    .mapNotNull { line ->
                        val uri = HLS_URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                        if (uri.isNullOrBlank()) return@mapNotNull null
                        val lang = HLS_LANG_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1) ?: "en"
                        val name = HLS_NAME_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1) ?: lang
                        val subUrl = resolveUrl(master.url, uri) ?: uri
                        SubtitleTrack(subUrl, name, lang, "text/vtt")
                    }
                    .sortedByDescending { track ->
                        val l = track.language.lowercase(Locale.ROOT)
                        val n = track.label.lowercase(Locale.ROOT)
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
            val meta = tabMetadataMap[tabId] ?: PageMediaMetadata(pageTitle = knownTitle)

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
                        val codecsAttr = HLS_CODECS_ATTR_REGEX.find(pendingInfo)?.groupValues?.getOrNull(1).orEmpty()
                        val vCodec = codecsAttr.split(',').map { it.trim() }.firstOrNull {
                            it.startsWith("avc", true) || it.startsWith("hvc", true) ||
                                it.startsWith("hev", true) || it.startsWith("vp", true) || it.startsWith("av01", true)
                        }.orEmpty()
                        val aCodec = codecsAttr.split(',').map { it.trim() }.firstOrNull {
                            it.startsWith("mp4a", true) || it.startsWith("ac-3", true) ||
                                it.startsWith("ec-3", true) || it.startsWith("opus", true)
                        }.orEmpty()

                        val labelRes = height.ifBlank {
                            if (bw > 0) "${bw / 1000}kbps" else "Stream"
                        }
                        val resolvedVariantName = if (hasAdvancedMetadata(meta)) {
                            MediaMetadataResolver.resolveSmartFileName(
                                url = master.url,
                                metadata = meta.copy(
                                    manifestTitle = meta.manifestTitle.ifBlank {
                                        if (!isGenericOrRandomFileName(master.name)) master.name else ""
                                    }
                                ),
                                fallbackExt = "mp4",
                                resolution = height.ifBlank { labelRes }
                            )
                        } else {
                            resolveSmartMediaFileName(
                                mediaUrl = master.url,
                                pageUrl = master.pageUrl,
                                titleHint = knownTitle,
                                format = "HLS",
                                quality = height.ifBlank { labelRes },
                                dispositionName = if (!isGenericOrRandomFileName(master.name)) master.name else null
                            )
                        }
                        val vScore = MediaMetadataResolver.scoreCandidate(
                            url = variantUrl,
                            category = MediaCategory.VIDEO,
                            isHls = true,
                            isDash = false,
                            sizeBytes = -1L,
                            bandwidth = bw,
                            resolution = labelRes,
                            mseCorrelated = master.mseCorrelated,
                            detectionSource = DetectionSource.MANIFEST_VARIANT,
                            mimeType = "application/vnd.apple.mpegurl",
                            name = resolvedVariantName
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
                                familyKey = masterFamily,
                                videoCodec = vCodec,
                                audioCodec = aCodec,
                                hasSeparateAudio = parsedAudioLangs.isNotEmpty(),
                                audioTracks = parsedAudioLangs,
                                detectionSource = DetectionSource.MANIFEST_VARIANT,
                                confidenceScore = vScore,
                                canonicalKey = MediaMetadataResolver.canonicalizeMediaUrl(variantUrl),
                                variantsCount = variants.size + 1
                            )
                        )
                        pendingInfo = null
                    }
                }
                if (variants.isNotEmpty() && isCurrentPageForTab(tabId, master.pageUrl)) {
                    val count = variants.size
                    val list = tabMediaMap.getOrPut(tabId) { mutableListOf() }
                    synchronized(list) {
                        list.removeAll { it.id == master.id }
                        variants.forEach { v ->
                            val canonicalV = MediaMetadataResolver.canonicalizeMediaUrl(v.url)
                            val updatedV = v.copy(variantsCount = count)
                            if (list.none { it.url == updatedV.url || MediaMetadataResolver.areDuplicates(it, updatedV) || it.canonicalKey == canonicalV && it.resolution == updatedV.resolution }) {
                                list.add(updatedV)
                            }
                        }
                    }
                    emitUpdate()
                }
            } else if (body.contains("#EXTINF:")) {
                val totalSec = HLS_EXTINF_REGEX.findAll(body)
                    .mapNotNull { it.groupValues[1].toDoubleOrNull() }
                    .sum()
                val isLive = !body.contains("#EXT-X-ENDLIST", ignoreCase = true)
                if ((totalSec > 0.0 || isLive) && isCurrentPageForTab(tabId, master.pageUrl)) {
                    val estimatedBytes = if (totalSec > 0.0 && !isLive) (totalSec * 180_000.0).toLong() else master.sizeBytes
                    val refreshedName = if (isGenericOrRandomFileName(master.name) && knownTitle.isNotBlank()) {
                        resolveSmartMediaFileName(master.url, master.pageUrl, knownTitle, master.format, master.resolution)
                    } else master.name
                    val labelRes = if (isLive) "LIVE" else if (master.resolution.isBlank()) "${totalSec.toInt()}s" else master.resolution
                    addOrUpdateItem(
                        tabId,
                        master.copy(
                            name = refreshedName,
                            sizeBytes = estimatedBytes,
                            resolution = labelRes,
                            durationSec = totalSec,
                            isLive = isLive,
                            hasSeparateAudio = parsedAudioLangs.isNotEmpty(),
                            audioTracks = parsedAudioLangs
                        )
                    )
                }
            }
        }
    }

    private fun inspectDashManifest(
        tabId: String,
        master: DetectedMediaItem,
        preferredLanguage: String = "English"
    ) {
        runCatching {
            val reqBuilder = Request.Builder().url(master.url).get()
            sanitizeReplayHeaders(master.headers).forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
            reqBuilder.header("Accept-Encoding", "identity")
            val body = clientProvider().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching
                resp.body?.string() ?: return@runCatching
            }
            if (!body.contains("<MPD", ignoreCase = true)) return@runCatching
            val parsed = DashManifestParser.parse(master.url, body) ?: return@runCatching

            if (parsed.drmSchemes.isNotEmpty() && parsed.videoReps.all { it.isDrmProtected }) {
                Log.i(TAG, "Skipping DRM-protected DASH manifest: ${MediaMetadataResolver.redactSensitiveUrl(master.url)}")
                removeCandidateById(tabId, master.id)
                return@runCatching
            }

            if (!isCurrentPageForTab(tabId, master.pageUrl)) return@runCatching
            val pair = DashManifestParser.selectCompatibleVideoAudioPair(
                videoReps = parsed.videoReps,
                audioReps = parsed.audioReps,
                preferredQuality = "Best",
                preferredLanguage = preferredLanguage
            )
            val bestVideo = pair.first
            val bestAudio = pair.second
            val res = bestVideo?.let { if (it.height > 0) "${it.height}p" else "" }.orEmpty()
            val bw = (bestVideo?.bandwidth ?: 0L) + (bestAudio?.bandwidth ?: 0L)
            val estSize = if (parsed.durationSeconds > 0.0 && bw > 0L) {
                ((parsed.durationSeconds * bw) / 8.0).toLong()
            } else master.sizeBytes

            val audioLabels = parsed.audioReps.mapNotNull { it.language.takeIf(String::isNotBlank) }.distinct()
            val meta = (tabMetadataMap[tabId] ?: PageMediaMetadata(pageTitle = tabPageTitleMap[tabId].orEmpty()))
                .copy(manifestTitle = parsed.title)
            val resolvedName = if (parsed.title.isNotBlank() || hasAdvancedMetadata(meta)) {
                MediaMetadataResolver.resolveSmartFileName(
                    url = master.url,
                    metadata = meta,
                    fallbackExt = "mp4",
                    resolution = res
                )
            } else master.name

            addOrUpdateItem(
                tabId,
                master.copy(
                    name = resolvedName,
                    resolution = res.ifBlank { master.resolution },
                    bandwidth = bw.coerceAtLeast(master.bandwidth),
                    sizeBytes = estSize,
                    videoCodec = bestVideo?.codecs.orEmpty(),
                    audioCodec = bestAudio?.codecs.orEmpty(),
                    durationSec = parsed.durationSeconds,
                    hasSeparateAudio = parsed.audioReps.isNotEmpty(),
                    audioTracks = audioLabels,
                    isLive = parsed.isDynamic,
                    variantsCount = parsed.videoReps.size,
                    detectionSource = DetectionSource.MANIFEST_VARIANT,
                    confidenceScore = maxOf(master.confidenceScore, 92)
                )
            )
        }
    }

    private fun removeCandidateById(tabId: String, id: String) {
        val list = tabMediaMap[tabId] ?: return
        var removed = false
        synchronized(list) {
            removed = list.removeAll { it.id == id }
        }
        if (removed) emitUpdate()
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
        val itemWithSubAndCanon = item.let { base ->
            val subs = if (base.subtitles.isEmpty()) getSubtitlesForTab(tabId) else base.subtitles
            val canon = base.canonicalKey.ifBlank { MediaMetadataResolver.canonicalizeMediaUrl(base.url) }
            base.copy(subtitles = subs, canonicalKey = canon, tabId = base.tabId.ifBlank { tabId })
        }
        val list = tabMediaMap.getOrPut(tabId) { mutableListOf() }
        synchronized(list) {
            val idx = list.indexOfFirst { existing ->
                existing.id == itemWithSubAndCanon.id ||
                    existing.url == itemWithSubAndCanon.url ||
                    MediaMetadataResolver.areDuplicates(existing, itemWithSubAndCanon)
            }
            if (idx >= 0) {
                val prev = list[idx]
                list[idx] = itemWithSubAndCanon.copy(
                    id = prev.id,
                    name = if (isGenericOrRandomFileName(itemWithSubAndCanon.name) && !isGenericOrRandomFileName(prev.name)) prev.name else itemWithSubAndCanon.name,
                    sizeBytes = if (itemWithSubAndCanon.sizeBytes > 0L) itemWithSubAndCanon.sizeBytes else prev.sizeBytes,
                    resolution = itemWithSubAndCanon.resolution.ifBlank { prev.resolution },
                    bandwidth = maxOf(itemWithSubAndCanon.bandwidth, prev.bandwidth),
                    isActiveStream = prev.isActiveStream || itemWithSubAndCanon.isActiveStream,
                    familyKey = itemWithSubAndCanon.familyKey.ifBlank { prev.familyKey },
                    frameUrl = itemWithSubAndCanon.frameUrl.ifBlank { prev.frameUrl },
                    videoCodec = itemWithSubAndCanon.videoCodec.ifBlank { prev.videoCodec },
                    audioCodec = itemWithSubAndCanon.audioCodec.ifBlank { prev.audioCodec },
                    playerType = itemWithSubAndCanon.playerType.ifBlank { prev.playerType },
                    confidenceScore = maxOf(prev.confidenceScore, itemWithSubAndCanon.confidenceScore),
                    mseCorrelated = prev.mseCorrelated || itemWithSubAndCanon.mseCorrelated,
                    durationSec = if (itemWithSubAndCanon.durationSec > 0.0) itemWithSubAndCanon.durationSec else prev.durationSec,
                    audioTracks = if (itemWithSubAndCanon.audioTracks.isNotEmpty()) itemWithSubAndCanon.audioTracks else prev.audioTracks,
                    hasSeparateAudio = prev.hasSeparateAudio || itemWithSubAndCanon.hasSeparateAudio,
                    variantsCount = maxOf(prev.variantsCount, itemWithSubAndCanon.variantsCount)
                )
            } else {
                list.add(0, itemWithSubAndCanon)
            }
        }
        emitUpdate()
    }

    private fun emitUpdate() {
        _mediaByTab.value = tabMediaMap.mapValues { sortDetectedMedia(it.value.toList()) }
    }

    private fun formatToExtension(format: String, category: MediaCategory): String {
        val clean = format.substringBefore(' ').trim().lowercase(Locale.ROOT)
        return when {
            clean == "hls" || clean == "dash" -> "mp4"
            clean.isNotBlank() && clean != "media" && clean != "audio" -> clean
            category == MediaCategory.AUDIO -> "mp3"
            category == MediaCategory.IMAGE -> "jpg"
            else -> "mp4"
        }
    }

    companion object {
        private const val TAG = "MediaExtractorEngine"

        private val VIDEO_EXTS = hashSetOf(
            ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".flv", ".3gp",
            ".wmv", ".m2ts", ".ts", ".ogv", ".mpeg", ".mpg"
        )
        private val AUDIO_EXTS = hashSetOf(".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav", ".wma")
        private val IMAGE_EXTS = hashSetOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp")
        private val OTHER_EXTS = hashSetOf(".zip", ".rar", ".7z", ".pdf", ".apk")
        private val STATIC_NON_MEDIA_EXTENSIONS = hashSetOf(
            "js", "mjs", "css", "html", "htm", "xhtml", "svg", "woff", "woff2", "ttf", "otf", "eot", "ico", "map"
        )

        private val ILLEGAL_FILENAME_CHARS_REGEX = Regex("[\\\\/:*?\"<>|]")
        private val DISPOSITION_PARAM_REGEX = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";\\r\\n]+)", RegexOption.IGNORE_CASE)
        private val HLS_URI_ATTR_REGEX = Regex("URI=\"([^\"]+)\"")
        private val HLS_LANG_ATTR_REGEX = Regex("LANGUAGE=\"([^\"]+)\"")
        private val HLS_NAME_ATTR_REGEX = Regex("NAME=\"([^\"]+)\"")
        private val HLS_RES_ATTR_REGEX = Regex("RESOLUTION=(\\d+x\\d+)")
        private val HLS_BW_ATTR_REGEX = Regex("BANDWIDTH=(\\d+)")
        private val HLS_CODECS_ATTR_REGEX = Regex("CODECS=\"([^\"]+)\"")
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
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""
                val host = uri.host?.lowercase(Locale.ROOT) ?: ""
                val path = (uri.path ?: "").trimEnd('/')
                "$scheme://$host$path"
            }.getOrDefault(clean.substringBefore('?').lowercase(Locale.ROOT))
        }

        private fun isSameFrameOrigin(frameKey: String, candidateKeys: Set<String>): Boolean {
            val host = runCatching { URI(frameKey).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
            if (host.isBlank()) return false
            return candidateKeys.any { cand ->
                runCatching { URI(cand).host?.lowercase(Locale.ROOT) == host }.getOrDefault(false)
            }
        }

        fun sanitizeReplayHeaders(raw: Map<String, String>): Map<String, String> {
            if (raw.isEmpty()) return emptyMap()
            return buildMap {
                raw.forEach { (k, v) ->
                    val lower = k.trim().lowercase(Locale.ROOT)
                    if (v.isNotBlank() && lower !in UNSAFE_REPLAY_HEADERS && !lower.startsWith("sec-fetch-")) {
                        put(k.trim(), v.trim())
                    }
                }
            }
        }

        fun mediaFamilyKey(url: String): String {
            return runCatching {
                val uri = URI(url)
                val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
                val rawPath = (uri.path ?: "").trimEnd('/')
                val lowerPath = rawPath.lowercase(Locale.ROOT)
                val isPlaylist = lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".mpd") ||
                    url.lowercase(Locale.ROOT).contains(".m3u8?") || url.lowercase(Locale.ROOT).contains(".mpd?")
                val segments = rawPath.split('/').filter { it.isNotBlank() }
                if (segments.isEmpty()) return@runCatching host
                if (isPlaylist) {
                    val dirSegments = segments.dropLast(1).filterNot { QUALITY_DIR_SEGMENT_REGEX.matches(it) }
                    val leafStem = segments.last().substringBeforeLast('.').replace(QUALITY_TAG_SUFFIX_REGEX, "").lowercase(Locale.ROOT)
                    val isGenericLeaf = GENERIC_STEM_REGEX.matches(leafStem) || leafStem.isBlank()
                    val suffix = if (isGenericLeaf) "" else "/$leafStem"
                    "$host/${dirSegments.joinToString("/")}$suffix".lowercase(Locale.ROOT)
                } else {
                    val dirSegments = segments.dropLast(1).filterNot { QUALITY_DIR_SEGMENT_REGEX.matches(it) }
                    val stem = segments.last().substringBeforeLast('.').replace(QUALITY_TAG_SUFFIX_REGEX, "").lowercase(Locale.ROOT)
                    "$host/${dirSegments.joinToString("/")}/$stem".lowercase(Locale.ROOT)
                }
            }.getOrDefault(url.substringBefore('?').lowercase(Locale.ROOT))
        }

        fun parseContentDispositionFileName(headerVal: String?): String? =
            MediaMetadataResolver.parseContentDispositionFileName(headerVal)

        fun isGenericOrRandomFileName(fileName: String): Boolean =
            MediaMetadataResolver.isGenericOrRandomFileName(fileName)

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
            if (cleaned.lowercase(Locale.ROOT) in GENERIC_PAGE_TITLES) return ""
            return cleaned.take(56)
        }

        fun extractReadableTitleFromUrl(pageUrl: String): String {
            if (pageUrl.isBlank()) return ""
            val path = runCatching { URI(pageUrl).path }.getOrNull() ?: return ""
            val segments = path.split('/').filter { it.isNotBlank() }
            for (seg in segments.asReversed()) {
                val decoded = runCatching { java.net.URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)
                val noExt = decoded.replace(PAGE_EXT_REGEX, "").trim()
                val lower = noExt.lowercase(Locale.ROOT)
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
            val ext = when (format.uppercase(Locale.ROOT)) {
                "HLS", "DASH" -> "mp4"
                else -> format.substringBefore(' ').lowercase(Locale.ROOT).ifBlank { "mp4" }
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

            if (!dispositionName.isNullOrBlank() && !isGenericOrRandomFileName(dispositionName)) {
                return withQualityAndSanitize(dispositionName, format == "HLS" || format == "DASH")
            }

            val fromQuery = runCatching {
                val q = URI(mediaUrl).rawQuery ?: return@runCatching null
                for (pair in q.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    if (pair.substring(0, eq).lowercase(Locale.ROOT) !in QUERY_FILE_KEYS) continue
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
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""
                val host = uri.host?.lowercase(Locale.ROOT) ?: ""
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
                if (a.confidenceScore != b.confidenceScore) {
                    return@sortedWith b.confidenceScore.compareTo(a.confidenceScore)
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
