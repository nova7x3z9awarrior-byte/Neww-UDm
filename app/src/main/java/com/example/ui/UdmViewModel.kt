package com.example.ui

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.MutableContextWrapper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.UdmApplication
import com.example.browser.AdBlockEngine
import com.example.browser.AddressSuggestion
import com.example.browser.BlockVerdict
import com.example.browser.BrowserPageError
import com.example.browser.BrowserProtectionPolicy
import com.example.browser.DetectedMediaItem
import com.example.browser.EffectiveSiteProtection
import com.example.browser.FilterUpdateState
import com.example.browser.MediaCategory
import com.example.browser.MediaExtractorEngine
import com.example.browser.NavigationInitiation
import com.example.browser.ProtectionStatsSnapshot
import com.example.browser.ProtectionStatsTracker
import com.example.browser.RedirectCategory
import com.example.browser.RedirectProtectionEngine
import com.example.browser.ShieldBlockCategory
import com.example.browser.TempAllowGrant
import com.example.data.local.BookmarkEntity
import com.example.data.local.BookmarkFolderEntity
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.local.HistoryEntity
import com.example.data.local.SavedCredentialEntity
import com.example.data.preferences.CustomSearchEngine
import com.example.data.preferences.DEFAULT_FILTER_LISTS
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.SiteProtectionConfig
import com.example.data.preferences.UdmSettings
import com.example.download.BulkQueueState
import com.example.download.DownloadEngine
import com.example.download.DownloadHelpers
import com.example.download.DownloadLiveTelemetry
import com.example.download.DownloadMetadataProbe
import com.example.download.DownloadRequestOptions
import com.example.download.DuplicateAction
import com.example.download.DuplicateFileConflict
import com.example.download.FfmpegMediaEngine
import com.example.download.PostQueueEvent
import com.example.download.QueueMoveAction
import com.example.download.RefreshLinkResult
import com.example.security.VaultCrypto
import com.example.ui.browser.BrowserMediaHelpers
import com.example.ui.components.MainNavTab
import java.net.URI
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class UdmViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as UdmApplication
    private val downloadDao = app.database.downloadDao()
    private val browserDao = app.database.browserDao()
    val settingsRepo = app.settingsRepository
    val adBlockEngine: AdBlockEngine = app.adBlockEngine
    val redirectProtectionEngine: RedirectProtectionEngine = app.redirectProtectionEngine
    val mediaExtractor = app.mediaExtractorEngine
    val searchSuggestionService = app.searchSuggestionService
    val downloadEngine = app.downloadEngine

    val settings: StateFlow<UdmSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, UdmSettings())

    val filterUpdateState: StateFlow<FilterUpdateState> = adBlockEngine.filterUpdateState

    val transfers: StateFlow<List<DownloadEntity>> = downloadEngine.downloadsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val totalNetworkSpeedBps: StateFlow<Long> = downloadEngine.totalNetworkSpeedBps
    val downloadTelemetry: StateFlow<Map<String, DownloadLiveTelemetry>> = downloadEngine.telemetryById
    val bulkQueueState: StateFlow<BulkQueueState> = downloadEngine.bulkQueueState

    val postQueueEvents = downloadEngine.postQueueEvents

    val bookmarks: StateFlow<List<BookmarkEntity>> = browserDao.observeBookmarks()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val bookmarkFolders: StateFlow<List<BookmarkFolderEntity>> = browserDao.observeBookmarkFolders()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val history: StateFlow<List<HistoryEntity>> = browserDao.observeHistory()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val savedCredentials: StateFlow<List<SavedCredentialEntity>> = browserDao.observeCredentials()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val detectedMediaByTab: StateFlow<Map<String, List<DetectedMediaItem>>> = mediaExtractor.mediaByTab

    private val _activeMainTab = MutableStateFlow(MainNavTab.TRANSFERS)
    val activeMainTab: StateFlow<MainNavTab> = _activeMainTab.asStateFlow()

    private val _settingsPage = MutableStateFlow(SettingsPage.MAIN)
    val settingsPage: StateFlow<SettingsPage> = _settingsPage.asStateFlow()

    // Transfers UI state
    private val _transferFilter = MutableStateFlow(TransferFilter.ALL)
    val transferFilter: StateFlow<TransferFilter> = _transferFilter.asStateFlow()

    private val _transferSearchOpen = MutableStateFlow(false)
    val transferSearchOpen: StateFlow<Boolean> = _transferSearchOpen.asStateFlow()

    private val _transferSearchQuery = MutableStateFlow("")
    val transferSearchQuery: StateFlow<String> = _transferSearchQuery.asStateFlow()

    private val _transferSortNewest = MutableStateFlow(true)
    val transferSortNewest: StateFlow<Boolean> = _transferSortNewest.asStateFlow()

    // Browser UI state
    private val _browserTabs = MutableStateFlow(listOf(BrowserTab(id = "tab_initial")))
    val browserTabs: StateFlow<List<BrowserTab>> = _browserTabs.asStateFlow()

    private val _activeBrowserTabId = MutableStateFlow("tab_initial")
    val activeBrowserTabId: StateFlow<String> = _activeBrowserTabId.asStateFlow()

    private val _incognitoMode = MutableStateFlow(false)
    val incognitoMode: StateFlow<Boolean> = _incognitoMode.asStateFlow()

    val protectionStatsTracker = ProtectionStatsTracker()
    val protectionStats: StateFlow<ProtectionStatsSnapshot> = protectionStatsTracker.snapshot

    private val _shieldsStats = MutableStateFlow(ShieldsStats())
    val shieldsStats: StateFlow<ShieldsStats> = _shieldsStats.asStateFlow()

    private val _tempAllowGrants = MutableStateFlow<Map<String, TempAllowGrant>>(emptyMap())
    val tempAllowGrants: StateFlow<Map<String, TempAllowGrant>> = _tempAllowGrants.asStateFlow()

    private val _pendingRedirect = MutableStateFlow<PendingRedirectRequest?>(null)
    val pendingRedirect: StateFlow<PendingRedirectRequest?> = _pendingRedirect.asStateFlow()
    private val pendingRedirectQueue = ArrayDeque<PendingRedirectRequest>()

    // Write-through caches for Always-Allow & Always-Block pairs before DataStore emits
    private val sessionAllowedRedirects = ConcurrentHashMap<String, MutableSet<String>>()
    private val sessionBlockedRedirects = ConcurrentHashMap<String, MutableSet<String>>()

    // Link Refresh target download ID
    private val _refreshTargetDownloadId = MutableStateFlow<String?>(null)
    val refreshTargetDownloadId: StateFlow<String?> = _refreshTargetDownloadId.asStateFlow()

    private val _refreshTargetFileName = MutableStateFlow<String?>(null)
    val refreshTargetFileName: StateFlow<String?> = _refreshTargetFileName.asStateFlow()

    private val _refreshInProgress = MutableStateFlow(false)
    val refreshInProgress: StateFlow<Boolean> = _refreshInProgress.asStateFlow()

    private val _refreshMismatchPrompt = MutableStateFlow<RefreshMismatchPrompt?>(null)
    val refreshMismatchPrompt: StateFlow<RefreshMismatchPrompt?> = _refreshMismatchPrompt.asStateFlow()

    // Pre-download confirmation modal ("Download file!")
    private val _pendingDownloadPrompt = MutableStateFlow<PendingDownloadPrompt?>(null)
    val pendingDownloadPrompt: StateFlow<PendingDownloadPrompt?> = _pendingDownloadPrompt.asStateFlow()

    // Duplicate file conflict popup ("Keep Both / Rename / Overwrite")
    private val _duplicateFileConflict = MutableStateFlow<DuplicateFileConflict?>(null)
    val duplicateFileConflict: StateFlow<DuplicateFileConflict?> = _duplicateFileConflict.asStateFlow()

    // Hidden downloads vault state
    private val _showHiddenTransfers = MutableStateFlow(false)
    val showHiddenTransfers: StateFlow<Boolean> = _showHiddenTransfers.asStateFlow()

    private val _vaultFailedAttempts = MutableStateFlow(0)
    @Volatile
    private var vaultLockedUntilMs: Long = 0L

    private val _recentFolders = MutableStateFlow(
        listOf(
            "/storage/emulated/0/Download/UDM/Video",
            "/storage/emulated/0/Download/UDM/Music",
            "/storage/emulated/0/Download/UDM/Documents",
            "/storage/emulated/0/Download/UDM"
        )
    )
    val recentFolders: StateFlow<List<String>> = _recentFolders.asStateFlow()

    private val _transfersScrollTopTick = MutableStateFlow(0)
    val transfersScrollTopTick: StateFlow<Int> = _transfersScrollTopTick.asStateFlow()

    // Address bar autocomplete suggestions
    private val _addressSuggestions = MutableStateFlow<List<AddressSuggestion>>(emptyList())
    val addressSuggestions: StateFlow<List<AddressSuggestion>> = _addressSuggestions.asStateFlow()
    private var suggestionJob: Job? = null

    // WebView registry per tab (survives tab switches and main nav switches)
    private val webViews = ConcurrentHashMap<String, WebView>()
    private val webViewAccessOrder = LinkedHashMap<String, Long>(8, 0.75f, true)
    private val webViewLoadedInitialUrl = ConcurrentHashMap<String, Boolean>()
    private val restoredWebViewStates = ConcurrentHashMap<String, Bundle>()
    private val pendingScrollRestoreY = ConcurrentHashMap<String, Int>()
    private val _rendererGeneration = MutableStateFlow<Map<String, Int>>(emptyMap())
    val rendererGeneration: StateFlow<Map<String, Int>> = _rendererGeneration.asStateFlow()

    // Tracks tabs whose backward web history was exhausted during sequential Back navigation
    private val backExhaustedTabIds = mutableSetOf<String>()

    // Tracks search result click transition grace period per tab
    private val tabSearchGraceUntilMs = ConcurrentHashMap<String, Long>()
    private val tabUserHistoryNavUntilMs = ConcurrentHashMap<String, Long>()
    private val incognitoVisitedOrigins = Collections.synchronizedSet(hashSetOf<String>())
    private val antiAdblockDismissedUrls = ConcurrentHashMap<String, String>()

    // Auto-download deduplication within app session (bounded LRU)
    private val autoDownloadedUrls = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 500
    }

    // Toast
    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()
    private var toastJob: Job? = null
    @Volatile
    private var tabsRestored = false
    private var persistTabsJob: Job? = null

    init {
        viewModelScope.launch {
            restoreSavedBrowserTabs()
        }
        viewModelScope.launch {
            mediaExtractor.mediaByTab.collect { mediaMap ->
                val s = settings.value
                if (!s.autoDownloadEnabled || mediaMap.isEmpty()) return@collect
                if (s.autoDownloadWifiOnly && !isCurrentlyOnWifi()) return@collect
                mediaMap.values.forEach { items ->
                    items.forEach { item ->
                    if (item.category != MediaCategory.VIDEO && item.category != MediaCategory.AUDIO) return@forEach
                    if (item.sizeBytes > 0L && item.sizeBytes < s.minVideoFileSizeBytes) return@forEach
                    val key = "${item.pageUrl}|${item.url}"
                    val isNewAuto = synchronized(autoDownloadedUrls) {
                        if (autoDownloadedUrls.containsKey(key)) false else {
                            autoDownloadedUrls[key] = true
                            true
                        }
                    }
                    if (isNewAuto) {
                        val finalName = if (s.assistantEnabled) DownloadEngine.cleanSmartFileName(item.name) else item.name
                        downloadEngine.startNewDownload(
                            DownloadRequestOptions(
                                url = item.url,
                                fileName = finalName,
                                pageUrl = item.pageUrl,
                                headers = item.headers,
                                isHls = item.isHls,
                                wifiOnly = s.autoDownloadWifiOnly,
                                knownSizeBytes = item.sizeBytes
                            )
                        )
                        showToast("Auto-downloading $finalName")
                    }
                    }
                }
            }
        }
    }

    private fun isCurrentlyOnWifi(): Boolean {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun showToast(msg: String) {
        if (msg.isBlank()) return
        toastJob?.cancel()
        _toastMessage.value = msg
        toastJob = viewModelScope.launch {
            delay(2400L)
            _toastMessage.value = null
        }
    }

    fun selectMainTab(tab: MainNavTab) {
        if (tab == MainNavTab.SETTINGS && _activeMainTab.value == MainNavTab.SETTINGS) {
            _settingsPage.value = SettingsPage.MAIN
        }
        val previous = _activeMainTab.value
        _activeMainTab.value = tab
        if (previous == MainNavTab.BROWSER && tab != MainNavTab.BROWSER) {
            pauseAllWebViewsExcept(null)
        } else if (tab == MainNavTab.BROWSER && previous != MainNavTab.BROWSER) {
            val activeId = _activeBrowserTabId.value
            pauseAllWebViewsExcept(activeId)
            webViews[activeId]?.let { wv ->
                runCatching {
                    wv.onResume()
                    wv.resumeTimers()
                }
            }
        }
    }

    fun setSettingsPage(page: SettingsPage) {
        _settingsPage.value = page
    }

    fun navigateSettingsBack(): Boolean {
        return when (_settingsPage.value) {
            SettingsPage.MAIN -> false
            SettingsPage.APPEARANCE, SettingsPage.BROWSER -> {
                _settingsPage.value = SettingsPage.MAIN
                true
            }
            SettingsPage.BROWSER_GENERAL, SettingsPage.BROWSER_POPUPS, SettingsPage.BROWSER_MORE -> {
                _settingsPage.value = SettingsPage.BROWSER
                true
            }
            SettingsPage.BROWSER_FILTER_LISTS, SettingsPage.BROWSER_REDIRECT_RULES -> {
                _settingsPage.value = SettingsPage.BROWSER_POPUPS
                true
            }
        }
    }

    // Transfers Actions
    fun setTransferFilter(filter: TransferFilter) { _transferFilter.value = filter }
    fun toggleTransferSearch() {
        val next = !_transferSearchOpen.value
        _transferSearchOpen.value = next
        if (!next) _transferSearchQuery.value = ""
    }
    fun setTransferSearchQuery(q: String) { _transferSearchQuery.value = q }
    fun toggleTransferSort() {
        _transferSortNewest.value = !_transferSortNewest.value
        showToast(if (_transferSortNewest.value) "Sorted: Newest first" else "Sorted: Oldest first")
    }

    fun startNewDownload(
        url: String,
        fileName: String? = null,
        pageUrl: String = "",
        headers: Map<String, String> = emptyMap(),
        isHls: Boolean = false,
        customParts: Int? = null,
        customFolder: String? = null
    ) {
        downloadEngine.startNewDownload(url, fileName, pageUrl, headers, isHls, customParts, customFolder)
        _transfersScrollTopTick.value += 1
        showToast("Download started")
    }

    fun openDownloadPrompt(
        url: String,
        fileName: String? = null,
        pageUrl: String = "",
        headers: Map<String, String> = emptyMap(),
        isHls: Boolean = false,
        knownSizeBytes: Long = -1L
    ) {
        val hlsFlag = isHls || DownloadHelpers.isHlsOrDashUrl(url) || FfmpegMediaEngine.isFfmpegProtocolUrl(url)
        val effectivePageUrl = pageUrl.ifBlank {
            _browserTabs.value.firstOrNull { it.id == _activeBrowserTabId.value }?.url.orEmpty()
        }
        val activePageTitle = _browserTabs.value
            .firstOrNull { it.id == _activeBrowserTabId.value || (effectivePageUrl.isNotBlank() && it.url == effectivePageUrl) }
            ?.title.orEmpty()
        val providedName = fileName?.takeIf { it.isNotBlank() }
        val rawName = if (providedName != null && !MediaExtractorEngine.isGenericOrRandomFileName(providedName)) {
            providedName
        } else {
            DownloadEngine.inferFileName(url, hlsFlag, effectivePageUrl, activePageTitle)
        }
        val initialName = if (settings.value.assistantEnabled) {
            DownloadEngine.cleanSmartFileName(rawName)
        } else {
            DownloadEngine.sanitizeFileName(rawName)
        }
        val isHttpProbeable = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
        _pendingDownloadPrompt.value = PendingDownloadPrompt(
            url = url.trim(),
            fileName = initialName,
            pageUrl = effectivePageUrl,
            headers = headers,
            isHls = hlsFlag,
            knownSizeBytes = knownSizeBytes,
            resumeSupported = if (hlsFlag) !FfmpegMediaEngine.isFfmpegProtocolUrl(url) else null,
            isProbing = isHttpProbeable
        )
        if (isHttpProbeable) {
            probePromptUrl(url.trim(), headers)
        }
    }

    fun openEmptyDownloadPrompt() {
        _pendingDownloadPrompt.value = PendingDownloadPrompt(
            url = "",
            fileName = "",
            isProbing = false
        )
    }

    fun probePromptUrl(url: String, headers: Map<String, String> = emptyMap(), proxyHost: String = "", proxyPort: Int = 0) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http", ignoreCase = true)) return
        _pendingDownloadPrompt.update { cur -> cur?.copy(isProbing = true) }
        viewModelScope.launch {
            val probe: DownloadMetadataProbe = downloadEngine.probeDownloadMetadata(cleanUrl, headers, proxyHost, proxyPort)
            val activeTabTitle = _browserTabs.value
                .firstOrNull { it.id == _activeBrowserTabId.value }
                ?.title.orEmpty()
            _pendingDownloadPrompt.update { cur ->
                if (cur == null) null
                else {
                    val shouldReplaceName = cur.fileName.isBlank() ||
                        cur.fileName.startsWith("download_") ||
                        MediaExtractorEngine.isGenericOrRandomFileName(cur.fileName)
                    val resolvedName = if (shouldReplaceName) {
                        val candidate = probe.suggestedName
                            ?.takeIf { it.isNotBlank() && !MediaExtractorEngine.isGenericOrRandomFileName(it) }
                            ?: DownloadEngine.inferFileName(cleanUrl, probe.isHls, cur.pageUrl, activeTabTitle)
                        if (settings.value.assistantEnabled) DownloadEngine.cleanSmartFileName(candidate)
                        else DownloadEngine.sanitizeFileName(candidate)
                    } else cur.fileName
                    cur.copy(
                        fileName = resolvedName,
                        knownSizeBytes = if (probe.contentLength > 0L) probe.contentLength else cur.knownSizeBytes,
                        resumeSupported = if (probe.isHls) true else probe.acceptRanges,
                        isHls = probe.isHls || cur.isHls,
                        responseHeaders = probe.responseHeaders,
                        isProbing = false
                    )
                }
            }
        }
    }

    fun dismissDownloadPrompt() {
        _pendingDownloadPrompt.value = null
    }

    fun confirmDownloadPrompt(options: DownloadRequestOptions) {
        _pendingDownloadPrompt.value = null
        val activeRefreshId = _refreshTargetDownloadId.value
        if (activeRefreshId != null) {
            _duplicateFileConflict.value = null
            applyRefreshedLink(
                targetId = activeRefreshId,
                rawUrl = options.url,
                rawHeaders = options.headers,
                pageUrlHint = options.pageUrl,
                isHlsHint = options.isHls,
                isDashHint = DownloadHelpers.isDashUrl(options.url),
                suggestedFileName = options.fileName,
                allowRestartOnMismatch = false
            )
            return
        }
        val folder = options.customFolder?.trim()
        if (!folder.isNullOrBlank()) {
            _recentFolders.update { list -> (listOf(folder) + list).distinct().take(6) }
        }
        viewModelScope.launch {
            val conflict = downloadEngine.findDuplicateConflict(options)
            if (conflict != null) {
                if (_refreshTargetDownloadId.value != null) {
                    _duplicateFileConflict.value = null
                    return@launch
                }
                _duplicateFileConflict.value = conflict
                return@launch
            }
            launchDownloadWithToast(options)
        }
    }

    fun dismissDuplicateConflict() {
        _duplicateFileConflict.value = null
        showToast("Download skipped (existing file kept)")
    }

    fun resolveDuplicateKeepBoth() {
        val conflict = _duplicateFileConflict.value ?: return
        _duplicateFileConflict.value = null
        launchDownloadWithToast(
            conflict.options.copy(
                fileName = conflict.suggestedRename,
                duplicateAction = DuplicateAction.KEEP_BOTH
            )
        )
    }

    fun resolveDuplicateRename(newFileName: String) {
        val conflict = _duplicateFileConflict.value ?: return
        val cleanName = DownloadHelpers.sanitizeFileName(newFileName)
        if (cleanName.isBlank()) {
            showToast("Please enter a valid filename")
            return
        }
        viewModelScope.launch {
            val renamedOpts = conflict.options.copy(
                fileName = cleanName,
                duplicateAction = DuplicateAction.ASK
            )
            val secondConflict = downloadEngine.findDuplicateConflict(renamedOpts)
            if (secondConflict != null) {
                _duplicateFileConflict.value = secondConflict
                showToast("\"$cleanName\" also already exists")
                return@launch
            }
            _duplicateFileConflict.value = null
            launchDownloadWithToast(renamedOpts.copy(duplicateAction = DuplicateAction.RENAME))
        }
    }

    fun resolveDuplicateOverwrite() {
        val conflict = _duplicateFileConflict.value ?: return
        _duplicateFileConflict.value = null
        launchDownloadWithToast(
            conflict.options.copy(
                fileName = conflict.resolvedFileName,
                duplicateAction = DuplicateAction.OVERWRITE,
                overwriteExistingId = conflict.existingDownloadId
            )
        )
    }

    private fun launchDownloadWithToast(options: DownloadRequestOptions) {
        downloadEngine.startNewDownload(options)
        _transfersScrollTopTick.value += 1
        val msg = when {
            options.useSystemDownloadManager -> "Handed off to System Download Manager"
            options.addToQueueOnly -> "Added to download queue"
            !options.startImmediately -> "Saved to Transfers (paused)"
            options.duplicateAction == DuplicateAction.OVERWRITE -> "Overwriting existing file"
            options.duplicateAction == DuplicateAction.KEEP_BOTH -> "Saving copy as ${options.fileName}"
            else -> "Download started"
        }
        showToast(msg)
    }

    fun togglePauseResume(item: DownloadEntity) {
        when (item.status) {
            DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.MUXING -> downloadEngine.pauseDownload(item.id)
            DownloadStatus.PAUSED, DownloadStatus.ERROR -> downloadEngine.resumeDownload(item.id)
            DownloadStatus.FINISHED -> Unit
        }
    }

    fun resumeAllPausedDownloads() {
        downloadEngine.resumeAllPaused()
        showToast("Resuming eligible downloads...")
    }

    fun startQueuedDownloads() {
        downloadEngine.startQueue()
        showToast("Starting download queue")
    }

    fun clearFinishedDownloads() {
        downloadEngine.clearFinishedDownloads(deleteFiles = false)
        showToast("Cleared finished downloads")
    }

    fun moveDownloadPriority(id: String, action: QueueMoveAction) {
        downloadEngine.moveQueuePriority(id, action)
        val label = when (action) {
            QueueMoveAction.TOP -> "Moved to top of queue"
            QueueMoveAction.UP -> "Priority increased"
            QueueMoveAction.DOWN -> "Priority lowered"
        }
        showToast(label)
    }

    fun setDownloadSpeedLimit(id: String, bytesPerSec: Long) {
        downloadEngine.setPerItemSpeedLimit(id, bytesPerSec)
        val label = if (bytesPerSec <= 0L) "Using global speed limit" else "Speed cap: ${DownloadHelpers.formatSpeedCapLabel(bytesPerSec)}"
        showToast(label)
    }

    fun setDownloadOutputContainer(id: String, container: String) {
        val norm = FfmpegMediaEngine.normalizeOutputContainer(container)
        downloadEngine.setOutputContainer(id, norm)
        val label = if (norm.isBlank()) "Output format: Auto" else "Output format: ${norm.uppercase()}"
        showToast(label)
    }

    fun pauseAllDownloads() {
        downloadEngine.pauseAll()
        showToast("Pausing all downloads...")
    }

    fun beginRefreshLinkFlow(item: DownloadEntity) {
        if (item.status == DownloadStatus.FINISHED) {
            showToast("Download is already finished")
            return
        }
        if (item.pageUrl.isBlank()) {
            showToast("No source page saved for this link")
            return
        }
        _duplicateFileConflict.value = null
        _pendingDownloadPrompt.value = null
        _refreshMismatchPrompt.value = null
        _refreshInProgress.value = false
        _refreshTargetDownloadId.value = item.id
        _refreshTargetFileName.value = item.fileName
        openUrlInActiveOrNewTab(item.pageUrl, newTab = true)
        _activeMainTab.value = MainNavTab.BROWSER
        showToast("Play/load media on page, then tap Files icon")
    }

    fun cancelRefreshLinkFlow() {
        _refreshTargetDownloadId.value = null
        _refreshTargetFileName.value = null
        _refreshMismatchPrompt.value = null
        _refreshInProgress.value = false
        _duplicateFileConflict.value = null
    }

    fun dismissRefreshMismatchPrompt() {
        _refreshMismatchPrompt.value = null
        showToast("Existing progress preserved")
    }

    fun confirmRefreshMismatchRestart() {
        val prompt = _refreshMismatchPrompt.value ?: return
        _refreshMismatchPrompt.value = null
        applyRefreshedLink(
            targetId = prompt.downloadId,
            rawUrl = prompt.mediaUrl,
            rawHeaders = prompt.headers,
            pageUrlHint = prompt.pageUrl,
            isHlsHint = prompt.isHls,
            isDashHint = prompt.isDash,
            suggestedFileName = prompt.suggestedFileName,
            allowRestartOnMismatch = true
        )
    }

    fun applyRefreshedMedia(media: DetectedMediaItem) {
        val targetId = _refreshTargetDownloadId.value ?: return
        applyRefreshedLink(
            targetId = targetId,
            rawUrl = media.url,
            rawHeaders = media.headers,
            pageUrlHint = media.pageUrl,
            isHlsHint = media.isHls,
            isDashHint = media.isDash,
            suggestedFileName = media.name,
            allowRestartOnMismatch = false
        )
    }

    private fun applyRefreshedLink(
        targetId: String,
        rawUrl: String,
        rawHeaders: Map<String, String>,
        pageUrlHint: String,
        isHlsHint: Boolean?,
        isDashHint: Boolean?,
        suggestedFileName: String?,
        allowRestartOnMismatch: Boolean
    ) {
        if (_refreshInProgress.value) {
            showToast("Refresh already in progress")
            return
        }
        val cleanUrl = rawUrl.trim()
        if (cleanUrl.isBlank() || !DownloadHelpers.isSupportedDownloadUrl(cleanUrl)) {
            showToast("Invalid refreshed link")
            return
        }
        val activePageUrl = pageUrlHint.ifBlank { getActiveTab().url }
        val freshCookie = runCatching { android.webkit.CookieManager.getInstance().getCookie(cleanUrl) }.getOrNull().orEmpty()
        val enrichedHeaders = LinkedHashMap<String, String>(rawHeaders)
        if (freshCookie.isNotBlank() && enrichedHeaders.keys.none { it.equals("Cookie", ignoreCase = true) }) {
            enrichedHeaders["Cookie"] = freshCookie
        }
        if (activePageUrl.isNotBlank() && enrichedHeaders.keys.none { it.equals("Referer", ignoreCase = true) }) {
            enrichedHeaders["Referer"] = activePageUrl
        }
        _duplicateFileConflict.value = null
        _refreshInProgress.value = true
        viewModelScope.launch {
            try {
                when (
                    val result = downloadEngine.refreshUrlAndResumeResult(
                        id = targetId,
                        newUrl = cleanUrl,
                        newHeaders = enrichedHeaders,
                        isHlsHint = isHlsHint,
                        isDashHint = isDashHint,
                        newPageUrl = activePageUrl,
                        allowRestartOnMismatch = allowRestartOnMismatch,
                        suggestedFileName = suggestedFileName
                    )
                ) {
                    is RefreshLinkResult.Accepted -> {
                        if (_refreshTargetDownloadId.value == targetId) {
                            _refreshTargetDownloadId.value = null
                            _refreshTargetFileName.value = null
                        }
                        _refreshMismatchPrompt.value = null
                        _duplicateFileConflict.value = null
                        _activeMainTab.value = MainNavTab.TRANSFERS
                        showToast(
                            if (result.restartedFromScratch) {
                                "Link refreshed — restarting download"
                            } else {
                                "Link refreshed — resuming download"
                            }
                        )
                    }
                    is RefreshLinkResult.ResourceMismatch -> {
                        val targetName = _refreshTargetFileName.value.orEmpty()
                        _refreshMismatchPrompt.value = RefreshMismatchPrompt(
                            downloadId = result.downloadId,
                            targetFileName = targetName,
                            reason = result.reason,
                            existingBytes = result.existingBytes,
                            newTotalBytes = result.newTotalBytes,
                            mediaUrl = cleanUrl,
                            headers = enrichedHeaders,
                            pageUrl = activePageUrl,
                            isHls = isHlsHint,
                            isDash = isDashHint,
                            suggestedFileName = result.suggestedFileName ?: suggestedFileName
                        )
                    }
                    is RefreshLinkResult.MissingOrFinished -> {
                        if (_refreshTargetDownloadId.value == targetId) {
                            _refreshTargetDownloadId.value = null
                            _refreshTargetFileName.value = null
                        }
                        _refreshMismatchPrompt.value = null
                        showToast(result.reason)
                    }
                    is RefreshLinkResult.InvalidUrl -> {
                        showToast(result.reason)
                    }
                    is RefreshLinkResult.AlreadyRefreshing -> {
                        showToast("Refresh already in progress for this download")
                    }
                    is RefreshLinkResult.Failed -> {
                        showToast(result.reason)
                    }
                }
            } finally {
                _refreshInProgress.value = false
            }
        }
    }

    // WebView registry & Tab management
    fun getOrCreateWebView(
        tab: BrowserTab,
        activityContext: Context,
        factory: (Context) -> WebView
    ): WebView {
        val existing = webViews[tab.id]
        if (existing != null) {
            synchronized(webViewAccessOrder) { webViewAccessOrder[tab.id] = System.currentTimeMillis() }
            (existing.context as? MutableContextWrapper)?.baseContext = activityContext
            (existing.parent as? ViewGroup)?.removeView(existing)
            return existing
        }
        evictOverflowWebViews(keepTabId = tab.id)
        val wrapped = MutableContextWrapper(activityContext)
        val created = factory(wrapped)
        webViews[tab.id] = created
        synchronized(webViewAccessOrder) { webViewAccessOrder[tab.id] = System.currentTimeMillis() }
        return created
    }

    private fun computeMaxLiveWebViews(): Int {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return if (am != null && (am.isLowRamDevice || am.memoryClass <= 128)) 2 else 3
    }

    private fun evictOverflowWebViews(keepTabId: String, maxLive: Int = computeMaxLiveWebViews()) {
        val activeId = _activeBrowserTabId.value
        val activeTabsById = _browserTabs.value.associateBy { it.id }
        val toEvict = synchronized(webViewAccessOrder) {
            if (webViews.size < maxLive) return
            val candidates = webViewAccessOrder.keys.filter { id ->
                id != keepTabId &&
                    id != activeId &&
                    webViews.containsKey(id) &&
                    activeTabsById[id]?.isLoading != true &&
                    mediaExtractor.mediaByTab.value[id].isNullOrEmpty()
            }.ifEmpty {
                webViewAccessOrder.keys.filter { it != keepTabId && it != activeId && webViews.containsKey(it) }
            }
            val excess = (webViews.size + 1) - maxLive
            if (excess <= 0) return
            candidates.take(excess).also { evicted ->
                evicted.forEach { webViewAccessOrder.remove(it) }
            }
        }
        toEvict.forEach { evictedId ->
            webViewLoadedInitialUrl.remove(evictedId)
            webViews.remove(evictedId)?.let { old ->
                val tab = activeTabsById[evictedId]
                if (tab != null && !tab.incognito) {
                    val scrollPos = runCatching { old.scrollY.coerceAtLeast(0) }.getOrDefault(0)
                    updateTab(evictedId) { it.copy(scrollY = scrollPos) }
                    if (scrollPos > 0) pendingScrollRestoreY[evictedId] = scrollPos
                    snapshotAndPersistWebViewBundle(evictedId, old)
                }
                destroyWebViewSafely(old, clearData = tab?.incognito == true)
            }
        }
    }

    private fun pauseInactiveWebViewMedia(wv: WebView) {
        runCatching {
            wv.visibility = View.GONE
            wv.evaluateJavascript(PAUSE_INACTIVE_WEBVIEW_MEDIA_JS, null)
            wv.onPause()
        }
    }

    private fun pauseAllWebViewsExcept(activeTabId: String?) {
        webViews.forEach { (id, wv) ->
            if (id != activeTabId) {
                pauseInactiveWebViewMedia(wv)
            } else {
                runCatching {
                    wv.visibility = View.VISIBLE
                    wv.evaluateJavascript("window.__udmSetTabActive && window.__udmSetTabActive(true);", null)
                }
            }
        }
    }

    private fun snapshotAndPersistWebViewBundle(tabId: String, wv: WebView) {
        val bundle = Bundle()
        val saved = runCatching { wv.saveState(bundle) != null && !bundle.isEmpty }.getOrDefault(false)
        if (!saved) return
        restoredWebViewStates[tabId] = bundle
        viewModelScope.launch(Dispatchers.IO) {
            BrowserTabSerializer.saveWebViewStateToFile(app.filesDir, tabId, bundle)
        }
    }

    fun consumeRestoredWebViewState(tabId: String): Bundle? = restoredWebViewStates.remove(tabId)

    fun consumePendingScrollRestore(tabId: String): Int? = pendingScrollRestoreY.remove(tabId)

    fun clearPendingScrollRestore(tabId: String) {
        pendingScrollRestoreY.remove(tabId)
    }

    fun getPendingScrollRestore(tabId: String): Int? = pendingScrollRestoreY[tabId]

    private fun destroyWebViewSafely(wv: WebView, clearData: Boolean = false) {
        runCatching {
            wv.evaluateJavascript("window.__udmCleanupObservers && window.__udmCleanupObservers();", null)
            wv.visibility = View.GONE
            wv.onPause()
        }
        runCatching { wv.stopLoading() }
        runCatching { wv.loadUrl("about:blank") }
        if (clearData) {
            runCatching {
                wv.clearCache(true)
                wv.clearHistory()
                wv.clearFormData()
            }
        }
        runCatching { wv.removeJavascriptInterface("UDMBridge") }
        runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
        runCatching { wv.destroy() }
    }

    fun onHostPaused() {
        val tabsById = _browserTabs.value.associateBy { it.id }
        val toSave = mutableListOf<Pair<String, Bundle>>()
        webViews.forEach { (id, wv) ->
            val tab = tabsById[id]
            if (tab != null && !tab.incognito && tab.url.isNotBlank()) {
                val scrollPos = runCatching { wv.scrollY.coerceAtLeast(0) }.getOrDefault(tab.scrollY)
                if (scrollPos != tab.scrollY) {
                    updateTab(id) { it.copy(scrollY = scrollPos) }
                }
                val b = Bundle()
                if (runCatching { wv.saveState(b) != null && !b.isEmpty }.getOrDefault(false)) {
                    restoredWebViewStates[id] = b
                    toSave.add(id to b)
                }
            }
            pauseInactiveWebViewMedia(wv)
        }
        persistBrowserTabs(immediate = true)
        if (toSave.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                toSave.forEach { (id, b) ->
                    BrowserTabSerializer.saveWebViewStateToFile(app.filesDir, id, b)
                }
            }
        }
        webViews.values.firstOrNull()?.let { wv ->
            runCatching { wv.pauseTimers() }
        }
    }

    private suspend fun restoreSavedBrowserTabs() {
        val raw = settingsRepo.loadBrowserTabsJson()
        val decoded = withContext(Dispatchers.Default) {
            BrowserTabSerializer.decodeTabsJson(raw)
        }
        if (decoded != null) {
            val activeIds = decoded.tabs.mapTo(hashSetOf()) { it.id }
            withContext(Dispatchers.IO) {
                BrowserTabSerializer.pruneOrphanTabStateFiles(app.filesDir, activeIds)
                decoded.tabs.forEach { tab ->
                    if (tab.url.isNotBlank()) {
                        if (tab.scrollY > 0) {
                            pendingScrollRestoreY[tab.id] = tab.scrollY
                        }
                        BrowserTabSerializer.loadWebViewStateFromFile(app.filesDir, tab.id)?.let { bundle ->
                            restoredWebViewStates[tab.id] = bundle
                        }
                    }
                }
            }
            val current = _browserTabs.value
            val stillDefault = current.size == 1 && current.first().id == "tab_initial" && current.first().url.isBlank()
            if (stillDefault) {
                _browserTabs.value = decoded.tabs
                val targetActive = decoded.tabs.firstOrNull { it.id == decoded.activeTabId }?.id ?: decoded.tabs.first().id
                _activeBrowserTabId.value = targetActive
            }
        }
        tabsRestored = true
    }

    private fun persistBrowserTabs(immediate: Boolean = false) {
        if (!tabsRestored) return
        val snapshotTabs = _browserTabs.value.filter { !it.incognito }
        val snapshotActiveId = _activeBrowserTabId.value

        persistTabsJob?.cancel()
        persistTabsJob = viewModelScope.launch {
            if (!immediate) delay(250L)
            val json = withContext(Dispatchers.Default) {
                BrowserTabSerializer.encodeTabsJson(snapshotTabs, snapshotActiveId)
            } ?: return@launch
            settingsRepo.saveBrowserTabsJson(json)
        }
    }

    fun onHostResumed() {
        webViews.values.firstOrNull()?.let { wv ->
            runCatching { wv.resumeTimers() }
        }
        if (_activeMainTab.value == MainNavTab.BROWSER) {
            val activeId = _activeBrowserTabId.value
            pauseAllWebViewsExcept(activeId)
            webViews[activeId]?.let { wv ->
                runCatching { wv.onResume() }
            }
        } else {
            pauseAllWebViewsExcept(null)
        }
    }

    fun releaseWebViewContext(tabId: String) {
        webViews[tabId]?.let { wv ->
            runCatching {
                wv.visibility = View.GONE
                wv.evaluateJavascript(PAUSE_INACTIVE_WEBVIEW_MEDIA_JS, null)
                wv.onPause()
            }
            (wv.context as? MutableContextWrapper)?.baseContext = app.applicationContext
        }
    }

    fun onWebViewRendererCrashed(tabId: String, didCrash: Boolean = true) {
        webViewLoadedInitialUrl.remove(tabId)
        synchronized(webViewAccessOrder) { webViewAccessOrder.remove(tabId) }
        redirectProtectionEngine.clearTabState(tabId)
        webViews.remove(tabId)?.let { dead ->
            destroyWebViewSafely(dead)
        }
        val tab = _browserTabs.value.firstOrNull { it.id == tabId }
        updateTab(tabId) {
            it.copy(
                isLoading = false,
                loadProgress = 0,
                slowLoading = false,
                pageError = BrowserPageError.RendererCrash(url = tab?.url.orEmpty(), didCrash = didCrash)
            )
        }
        showToast("Tab process stopped — tap Reload to recover")
    }

    fun retryCrashedTab(tabId: String) {
        updateTab(tabId) {
            it.copy(
                pageError = null,
                slowLoading = false,
                isLoading = it.url.isNotBlank(),
                loadProgress = if (it.url.isNotBlank()) 10 else 0
            )
        }
        webViewLoadedInitialUrl.remove(tabId)
        _rendererGeneration.update { map ->
            map + (tabId to ((map[tabId] ?: 0) + 1))
        }
    }

    fun markInitialUrlLoaded(tabId: String) {
        webViewLoadedInitialUrl[tabId] = true
    }

    fun hasLoadedInitialUrl(tabId: String): Boolean = webViewLoadedInitialUrl[tabId] == true

    fun getWebView(tabId: String): WebView? = webViews[tabId]

    fun getActiveTab(): BrowserTab =
        _browserTabs.value.firstOrNull { it.id == _activeBrowserTabId.value } ?: _browserTabs.value.first()

    fun resolvedDesktopModeForUrl(url: String, s: UdmSettings = settings.value): Boolean =
        BrowserProtectionPolicy.resolveDesktopMode(url, s)

    fun addBrowserTab(
        url: String = "",
        incognito: Boolean = _incognitoMode.value,
        switchToTab: Boolean = true
    ) {
        val s = settings.value
        val effectiveIncognito = incognito || s.privateBrowsingDefault
        val id = "tab_${UUID.randomUUID().toString().take(6)}"
        val resolved = if (url.isNotBlank()) buildAddressOrSearchUrl(url, s) else ""
        if (resolved.isNotBlank()) {
            redirectProtectionEngine.issueOneTimeApproval(id, resolved)
            markUserInitiatedHistoryNav(id)
            if (effectiveIncognito) recordIncognitoOrigin(resolved)
        }
        val tab = BrowserTab(
            id = id,
            title = if (resolved.isBlank()) (if (effectiveIncognito) "Incognito Tab" else "New Tab") else url,
            subtitle = if (resolved.isBlank()) (if (effectiveIncognito) "Private Browsing" else "Start Page") else resolved,
            url = resolved,
            incognito = effectiveIncognito,
            desktopSite = resolvedDesktopModeForUrl(resolved, s)
        )
        backExhaustedTabIds.clear()
        _browserTabs.update { it + tab }
        if (switchToTab) {
            pauseAllWebViewsExcept(id)
            _activeBrowserTabId.value = id
        } else {
            showToast("Opened in background tab")
        }
        persistBrowserTabs()
    }

    fun switchBrowserTab(tabId: String) {
        if (_browserTabs.value.any { it.id == tabId }) {
            backExhaustedTabIds.clear()
            pauseAllWebViewsExcept(tabId)
            _activeBrowserTabId.value = tabId
            persistBrowserTabs()
        }
    }

    fun closeBrowserTab(tabId: String) {
        val closingTab = _browserTabs.value.firstOrNull { it.id == tabId }
        synchronized(webViewAccessOrder) { webViewAccessOrder.remove(tabId) }
        webViews.remove(tabId)?.let { wv ->
            destroyWebViewSafely(wv, clearData = closingTab?.incognito == true)
        }
        cleanupClosedTabResources(tabId)

        val currentTabs = _browserTabs.value
        val (remainingIds, nextActiveId) = TabNavigationLogic.resolveTabAfterClose(
            tabIds = currentTabs.map { it.id },
            activeTabId = _activeBrowserTabId.value,
            closingTabId = tabId
        )
        if (remainingIds.isEmpty() || nextActiveId == null) {
            val effectiveIncognito = _incognitoMode.value || settings.value.privateBrowsingDefault
            val fresh = BrowserTab(
                id = "tab_${UUID.randomUUID().toString().take(6)}",
                title = if (effectiveIncognito) "Incognito Tab" else "New Tab",
                subtitle = if (effectiveIncognito) "Private Browsing" else "Start Page",
                incognito = effectiveIncognito,
                desktopSite = settings.value.desktopSiteByDefault
            )
            _browserTabs.value = listOf(fresh)
            _activeBrowserTabId.value = fresh.id
        } else {
            val byId = currentTabs.associateBy { it.id }
            _browserTabs.value = remainingIds.mapNotNull { byId[it] }
            pauseAllWebViewsExcept(nextActiveId)
            _activeBrowserTabId.value = nextActiveId
        }
        if (closingTab?.incognito == true && _browserTabs.value.none { it.incognito }) {
            clearIncognitoSessionStorage(hasRegularLoadedTabs = _browserTabs.value.any { !it.incognito && it.url.isNotBlank() })
        }
        persistBrowserTabs()
    }

    private fun cleanupClosedTabResources(tabId: String) {
        webViewLoadedInitialUrl.remove(tabId)
        restoredWebViewStates.remove(tabId)
        pendingScrollRestoreY.remove(tabId)
        backExhaustedTabIds.remove(tabId)
        tabSearchGraceUntilMs.remove(tabId)
        tabUserHistoryNavUntilMs.remove(tabId)
        antiAdblockDismissedUrls.remove(tabId)
        _tempAllowGrants.update { it - tabId }
        protectionStatsTracker.clearTab(tabId)
        mediaExtractor.clearForTab(tabId)
        redirectProtectionEngine.clearTabState(tabId)
        clearPendingRedirectsForTab(tabId)
        viewModelScope.launch(Dispatchers.IO) {
            BrowserTabSerializer.deleteWebViewStateFile(app.filesDir, tabId)
        }
    }

    fun recordIncognitoOrigin(url: String) {
        if (url.isBlank()) return
        runCatching {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase() ?: return
            val host = uri.host?.lowercase() ?: return
            if (scheme == "http" || scheme == "https") {
                val portPart = if (uri.port > 0) ":${uri.port}" else ""
                incognitoVisitedOrigins.add("$scheme://$host$portPart")
            }
        }
    }

    private fun clearIncognitoSessionStorage(hasRegularLoadedTabs: Boolean) {
        runCatching {
            CookieManager.getInstance().removeSessionCookies(null)
            CookieManager.getInstance().flush()
            if (!hasRegularLoadedTabs) {
                WebStorage.getInstance().deleteAllData()
                incognitoVisitedOrigins.clear()
            } else {
                val originsSnapshot = synchronized(incognitoVisitedOrigins) {
                    incognitoVisitedOrigins.toList().also { incognitoVisitedOrigins.clear() }
                }
                val ws = WebStorage.getInstance()
                originsSnapshot.forEach { origin ->
                    runCatching { ws.deleteOrigin(origin) }
                }
            }
        }
    }

    /**
     * OneDM sequential Back navigation:
     * 1. Go back in active tab's WebView history until its first webpage.
     * 2. Switch to next tab in sequence (index + 1) if not exhausted.
     * 3. Otherwise switch to previous available tab (index - 1) if not exhausted.
     * 4. When all tabs in the sequence have been exhausted, return false so Android exits cleanly.
     */
    fun handleBrowserBack(): Boolean {
        val activeTab = getActiveTab()
        val wv = webViews[activeTab.id]
        if (wv != null && wv.canGoBack()) {
            markUserInitiatedHistoryNav(activeTab.id)
            updateTab(activeTab.id) { it.copy(pageError = null) }
            wv.goBack()
            return true
        }

        val tabs = _browserTabs.value
        if (tabs.size <= 1) {
            if (activeTab.url.isNotBlank() || activeTab.pageError != null) {
                returnTabToStartPage(activeTab.id)
                return true
            }
            return false
        }

        backExhaustedTabIds.add(activeTab.id)
        val tabIds = tabs.map { it.id }
        val nextId = TabNavigationLogic.resolveNextTabOnBack(
            tabIds = tabIds,
            activeTabId = activeTab.id,
            exhaustedTabIds = backExhaustedTabIds
        )
        if (nextId != null) {
            pauseAllWebViewsExcept(nextId)
            _activeBrowserTabId.value = nextId
            return true
        }
        backExhaustedTabIds.clear()
        return false
    }

    fun closeOtherTabs() {
        val current = getActiveTab()
        val hadIncognitoClosed = _browserTabs.value.any { it.id != current.id && it.incognito }
        _browserTabs.value.filter { it.id != current.id }.forEach { t ->
            webViews.remove(t.id)?.let { wv ->
                destroyWebViewSafely(wv, clearData = t.incognito)
            }
            cleanupClosedTabResources(t.id)
        }
        if (hadIncognitoClosed && !current.incognito) {
            clearIncognitoSessionStorage(hasRegularLoadedTabs = current.url.isNotBlank())
        }
        backExhaustedTabIds.clear()
        _browserTabs.value = listOf(current)
        persistBrowserTabs()
    }

    fun closeAllTabs() {
        val hadIncognito = _browserTabs.value.any { it.incognito }
        _browserTabs.value.forEach { t ->
            webViews.remove(t.id)?.let { wv ->
                destroyWebViewSafely(wv, clearData = t.incognito)
            }
            cleanupClosedTabResources(t.id)
        }
        if (hadIncognito) {
            clearIncognitoSessionStorage(hasRegularLoadedTabs = false)
        }
        backExhaustedTabIds.clear()
        val s = settings.value
        val freshIncognito = _incognitoMode.value || s.privateBrowsingDefault
        val fresh = BrowserTab(
            id = "tab_${UUID.randomUUID().toString().take(6)}",
            title = if (freshIncognito) "Incognito Tab" else "New Tab",
            subtitle = if (freshIncognito) "Private Browsing" else "Start Page",
            incognito = freshIncognito,
            desktopSite = s.desktopSiteByDefault
        )
        _browserTabs.value = listOf(fresh)
        _activeBrowserTabId.value = fresh.id
        persistBrowserTabs(immediate = true)
    }

    fun toggleIncognitoMode() {
        val next = !_incognitoMode.value
        _incognitoMode.value = next
        if (!next && _browserTabs.value.none { it.incognito }) {
            clearIncognitoSessionStorage(hasRegularLoadedTabs = _browserTabs.value.any { !it.incognito && it.url.isNotBlank() })
        }
        showToast(if (next) "Incognito mode on" else "Incognito mode off")
    }

    fun openBookmarksStartPage() {
        val active = getActiveTab()
        if (active.url.isNotBlank()) {
            addBrowserTab(url = "", incognito = _incognitoMode.value)
        }
        _activeMainTab.value = MainNavTab.BROWSER
    }

    fun openUrlInActiveOrNewTab(input: String, newTab: Boolean = false) {
        val resolved = buildAddressOrSearchUrl(input, settings.value)
        if (newTab) {
            addBrowserTab(resolved, _incognitoMode.value)
            return
        }
        backExhaustedTabIds.clear()
        val active = getActiveTab()
        mediaExtractor.clearForTab(active.id)
        if (resolved.isNotBlank()) {
            redirectProtectionEngine.issueOneTimeApproval(active.id, resolved)
            markUserInitiatedHistoryNav(active.id)
            if (active.incognito) recordIncognitoOrigin(resolved)
        }
        val desktopForSite = if (resolved.isNotBlank()) {
            resolvedDesktopModeForUrl(resolved, settings.value)
        } else settings.value.desktopSiteByDefault
        pendingScrollRestoreY.remove(active.id)
        updateTab(active.id) {
            it.copy(
                url = resolved,
                title = input,
                subtitle = resolved,
                desktopSite = desktopForSite,
                isLoading = resolved.isNotBlank(),
                loadProgress = if (resolved.isNotBlank()) 10 else 0,
                pageError = null,
                slowLoading = false,
                antiAdblockMessage = null,
                scrollY = 0
            )
        }
        val wv = webViews[active.id]
        if (wv != null) {
            webViewLoadedInitialUrl[active.id] = true
            wv.visibility = View.VISIBLE
            wv.onResume()
            wv.resumeTimers()
            wv.settings.userAgentString = if (desktopForSite) {
                BrowserMediaHelpers.DESKTOP_UA
            } else {
                BrowserMediaHelpers.getMobileUserAgent(app)
            }
            wv.loadUrl(resolved)
        }
    }

    fun toggleTabDesktopMode(tabId: String) {
        val tab = _browserTabs.value.firstOrNull { it.id == tabId } ?: return
        val nextDesktop = !tab.desktopSite
        val host = BrowserProtectionPolicy.normalizeHost(tab.url)
        if (host.isNotBlank() && !tab.incognito) {
            updateSettings { s ->
                s.copy(perSiteDesktopMode = s.perSiteDesktopMode + (host to nextDesktop))
            }
        }
        updateTab(tabId) { it.copy(desktopSite = nextDesktop, pageError = null) }
        webViews[tabId]?.let { wv ->
            val desiredUa = if (nextDesktop) {
                BrowserMediaHelpers.DESKTOP_UA
            } else {
                BrowserMediaHelpers.getMobileUserAgent(app)
            }
            if (wv.settings.userAgentString != desiredUa) {
                wv.settings.userAgentString = desiredUa
            }
            wv.settings.useWideViewPort = true
            wv.settings.loadWithOverviewMode = true
            if (tab.url.isNotBlank()) {
                updateTab(tabId) { it.copy(isLoading = true, loadProgress = 12) }
                wv.loadUrl(tab.url)
            }
        }
        showToast(if (nextDesktop) "Desktop site enabled" else "Mobile site enabled")
    }

    fun refreshAddressSuggestions(query: String) {
        suggestionJob?.cancel()
        val trimmed = query.trim()
        val isIncognito = getActiveTab().incognito
        val bookmarksSnapshot = bookmarks.value
        val historySnapshot = history.value

        suggestionJob = viewModelScope.launch {
            val localMatches = withContext(Dispatchers.Default) {
                val seenUrls = HashSet<String>(16)
                val out = ArrayList<AddressSuggestion>(6)
                for (bm in bookmarksSnapshot) {
                    if (out.size >= 6) break
                    if (trimmed.isBlank() || bm.title.contains(trimmed, true) || bm.url.contains(trimmed, true)) {
                        if (seenUrls.add(bm.url)) {
                            out.add(AddressSuggestion(text = bm.title, subtitle = bm.url, isHistoryOrBookmark = true, url = bm.url))
                        }
                    }
                }
                if (out.size < 6) {
                    for (h in historySnapshot) {
                        if (out.size >= 6) break
                        if (trimmed.isBlank() || h.title.contains(trimmed, true) || h.url.contains(trimmed, true)) {
                            if (seenUrls.add(h.url)) {
                                out.add(AddressSuggestion(text = h.title, subtitle = h.url, isHistoryOrBookmark = true, url = h.url))
                            }
                        }
                    }
                }
                out
            }

            _addressSuggestions.value = localMatches
            if (isIncognito) return@launch
            if (trimmed.length < 2 || trimmed.contains("://")) return@launch

            delay(180L)
            if (getActiveTab().incognito) return@launch
            val webSugs = searchSuggestionService.fetchWebSuggestions(trimmed, settings.value.searchEngine)
            val combined = withContext(Dispatchers.Default) {
                val seenWeb = HashSet<String>(webSugs.size)
                buildList(10) {
                    addAll(localMatches)
                    for (sug in webSugs) {
                        if (size >= 10) break
                        if (seenWeb.add(sug.lowercase())) {
                            add(AddressSuggestion(text = sug, isHistoryOrBookmark = false))
                        }
                    }
                }
            }
            _addressSuggestions.value = combined
        }
    }

    fun clearAddressSuggestions() {
        suggestionJob?.cancel()
        _addressSuggestions.value = emptyList()
    }

    fun returnTabToStartPage(tabId: String) {
        val wasIncognito = _browserTabs.value.firstOrNull { it.id == tabId }?.incognito == true
        webViews.remove(tabId)?.let { wv ->
            destroyWebViewSafely(wv, clearData = wasIncognito)
        }
        webViewLoadedInitialUrl.remove(tabId)
        restoredWebViewStates.remove(tabId)
        pendingScrollRestoreY.remove(tabId)
        synchronized(webViewAccessOrder) { webViewAccessOrder.remove(tabId) }
        tabSearchGraceUntilMs.remove(tabId)
        antiAdblockDismissedUrls.remove(tabId)
        _tempAllowGrants.update { it - tabId }
        mediaExtractor.clearForTab(tabId)
        redirectProtectionEngine.clearTabState(tabId)
        clearPendingRedirectsForTab(tabId)
        viewModelScope.launch(Dispatchers.IO) {
            BrowserTabSerializer.deleteWebViewStateFile(app.filesDir, tabId)
        }
        updateTab(tabId) {
            it.copy(
                url = "",
                title = if (it.incognito) "Incognito Tab" else "New Tab",
                subtitle = if (it.incognito) "Private Browsing" else "Start Page",
                canGoBack = false,
                canGoForward = false,
                isLoading = false,
                loadProgress = 0,
                scrollY = 0,
                pageError = null,
                slowLoading = false,
                antiAdblockMessage = null
            )
        }
    }

    fun updateTab(tabId: String, transform: (BrowserTab) -> BrowserTab) {
        var shouldPersist = false
        _browserTabs.update { list ->
            list.map { cur ->
                if (cur.id == tabId) {
                    val next = transform(cur)
                    if (!next.incognito && (
                            next.url != cur.url ||
                                next.title != cur.title ||
                                next.desktopSite != cur.desktopSite ||
                                kotlin.math.abs(next.scrollY - cur.scrollY) > 120
                            )
                    ) {
                        shouldPersist = true
                    }
                    next
                } else cur
            }
        }
        if (shouldPersist) {
            persistBrowserTabs()
        }
    }

    fun resolveSiteProtection(tab: BrowserTab, urlOverride: String? = null): EffectiveSiteProtection {
        val targetUrl = urlOverride?.takeIf { it.isNotBlank() } ?: tab.url
        val host = BrowserProtectionPolicy.normalizeHost(targetUrl)
        val grant = _tempAllowGrants.value[tab.id]
        if (grant != null && grant.isExpired()) {
            _tempAllowGrants.update { it - tab.id }
            return BrowserProtectionPolicy.resolveEffective(host, settings.value, tab.disableAdblockOnSite, null)
        }
        return BrowserProtectionPolicy.resolveEffective(host, settings.value, tab.disableAdblockOnSite, grant)
    }

    fun grantTemporaryAllow(tabId: String, pageUrl: String, durationMinutes: Int = 5) {
        val host = BrowserProtectionPolicy.normalizeHost(pageUrl)
        if (host.isBlank()) {
            showToast("Open a website first")
            return
        }
        val now = System.currentTimeMillis()
        val expiresAt = now + durationMinutes.coerceIn(1, 30) * 60_000L
        val grant = TempAllowGrant(host = host, grantedAtMs = now, expiresAtMs = expiresAt, tabId = tabId)
        adBlockEngine.clearVerdictCache()
        _tempAllowGrants.update { it + (tabId to grant) }
        updateTab(tabId) { it.copy(antiAdblockMessage = null) }
        webViews[tabId]?.reload()
        showToast("Protection temporarily paused on $host for ${durationMinutes}m")
        viewModelScope.launch {
            delay(expiresAt - now + 150L)
            val cur = _tempAllowGrants.value[tabId]
            if (cur != null && cur.expiresAtMs == expiresAt) {
                _tempAllowGrants.update { it - tabId }
                adBlockEngine.clearVerdictCache()
                showToast("Temporary allow expired — protection restored")
            }
        }
    }

    fun revokeTemporaryAllow(tabId: String, reload: Boolean = true) {
        if (!_tempAllowGrants.value.containsKey(tabId)) return
        _tempAllowGrants.update { it - tabId }
        adBlockEngine.clearVerdictCache()
        if (reload) webViews[tabId]?.reload()
        showToast("Protection restored for this tab")
    }

    fun updateSiteProtectionConfig(hostInput: String, transform: (SiteProtectionConfig) -> SiteProtectionConfig) {
        val host = BrowserProtectionPolicy.normalizeHost(hostInput)
        if (host.isBlank()) return
        adBlockEngine.clearVerdictCache()
        redirectProtectionEngine.clearCaches()
        val existingMatch = BrowserProtectionPolicy.findSiteConfig(host, settings.value.siteProtections)?.second
            ?: SiteProtectionConfig(
                adBlocking = settings.value.adBlocking,
                trackerBlocking = settings.value.adBlocking,
                cosmeticFiltering = settings.value.adBlocking,
                popupBlocking = settings.value.blockPopups && settings.value.popupPolicy != PopupPolicy.ALWAYS_ALLOW,
                redirectBlocking = settings.value.redirectProtectionMode != RedirectProtectionMode.DISABLED,
                thirdPartyCookies = false
            )
        val updatedCfg = transform(existingMatch)
        updateSettings { s ->
            val cleanedAllowed = s.allowedSites.filterNot {
                val c = BrowserProtectionPolicy.normalizeHost(it)
                host == c || host.endsWith(".$c")
            }
            s.copy(
                allowedSites = cleanedAllowed,
                siteProtections = s.siteProtections + (host to updatedCfg)
            )
        }
        _browserTabs.value.forEach { tab ->
            val tHost = BrowserProtectionPolicy.normalizeHost(tab.url)
            if (tHost == host || tHost.endsWith(".$host")) {
                if (tab.disableAdblockOnSite && (updatedCfg.adBlocking || updatedCfg.trackerBlocking || updatedCfg.cosmeticFiltering)) {
                    updateTab(tab.id) { it.copy(disableAdblockOnSite = false) }
                }
                webViews[tab.id]?.let { wv ->
                    runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(wv, updatedCfg.thirdPartyCookies) }
                }
            }
        }
    }

    fun resetSiteProtection(hostInput: String, tabId: String? = null) {
        val host = BrowserProtectionPolicy.normalizeHost(hostInput)
        if (host.isBlank()) return
        adBlockEngine.clearVerdictCache()
        redirectProtectionEngine.clearCaches()
        updateSettings { s ->
            val remainingMap = s.siteProtections.filterKeys { k ->
                val ck = BrowserProtectionPolicy.normalizeHost(k)
                ck != host
            }
            val cleanedAllowed = s.allowedSites.filterNot {
                val c = BrowserProtectionPolicy.normalizeHost(it)
                host == c || host.endsWith(".$c")
            }
            s.copy(siteProtections = remainingMap, allowedSites = cleanedAllowed)
        }
        if (tabId != null) {
            _tempAllowGrants.update { it - tabId }
            updateTab(tabId) { it.copy(disableAdblockOnSite = false) }
            webViews[tabId]?.let { wv ->
                runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false) }
                wv.reload()
            }
        }
        showToast("Site protection reset to defaults for $host")
    }

    fun onAntiAdblockDetected(tabId: String, reason: String) {
        val tab = _browserTabs.value.firstOrNull { it.id == tabId } ?: return
        if (tab.url.isBlank()) return
        if (antiAdblockDismissedUrls[tabId] == tab.url) return
        val effective = resolveSiteProtection(tab)
        if (effective.isTemporarilyAllowed || !effective.adBlocking) return
        updateTab(tabId) { it.copy(antiAdblockMessage = reason.ifBlank { "This site detected your ad blocker." }) }
    }

    fun dismissAntiAdblockNotice(tabId: String) {
        val tab = _browserTabs.value.firstOrNull { it.id == tabId }
        if (tab != null && tab.url.isNotBlank()) {
            antiAdblockDismissedUrls[tabId] = tab.url
        }
        updateTab(tabId) { it.copy(antiAdblockMessage = null) }
    }

    fun recordShieldBlock(verdict: BlockVerdict) {
        val category = BrowserProtectionPolicy.mapVerdictToCategory(verdict) ?: return
        recordShieldBlock(category, tabId = null, pageUrl = null, dedupTarget = null)
    }

    fun recordShieldBlock(
        category: ShieldBlockCategory,
        tabId: String?,
        pageUrl: String?,
        dedupTarget: String? = null
    ) {
        val recorded = protectionStatsTracker.record(
            category = category,
            tabId = tabId,
            siteUrlOrHost = pageUrl,
            dedupTarget = dedupTarget
        )
        if (!recorded) return
        _shieldsStats.update { s ->
            when (category) {
                ShieldBlockCategory.AD -> s.copy(adsBlocked = s.adsBlocked + 1)
                ShieldBlockCategory.POPUP -> s.copy(popupsBlocked = s.popupsBlocked + 1)
                ShieldBlockCategory.TRACKER -> s.copy(trackersBlocked = s.trackersBlocked + 1)
                ShieldBlockCategory.REDIRECT -> s.copy(redirectsBlocked = s.redirectsBlocked + 1)
            }
        }
    }

    fun recordShieldVerdict(
        verdict: BlockVerdict,
        tabId: String?,
        pageUrl: String?,
        dedupTarget: String? = null
    ) {
        val category = BrowserProtectionPolicy.mapVerdictToCategory(verdict) ?: return
        recordShieldBlock(category, tabId, pageUrl, dedupTarget)
    }

    fun toggleFilterList(id: String) {
        adBlockEngine.clearVerdictCache()
        updateSettings { s ->
            val updated = s.filterLists.map { list ->
                if (list.id == id) list.copy(enabled = !list.enabled) else list
            }
            s.copy(
                filterLists = updated,
                filterListsCount = updated.count { it.enabled }
            )
        }
    }

    fun setProtectionMode(mode: ProtectionMode) {
        adBlockEngine.clearVerdictCache()
        redirectProtectionEngine.clearCaches()
        updateSettings { s ->
            when (mode) {
                ProtectionMode.STANDARD -> s.copy(
                    protectionMode = ProtectionMode.STANDARD,
                    adBlocking = true,
                    blockPopups = true,
                    popupPolicy = if (s.popupPolicy == PopupPolicy.ALWAYS_ALLOW) PopupPolicy.ASK_ME else s.popupPolicy
                )
                ProtectionMode.STRICT -> s.copy(
                    protectionMode = ProtectionMode.STRICT,
                    adBlocking = true,
                    blockPopups = true,
                    popupPolicy = PopupPolicy.ALWAYS_BLOCK
                )
                ProtectionMode.DISABLED -> s.copy(
                    protectionMode = ProtectionMode.DISABLED,
                    adBlocking = false
                )
            }
        }
        showToast("Protection mode: ${mode.label}")
    }

    fun setRedirectProtectionMode(mode: RedirectProtectionMode) {
        redirectProtectionEngine.clearCaches()
        updateSettings { it.copy(redirectProtectionMode = mode) }
        showToast("Redirect protection: ${mode.label}")
    }

    fun resetAdBlockingDefaults() {
        adBlockEngine.clearVerdictCache()
        redirectProtectionEngine.clearCaches()
        sessionAllowedRedirects.clear()
        sessionBlockedRedirects.clear()
        updateSettings { s ->
            s.copy(
                protectionMode = ProtectionMode.STANDARD,
                redirectProtectionMode = RedirectProtectionMode.STANDARD,
                adBlocking = true,
                popupPolicy = PopupPolicy.ASK_ME,
                blockPopups = true,
                filterLists = DEFAULT_FILTER_LISTS,
                filterListsCount = DEFAULT_FILTER_LISTS.size,
                allowedSites = emptyList(),
                allowedRedirectPairs = emptyMap(),
                blockedRedirectPairs = emptyMap(),
                allowedRedirectDomains = emptyList(),
                blockedRedirectDomains = emptyList()
            )
        }
        showToast("Ad-blocking & redirect defaults restored")
    }

    fun toggleSiteException(tabId: String, pageUrl: String) {
        adBlockEngine.clearVerdictCache()
        val host = BrowserProtectionPolicy.normalizeHost(pageUrl)
        val currentTab = _browserTabs.value.firstOrNull { it.id == tabId }
        val activeGrant = _tempAllowGrants.value[tabId]?.takeIf { !it.isExpired() }
        if (activeGrant != null) {
            revokeTemporaryAllow(tabId, reload = true)
            return
        }
        val effective = currentTab?.let { resolveSiteProtection(it, pageUrl) }
        val globalShieldOn = settings.value.protectionMode != ProtectionMode.DISABLED && settings.value.adBlocking
        val wasDisabled = currentTab?.disableAdblockOnSite == true ||
            (host.isNotBlank() && BrowserProtectionPolicy.isInAllowedSites(host, settings.value.allowedSites)) ||
            (effective != null && globalShieldOn && effective.allProtectionsDisabled)
        val nowDisabled = !wasDisabled
        updateTab(tabId) { it.copy(disableAdblockOnSite = nowDisabled) }
        if (host.isNotBlank()) {
            updateSettings { s ->
                val cleanedAllowed = s.allowedSites.filterNot {
                    val c = BrowserProtectionPolicy.normalizeHost(it)
                    host == c || host.endsWith(".$c")
                }
                val updatedAllowed = if (nowDisabled) {
                    (cleanedAllowed + host).distinct()
                } else {
                    cleanedAllowed
                }
                val updatedSiteProtections = if (!nowDisabled && s.siteProtections.isNotEmpty()) {
                    val matchedKey = BrowserProtectionPolicy.findSiteConfig(host, s.siteProtections)?.first
                    if (matchedKey != null) s.siteProtections - matchedKey else s.siteProtections
                } else {
                    s.siteProtections
                }
                s.copy(
                    allowedSites = updatedAllowed,
                    siteProtections = updatedSiteProtections
                )
            }
        }
        webViews[tabId]?.reload()
        showToast(if (nowDisabled) "Protection disabled on ${host.ifBlank { "this site" }}" else "Protection enabled on ${host.ifBlank { "this site" }}")
    }

    fun setPopupPolicy(policy: PopupPolicy) {
        adBlockEngine.clearVerdictCache()
        updateSettings {
            it.copy(
                popupPolicy = policy,
                blockPopups = (policy != PopupPolicy.ALWAYS_ALLOW)
            )
        }
    }

    fun toggleBlockPopups() {
        adBlockEngine.clearVerdictCache()
        updateSettings { s ->
            val nextBlock = !s.blockPopups
            val nextPolicy = if (nextBlock) {
                if (s.popupPolicy == PopupPolicy.ALWAYS_ALLOW) PopupPolicy.ASK_ME else s.popupPolicy
            } else {
                PopupPolicy.ALWAYS_ALLOW
            }
            s.copy(blockPopups = nextBlock, popupPolicy = nextPolicy)
        }
    }

    fun addAllowedSite(site: String) {
        val clean = site.trim().lowercase().removePrefix("https://").removePrefix("http://").substringBefore('/').removePrefix("www.")
        if (clean.isBlank()) return
        adBlockEngine.clearVerdictCache()
        updateSettings { it.copy(allowedSites = (it.allowedSites + clean).distinct()) }
    }

    fun removeAllowedSite(site: String) {
        adBlockEngine.clearVerdictCache()
        updateSettings { it.copy(allowedSites = it.allowedSites - site) }
    }

    fun refreshFilterListsNow() {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = adBlockEngine.syncFilterLists(clientProvider = { app.okHttpClient }, force = true)
            settingsRepo.update { it.copy(lastCheckedUpdates = "Just now") }
            showToast(if (updated) "Filter lists updated & cached" else "Filter lists checked (${adBlockEngine.totalRuleCount} rules active)")
        }
    }

    // Search-click transition grace helpers
    fun markSearchTransitionGrace(tabId: String, durationMs: Long = 4500L) {
        tabSearchGraceUntilMs[tabId] = System.currentTimeMillis() + durationMs
    }

    fun isWithinSearchGrace(tabId: String): Boolean {
        val until = tabSearchGraceUntilMs[tabId] ?: return false
        return System.currentTimeMillis() <= until
    }

    fun clearSearchTransitionGrace(tabId: String) {
        tabSearchGraceUntilMs.remove(tabId)
    }

    fun markUserInitiatedHistoryNav(tabId: String, durationMs: Long = 3500L) {
        tabUserHistoryNavUntilMs[tabId] = System.currentTimeMillis() + durationMs
    }

    fun isWithinUserHistoryNav(tabId: String): Boolean {
        val until = tabUserHistoryNavUntilMs[tabId] ?: return false
        return System.currentTimeMillis() <= until
    }

    // Redirect & Popup Permission handling
    fun isRedirectAlreadyAllowed(fromUrl: String?, toUrl: String): Boolean {
        val currentPairs = mergedAllowedRedirectPairs()
        return redirectProtectionEngine.isPairAlwaysAllowed(
            sourceUrl = fromUrl,
            destinationUrl = toUrl,
            allowedRedirectPairs = currentPairs,
            allowedRedirectDomains = settings.value.allowedRedirectDomains
        )
    }

    fun isRedirectAlreadyBlocked(fromUrl: String?, toUrl: String): Boolean {
        val currentPairs = mergedBlockedRedirectPairs()
        return redirectProtectionEngine.isPairAlwaysBlocked(
            sourceUrl = fromUrl,
            destinationUrl = toUrl,
            blockedRedirectPairs = currentPairs,
            blockedRedirectDomains = settings.value.blockedRedirectDomains
        )
    }

    fun mergedAllowedRedirectPairs(): Map<String, Set<String>> {
        val persisted = settings.value.allowedRedirectPairs
        if (sessionAllowedRedirects.isEmpty()) return persisted
        val merged = persisted.mapValues { it.value.toMutableSet() }.toMutableMap()
        sessionAllowedRedirects.forEach { (src, targets) ->
            merged.getOrPut(src) { mutableSetOf() }.addAll(targets)
        }
        return merged
    }

    fun mergedBlockedRedirectPairs(): Map<String, Set<String>> {
        val persisted = settings.value.blockedRedirectPairs
        if (sessionBlockedRedirects.isEmpty()) return persisted
        val merged = persisted.mapValues { it.value.toMutableSet() }.toMutableMap()
        sessionBlockedRedirects.forEach { (src, targets) ->
            merged.getOrPut(src) { mutableSetOf() }.addAll(targets)
        }
        return merged
    }

    private fun normalizeRuleDomain(raw: String, allowWildcard: Boolean = false): String? {
        val trimmed = raw.trim().lowercase()
        if (trimmed.isBlank()) return if (allowWildcard) "*" else null
        if (allowWildcard && trimmed == "*") return "*"
        val noScheme = trimmed.removePrefix("https://").removePrefix("http://")
            .substringBefore('/').substringBefore('?').substringBefore(':')
            .removePrefix("www.")
        if (noScheme.isBlank() || !noScheme.contains('.')) return null
        return adBlockEngine.extractBaseDomain(noScheme).ifBlank { noScheme }
    }

    fun addRedirectRule(sourceInput: String, targetInput: String, allow: Boolean): Boolean {
        val trimmedSource = sourceInput.trim()
        val src = if (trimmedSource.isBlank() || trimmedSource == "*") {
            "*"
        } else {
            normalizeRuleDomain(trimmedSource, allowWildcard = false) ?: return false
        }
        val dst = normalizeRuleDomain(targetInput, allowWildcard = false) ?: return false
        redirectProtectionEngine.clearCaches()
        if (allow) {
            sessionBlockedRedirects[src]?.remove(dst)
            sessionAllowedRedirects.getOrPut(src) { java.util.Collections.synchronizedSet(mutableSetOf()) }.add(dst)
        } else {
            sessionAllowedRedirects[src]?.remove(dst)
            sessionBlockedRedirects.getOrPut(src) { java.util.Collections.synchronizedSet(mutableSetOf()) }.add(dst)
        }
        if (src == "*") {
            updateSettings { s ->
                val newAllowed = (s.allowedRedirectDomains.filterNot { it == dst } + if (allow) listOf(dst) else emptyList()).distinct()
                val newBlocked = (s.blockedRedirectDomains.filterNot { it == dst } + if (!allow) listOf(dst) else emptyList()).distinct()
                s.copy(allowedRedirectDomains = newAllowed, blockedRedirectDomains = newBlocked)
            }
        } else {
            updateSettings { s ->
                val allowedMap = s.allowedRedirectPairs.mapValues { it.value.toMutableSet() }.toMutableMap()
                val blockedMap = s.blockedRedirectPairs.mapValues { it.value.toMutableSet() }.toMutableMap()
                if (allow) {
                    blockedMap[src]?.remove(dst)
                    if (blockedMap[src]?.isEmpty() == true) blockedMap.remove(src)
                    allowedMap.getOrPut(src) { mutableSetOf() }.add(dst)
                } else {
                    allowedMap[src]?.remove(dst)
                    if (allowedMap[src]?.isEmpty() == true) allowedMap.remove(src)
                    blockedMap.getOrPut(src) { mutableSetOf() }.add(dst)
                }
                s.copy(
                    allowedRedirectPairs = allowedMap.mapValues { it.value.toSet() },
                    blockedRedirectPairs = blockedMap.mapValues { it.value.toSet() }
                )
            }
        }
        return true
    }

    fun removeRedirectRule(sourceOrWildcard: String, target: String, allow: Boolean) {
        val src = sourceOrWildcard.trim().ifBlank { "*" }
        redirectProtectionEngine.clearCaches()
        if (allow) sessionAllowedRedirects[src]?.remove(target) else sessionBlockedRedirects[src]?.remove(target)
        if (src == "*") {
            updateSettings { s ->
                if (allow) s.copy(allowedRedirectDomains = s.allowedRedirectDomains - target)
                else s.copy(blockedRedirectDomains = s.blockedRedirectDomains - target)
            }
        } else {
            updateSettings { s ->
                val map = (if (allow) s.allowedRedirectPairs else s.blockedRedirectPairs)
                    .mapValues { it.value.toMutableSet() }.toMutableMap()
                map[src]?.remove(target)
                if (map[src]?.isEmpty() == true) map.remove(src)
                if (allow) s.copy(allowedRedirectPairs = map.mapValues { it.value.toSet() })
                else s.copy(blockedRedirectPairs = map.mapValues { it.value.toSet() })
            }
        }
    }

    fun toggleRedirectRuleDisposition(sourceOrWildcard: String, target: String, currentlyAllowed: Boolean) {
        removeRedirectRule(sourceOrWildcard, target, currentlyAllowed)
        addRedirectRule(sourceOrWildcard, target, !currentlyAllowed)
    }

    fun updateRedirectRule(
        oldSource: String,
        oldTarget: String,
        oldAllowed: Boolean,
        newSourceInput: String,
        newTargetInput: String,
        newAllowed: Boolean
    ): Boolean {
        val normalizedDst = normalizeRuleDomain(newTargetInput, allowWildcard = false) ?: return false
        val normalizedSrc = normalizeRuleDomain(newSourceInput, allowWildcard = true) ?: "*"
        removeRedirectRule(oldSource, oldTarget, oldAllowed)
        return addRedirectRule(normalizedSrc, normalizedDst, newAllowed)
    }

    fun removeAllowedRedirectPair(sourceBase: String, targetBase: String) {
        removeRedirectRule(sourceBase, targetBase, allow = true)
    }

    fun clearAllowedRedirectPairs() {
        sessionAllowedRedirects.clear()
        sessionBlockedRedirects.clear()
        redirectProtectionEngine.clearCaches()
        updateSettings {
            it.copy(
                allowedRedirectPairs = emptyMap(),
                blockedRedirectPairs = emptyMap(),
                allowedRedirectDomains = emptyList(),
                blockedRedirectDomains = emptyList()
            )
        }
    }

    private fun clearPendingRedirectsForTab(tabId: String) {
        val iter = pendingRedirectQueue.iterator()
        while (iter.hasNext()) {
            if (iter.next().tabId == tabId) iter.remove()
        }
        if (_pendingRedirect.value?.tabId == tabId) {
            advanceRedirectQueue()
        }
    }

    fun requestRedirectPermission(
        tabId: String,
        targetUrl: String,
        isPopup: Boolean,
        sourceUrl: String = "",
        reason: String = "Suspicious external redirect detected",
        riskScore: Int = 50,
        category: RedirectCategory = RedirectCategory.SUSPICIOUS_REDIRECT,
        initiationMethod: NavigationInitiation = NavigationInitiation.UNKNOWN
    ) {
        if (redirectProtectionEngine.isWithinBlockCooldown(tabId, targetUrl)) return
        val tab = _browserTabs.value.firstOrNull { it.id == tabId }
        val effectiveSource = sourceUrl.ifBlank { tab?.url.orEmpty() }
        val srcDomain = adBlockEngine.extractHost(effectiveSource).orEmpty()
        val dstDomain = adBlockEngine.extractHost(targetUrl) ?: targetUrl.take(48)
        val req = PendingRedirectRequest(
            tabId = tabId,
            sourceUrl = effectiveSource,
            sourceDomain = srcDomain,
            targetUrl = targetUrl,
            targetDomain = dstDomain,
            isPopup = isPopup,
            reason = reason,
            riskScore = riskScore,
            category = category,
            initiationMethod = initiationMethod
        )
        val current = _pendingRedirect.value
        if (current == null) {
            _pendingRedirect.value = req
        } else if (!(current.tabId == tabId && current.targetUrl == targetUrl) &&
            pendingRedirectQueue.none { it.tabId == tabId && it.targetUrl == targetUrl }
        ) {
            pendingRedirectQueue.addLast(req)
        }
    }

    private fun advanceRedirectQueue() {
        _pendingRedirect.value = if (pendingRedirectQueue.isNotEmpty()) {
            pendingRedirectQueue.removeFirst()
        } else null
    }

    fun allowRedirectAlways() {
        val req = _pendingRedirect.value ?: return
        advanceRedirectQueue()
        val fromBase = adBlockEngine.extractHost(req.sourceUrl)?.let(adBlockEngine::extractBaseDomain)
        val toBase = adBlockEngine.extractHost(req.targetUrl)?.let(adBlockEngine::extractBaseDomain)
        if (!fromBase.isNullOrBlank() && !toBase.isNullOrBlank()) {
            sessionBlockedRedirects[fromBase]?.remove(toBase)
            sessionAllowedRedirects.getOrPut(fromBase) { java.util.Collections.synchronizedSet(mutableSetOf()) }.add(toBase)
            updateSettings { s ->
                val updatedAllowed = s.allowedRedirectPairs.mapValues { it.value.toSet() }.toMutableMap()
                updatedAllowed[fromBase] = (updatedAllowed[fromBase].orEmpty() + toBase)
                val updatedBlocked = s.blockedRedirectPairs.mapValues { it.value.toMutableSet() }.toMutableMap()
                updatedBlocked[fromBase]?.remove(toBase)
                if (updatedBlocked[fromBase]?.isEmpty() == true) updatedBlocked.remove(fromBase)
                s.copy(
                    allowedRedirectPairs = updatedAllowed,
                    blockedRedirectPairs = updatedBlocked.mapValues { it.value.toSet() }
                )
            }
        }
        redirectProtectionEngine.issueOneTimeApproval(req.tabId, req.targetUrl)
        navigateAfterPermission(req)
    }

    fun allowRedirectOnce() {
        val req = _pendingRedirect.value ?: return
        advanceRedirectQueue()
        redirectProtectionEngine.issueOneTimeApproval(req.tabId, req.targetUrl)
        navigateAfterPermission(req)
    }

    fun blockPendingRedirect() {
        val req = _pendingRedirect.value ?: return
        redirectProtectionEngine.recordBlockedCooldown(req.tabId, req.targetUrl)
        val fromBase = adBlockEngine.extractHost(req.sourceUrl)?.let(adBlockEngine::extractBaseDomain)
        val blockedBase = adBlockEngine.extractHost(req.targetUrl)?.let(adBlockEngine::extractBaseDomain)
        if (!fromBase.isNullOrBlank() && !blockedBase.isNullOrBlank()) {
            sessionAllowedRedirects[fromBase]?.remove(blockedBase)
            sessionBlockedRedirects.getOrPut(fromBase) { java.util.Collections.synchronizedSet(mutableSetOf()) }.add(blockedBase)
            updateSettings { s ->
                val updatedBlocked = s.blockedRedirectPairs.mapValues { it.value.toSet() }.toMutableMap()
                updatedBlocked[fromBase] = (updatedBlocked[fromBase].orEmpty() + blockedBase)
                val updatedAllowed = s.allowedRedirectPairs.mapValues { it.value.toMutableSet() }.toMutableMap()
                updatedAllowed[fromBase]?.remove(blockedBase)
                if (updatedAllowed[fromBase]?.isEmpty() == true) updatedAllowed.remove(fromBase)
                s.copy(
                    blockedRedirectPairs = updatedBlocked,
                    allowedRedirectPairs = updatedAllowed.mapValues { it.value.toSet() }
                )
            }
        }
        val iter = pendingRedirectQueue.iterator()
        while (iter.hasNext()) {
            val queued = iter.next()
            val qBase = adBlockEngine.extractHost(queued.targetUrl)?.let(adBlockEngine::extractBaseDomain)
            if (queued.tabId == req.tabId && (queued.targetUrl == req.targetUrl || (blockedBase != null && blockedBase == qBase))) {
                iter.remove()
            }
        }
        advanceRedirectQueue()
        recordShieldBlock(
            category = if (req.isPopup) ShieldBlockCategory.POPUP else ShieldBlockCategory.REDIRECT,
            tabId = req.tabId,
            pageUrl = req.sourceUrl,
            dedupTarget = req.targetUrl
        )
    }

    private fun navigateAfterPermission(req: PendingRedirectRequest) {
        if (req.isPopup) {
            val s = settings.value
            val effectiveIncognito = _incognitoMode.value || s.privateBrowsingDefault
            val id = "tab_${UUID.randomUUID().toString().take(6)}"
            val resolved = buildAddressOrSearchUrl(req.targetUrl, s)
            redirectProtectionEngine.issueOneTimeApproval(id, resolved)
            val tab = BrowserTab(
                id = id,
                title = req.targetDomain.ifBlank { resolved },
                subtitle = resolved,
                url = resolved,
                incognito = effectiveIncognito,
                desktopSite = resolvedDesktopModeForUrl(resolved, s)
            )
            backExhaustedTabIds.clear()
            _browserTabs.update { it + tab }
            _activeBrowserTabId.value = id
        } else {
            updateTab(req.tabId) { it.copy(url = req.targetUrl, subtitle = req.targetUrl, isLoading = true) }
            webViews[req.tabId]?.loadUrl(req.targetUrl)
        }
    }

    // Bookmarks, Folders & History & Credentials
    fun toggleBookmarkForTab(tab: BrowserTab) {
        if (tab.url.isBlank()) {
            showToast("Open a page first")
            return
        }
        viewModelScope.launch {
            val existing = browserDao.getBookmarkByUrl(tab.url)
            if (existing != null) {
                browserDao.deleteBookmarkById(existing.id)
                showToast("Bookmark removed")
            } else {
                browserDao.insertBookmark(BookmarkEntity(title = tab.title.ifBlank { tab.url }, url = tab.url, folderId = 0L))
                showToast("Bookmark saved")
            }
        }
    }

    fun saveOrUpdateBookmark(bookmarkId: Long?, titleInput: String, urlInput: String, folderId: Long = 0L) {
        val rawUrl = urlInput.trim()
        if (rawUrl.isBlank()) {
            showToast("Enter a valid URL")
            return
        }
        val cleanUrl = if (rawUrl.contains("://")) rawUrl else "https://$rawUrl"
        val cleanTitle = titleInput.trim().ifBlank { cleanUrl }
        viewModelScope.launch {
            val existingByUrl = browserDao.getBookmarkByUrl(cleanUrl)
            if (bookmarkId == null) {
                if (existingByUrl != null) {
                    showToast("URL is already bookmarked")
                    return@launch
                }
                browserDao.insertBookmark(BookmarkEntity(title = cleanTitle, url = cleanUrl, folderId = folderId))
                showToast("Bookmark added")
            } else {
                if (existingByUrl != null && existingByUrl.id != bookmarkId) {
                    showToast("Another bookmark already uses this URL")
                    return@launch
                }
                browserDao.updateBookmark(id = bookmarkId, title = cleanTitle, url = cleanUrl, folderId = folderId)
                showToast("Bookmark updated")
            }
        }
    }

    fun moveBookmarkToFolder(bookmarkId: Long, folderId: Long) {
        viewModelScope.launch {
            browserDao.moveBookmarkToFolder(bookmarkId, folderId)
            showToast("Bookmark moved")
        }
    }

    fun createBookmarkFolder(nameInput: String) {
        val cleanName = nameInput.trim()
        if (cleanName.isBlank()) {
            showToast("Enter a folder name")
            return
        }
        viewModelScope.launch {
            val dup = browserDao.getBookmarkFolderByName(cleanName)
            if (dup != null) {
                showToast("Folder \"$cleanName\" already exists")
                return@launch
            }
            browserDao.insertBookmarkFolder(BookmarkFolderEntity(name = cleanName))
            showToast("Folder created")
        }
    }

    fun renameBookmarkFolder(folderId: Long, newNameInput: String) {
        val cleanName = newNameInput.trim()
        if (cleanName.isBlank()) {
            showToast("Enter a folder name")
            return
        }
        viewModelScope.launch {
            val dup = browserDao.getBookmarkFolderByName(cleanName)
            if (dup != null && dup.id != folderId) {
                showToast("Folder \"$cleanName\" already exists")
                return@launch
            }
            browserDao.renameBookmarkFolder(folderId, cleanName)
            showToast("Folder renamed")
        }
    }

    fun deleteBookmarkFolder(folderId: Long) {
        viewModelScope.launch {
            browserDao.moveBookmarksToRoot(folderId)
            browserDao.deleteBookmarkFolderById(folderId)
            showToast("Folder deleted (bookmarks kept)")
        }
    }

    fun deleteBookmark(id: Long) {
        viewModelScope.launch {
            browserDao.deleteBookmarkById(id)
            showToast("Bookmark removed")
        }
    }

    fun recordHistoryIfEnabled(tab: BrowserTab, title: String, url: String) {
        if (tab.incognito || !settings.value.saveHistory || url.isBlank()) return
        viewModelScope.launch {
            browserDao.deleteHistoryByUrl(url)
            browserDao.insertHistory(HistoryEntity(title = title.ifBlank { url }, url = url))
            browserDao.pruneHistory()
        }
    }

    fun updateHistoryTitleIfEnabled(tab: BrowserTab, url: String, title: String) {
        if (tab.incognito || !settings.value.saveHistory || url.isBlank() || title.isBlank() || title == url) return
        viewModelScope.launch {
            browserDao.updateHistoryTitleByUrl(url, title)
        }
    }

    fun deleteHistoryEntry(id: Long) {
        viewModelScope.launch {
            browserDao.deleteHistoryById(id)
            showToast("Removed from history")
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            browserDao.clearHistory()
            showToast("History cleared")
        }
    }

    fun saveCredential(host: String, username: String, password: String) {
        if (host.isBlank() || username.isBlank() || password.isBlank()) return
        val encrypted = VaultCrypto.encryptPassword(password)
        viewModelScope.launch {
            browserDao.upsertCredential(SavedCredentialEntity(host = host, username = username, encryptedPassword = encrypted))
            showToast("Credential saved")
        }
    }

    fun decryptCredentialPassword(stored: String): String = VaultCrypto.decryptPassword(stored)

    fun deleteCredential(id: Long) {
        viewModelScope.launch { browserDao.deleteCredential(id) }
    }

    // Watches checker & Vault PIN helpers
    fun checkWatchedUrlsNow() {
        val urls = settings.value.watchedUrls.filter { it.startsWith("http", ignoreCase = true) }
        if (urls.isEmpty()) {
            showToast("No valid watched URLs to check")
            return
        }
        showToast("Checking ${urls.size} watched URL(s)...")
        viewModelScope.launch {
            var foundCount = 0
            for (u in urls) {
                val probe = downloadEngine.probeDownloadMetadata(u)
                if (probe.contentLength > 0L || probe.acceptRanges || probe.isHls) {
                    foundCount++
                    val name = probe.suggestedName ?: DownloadEngine.inferFileName(u, probe.isHls)
                    if (settings.value.autoDownloadEnabled) {
                        downloadEngine.startNewDownload(url = u, fileName = name, isHls = probe.isHls)
                    } else if (_pendingDownloadPrompt.value == null) {
                        openDownloadPrompt(url = u, fileName = name, isHls = probe.isHls, knownSizeBytes = probe.contentLength)
                    }
                }
            }
            showToast(
                if (foundCount > 0) "Found $foundCount downloadable watched URL(s)"
                else "Checked ${urls.size} URL(s) — no direct media updates"
            )
        }
    }

    fun setShowHiddenTransfers(show: Boolean) {
        _showHiddenTransfers.value = show
    }

    fun getVaultPinLockoutRemainingMs(): Long {
        val remaining = vaultLockedUntilMs - System.currentTimeMillis()
        return if (remaining > 0L) remaining else 0L
    }

    fun isVaultLocked(): Boolean = settings.value.vaultPin.isNotBlank()

    fun verifyVaultPin(pin: String): Boolean {
        if (getVaultPinLockoutRemainingMs() > 0L) return false
        val stored = settings.value.vaultPin
        if (stored.isBlank()) return true
        val matched = VaultCrypto.verifyPin(pin, stored)
        if (matched) {
            _vaultFailedAttempts.value = 0
            vaultLockedUntilMs = 0L
            if (!VaultCrypto.isPinHash(stored)) {
                updateSettings { it.copy(vaultPin = VaultCrypto.hashPin(pin.trim())) }
            }
        } else {
            val fails = _vaultFailedAttempts.value + 1
            _vaultFailedAttempts.value = fails
            if (fails >= 5) {
                val backoffSec = (30L * (1L shl (fails - 5).coerceAtMost(4))).coerceAtMost(300L)
                vaultLockedUntilMs = System.currentTimeMillis() + backoffSec * 1000L
            }
        }
        return matched
    }

    fun updateVaultPin(newPin: String, currentPin: String = ""): Boolean {
        val stored = settings.value.vaultPin
        if (stored.isNotBlank()) {
            if (getVaultPinLockoutRemainingMs() > 0L) {
                val secs = (getVaultPinLockoutRemainingMs() / 1000L).coerceAtLeast(1L)
                showToast("Too many attempts. Try again in ${secs}s")
                return false
            }
            if (!verifyVaultPin(currentPin)) {
                showToast("Current Vault PIN is incorrect")
                return false
            }
        }
        val clean = newPin.trim()
        val hashed = if (clean.isEmpty()) "" else VaultCrypto.hashPin(clean)
        updateSettings { it.copy(vaultPin = hashed) }
        if (clean.isEmpty()) {
            _vaultFailedAttempts.value = 0
            vaultLockedUntilMs = 0L
        }
        showToast(if (clean.isEmpty()) "Vault PIN removed" else "Vault PIN updated")
        return true
    }

    // Settings helper
    fun updateSettings(transform: (UdmSettings) -> UdmSettings) {
        viewModelScope.launch { settingsRepo.update(transform) }
    }

    suspend fun buildBackupJson(): String {
        // Exclude hidden vault downloads from unauthenticated backup exports
        val dlList = downloadDao.getAllOnce().filterNot { it.hiddenFile }
        val arr = JSONArray().apply {
            dlList.forEach { d ->
                put(
                    JSONObject()
                        .put("fileName", d.fileName)
                        .put("url", d.url)
                        .put("pageUrl", d.pageUrl)
                        .put("status", d.status.name)
                        .put("headersJson", d.headersJson)
                        .put("isHls", d.isHls)
                        .put("saveFolder", d.saveFolder)
                        .put("expectedChecksum", d.expectedChecksum)
                )
            }
        }
        val folders = browserDao.getBookmarkFoldersOnce()
        val folderNameById = folders.associate { it.id to it.name }
        val foldersArr = JSONArray().apply {
            folders.forEach { f -> put(JSONObject().put("name", f.name)) }
        }
        val bmArr = JSONArray().apply {
            browserDao.getBookmarksOnce().forEach { bm ->
                put(
                    JSONObject()
                        .put("title", bm.title)
                        .put("url", bm.url)
                        .put("folderName", folderNameById[bm.folderId].orEmpty())
                )
            }
        }
        val baseJson = settingsRepo.exportJson(arr)
        return JSONObject(baseJson)
            .put("bookmarkFolders", foldersArr)
            .put("bookmarks", bmArr)
            .toString(2)
    }

    suspend fun restoreFromBackupJson(raw: String): Boolean {
        val ok = settingsRepo.importJson(raw)
        if (ok) {
            runCatching {
                val root = JSONObject(raw)
                val folderIdByName = hashMapOf<String, Long>()
                browserDao.getBookmarkFoldersOnce().forEach { folderIdByName[it.name.lowercase()] = it.id }
                val foldersArr = root.optJSONArray("bookmarkFolders")
                if (foldersArr != null) {
                    for (i in 0 until foldersArr.length()) {
                        val obj = foldersArr.optJSONObject(i) ?: continue
                        val name = obj.optString("name").trim()
                        if (name.isNotBlank() && !folderIdByName.containsKey(name.lowercase())) {
                            val newId = browserDao.insertBookmarkFolder(BookmarkFolderEntity(name = name))
                            if (newId > 0L) folderIdByName[name.lowercase()] = newId
                        }
                    }
                }
                val bmArr = root.optJSONArray("bookmarks")
                if (bmArr != null) {
                    val existingBmUrls = browserDao.getBookmarksOnce().map { it.url.trim().lowercase() }.toHashSet()
                    for (i in 0 until bmArr.length()) {
                        val obj = bmArr.optJSONObject(i) ?: continue
                        val url = obj.optString("url").trim()
                        if (url.isNotBlank() && existingBmUrls.add(url.lowercase())) {
                            val fName = obj.optString("folderName").trim()
                            val fId = if (fName.isNotBlank()) folderIdByName[fName.lowercase()] ?: 0L else 0L
                            browserDao.insertBookmark(
                                BookmarkEntity(
                                    title = obj.optString("title").ifBlank { url },
                                    url = url,
                                    folderId = fId
                                )
                            )
                        }
                    }
                }
                val arr = root.optJSONArray("downloads")
                if (arr != null && settingsRepo.getCurrent().backupIncludeDownloads) {
                    val existingUrls = downloadDao.getAllOnce().map { it.url }.toSet()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val url = obj.optString("url").trim()
                        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
                        if (existingUrls.contains(url)) continue
                        val fileName = obj.optString("fileName")
                        val pageUrl = obj.optString("pageUrl")
                        val headersJson = obj.optString("headersJson")
                        val headers = if (headersJson.isNotBlank()) DownloadHelpers.decodeHeaders(headersJson) else emptyMap()
                        val isHls = obj.optBoolean("isHls", false) || DownloadHelpers.isHlsOrDashUrl(url)
                        val saveFolder = obj.optString("saveFolder").takeIf { it.isNotBlank() }
                        val resolvedName = fileName.takeIf { it.isNotBlank() }
                            ?: DownloadEngine.inferFileName(url, isHls)
                        // Never auto-start arbitrary URLs from an imported backup; restore paused for safety
                        downloadEngine.startNewDownload(
                            DownloadRequestOptions(
                                url = url,
                                fileName = resolvedName,
                                pageUrl = pageUrl,
                                headers = headers,
                                isHls = isHls,
                                customFolder = saveFolder,
                                startImmediately = false,
                                duplicateAction = DuplicateAction.KEEP_BOTH
                            )
                        )
                    }
                }
            }
            showToast("Backup restored (downloads added paused)")
        } else {
            showToast("Invalid backup file")
        }
        return ok
    }

    fun buildAddressOrSearchUrl(input: String, currentSettings: UdmSettings): String =
        BrowserTabSerializer.buildAddressOrSearchUrl(input, currentSettings)

    override fun onCleared() {
        webViews.values.forEach { wv ->
            destroyWebViewSafely(wv)
        }
        webViews.clear()
        super.onCleared()
    }
}

private const val PAUSE_INACTIVE_WEBVIEW_MEDIA_JS =
    "window.__udmSetTabActive&&window.__udmSetTabActive(false);" +
        "window.__udmSetVideoObsActive&&window.__udmSetVideoObsActive(false);" +
        "try{var ms=document.querySelectorAll('video, audio');" +
        "for(var i=0;i<ms.length;i++){if(ms[i]&&!ms[i].paused){ms[i].pause();}}}catch(e){}"

