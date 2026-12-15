package com.example.ui

import android.app.Application
import android.content.Context
import android.content.MutableContextWrapper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import com.example.browser.DetectedMediaItem
import com.example.browser.MediaCategory
import com.example.browser.SubtitleTrack
import com.example.data.local.BookmarkEntity
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.local.HistoryEntity
import com.example.data.local.SavedCredentialEntity
import com.example.data.preferences.CustomSearchEngine
import com.example.data.preferences.UdmSettings
import com.example.download.DownloadEngine
import com.example.download.DownloadMetadataProbe
import com.example.download.DownloadRequestOptions
import com.example.ui.components.MainNavTab
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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
import org.json.JSONArray
import org.json.JSONObject

enum class TransferFilter(val label: String) {
    ALL("All"),
    DOWNLOADING("Downloading"),
    PAUSED("Paused"),
    FINISHED("Finished")
}

enum class SettingsPage {
    MAIN,
    APPEARANCE,
    BROWSER,
    BROWSER_GENERAL,
    BROWSER_POPUPS,
    BROWSER_MORE
}

data class BrowserTab(
    val id: String,
    val title: String = "New Tab",
    val subtitle: String = "Start Page",
    val url: String = "",
    val incognito: Boolean = false,
    val desktopSite: Boolean = false,
    val disableAdblockOnSite: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isLoading: Boolean = false,
    val loadProgress: Int = 0
)

data class ShieldsStats(
    val adsBlocked: Int = 0,
    val popupsBlocked: Int = 0,
    val trackersBlocked: Int = 0
) {
    val totalBlocked: Int get() = adsBlocked + popupsBlocked + trackersBlocked
}

data class PendingRedirectRequest(
    val tabId: String,
    val targetUrl: String,
    val targetDomain: String,
    val isPopup: Boolean
)

data class PlayerLaunchRequest(
    val title: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<SubtitleTrack> = emptyList()
)

data class PendingDownloadPrompt(
    val url: String,
    val fileName: String,
    val pageUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val isHls: Boolean = false,
    val knownSizeBytes: Long = -1L,
    val resumeSupported: Boolean? = null,
    val responseHeaders: Map<String, String> = emptyMap(),
    val isProbing: Boolean = false
)

class UdmViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as UdmApplication
    private val downloadDao = app.database.downloadDao()
    private val browserDao = app.database.browserDao()
    val settingsRepo = app.settingsRepository
    val adBlockEngine: AdBlockEngine = app.adBlockEngine
    val mediaExtractor = app.mediaExtractorEngine
    val searchSuggestionService = app.searchSuggestionService
    val downloadEngine = app.downloadEngine

    val settings: StateFlow<UdmSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UdmSettings())

    val transfers: StateFlow<List<DownloadEntity>> = downloadEngine.downloadsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val bookmarks: StateFlow<List<BookmarkEntity>> = browserDao.observeBookmarks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val history: StateFlow<List<HistoryEntity>> = browserDao.observeHistory()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val savedCredentials: StateFlow<List<SavedCredentialEntity>> = browserDao.observeCredentials()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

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

    private val _shieldsStats = MutableStateFlow(ShieldsStats())
    val shieldsStats: StateFlow<ShieldsStats> = _shieldsStats.asStateFlow()

    private val _pendingRedirect = MutableStateFlow<PendingRedirectRequest?>(null)
    val pendingRedirect: StateFlow<PendingRedirectRequest?> = _pendingRedirect.asStateFlow()

    // Allowed redirect pairs (sourceBaseDomain -> set of allowed targetBaseDomains)
    private val sessionAllowedRedirects = ConcurrentHashMap<String, MutableSet<String>>()
    private val oneTimeAllowedUrls = ConcurrentHashMap<String, Boolean>()

    // Link Refresh target download ID
    private val _refreshTargetDownloadId = MutableStateFlow<String?>(null)
    val refreshTargetDownloadId: StateFlow<String?> = _refreshTargetDownloadId.asStateFlow()

    // In-app Video Player
    private val _playerRequest = MutableStateFlow<PlayerLaunchRequest?>(null)
    val playerRequest: StateFlow<PlayerLaunchRequest?> = _playerRequest.asStateFlow()

    // Pre-download confirmation modal ("Download file!")
    private val _pendingDownloadPrompt = MutableStateFlow<PendingDownloadPrompt?>(null)
    val pendingDownloadPrompt: StateFlow<PendingDownloadPrompt?> = _pendingDownloadPrompt.asStateFlow()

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
    private val webViewLoadedInitialUrl = ConcurrentHashMap<String, Boolean>()

    // Tracks tabs whose backward web history was exhausted during sequential Back navigation
    private val backExhaustedTabIds = mutableSetOf<String>()

    // Auto-download deduplication within app session
    private val autoDownloadedUrls = ConcurrentHashMap<String, Boolean>()

    // Toast
    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()
    private var toastJob: Job? = null

    init {
        viewModelScope.launch {
            mediaExtractor.mediaByTab.collect { mediaMap ->
                val s = settings.value
                if (!s.autoDownloadEnabled) return@collect
                if (s.autoDownloadWifiOnly && !isCurrentlyOnWifi()) return@collect
                mediaMap.values.flatten().forEach { item ->
                    if (item.category != MediaCategory.VIDEO && item.category != MediaCategory.AUDIO) return@forEach
                    if (item.sizeBytes > 0L && item.sizeBytes < s.minVideoFileSizeBytes) return@forEach
                    val key = "${item.pageUrl}|${item.url}"
                    if (autoDownloadedUrls.putIfAbsent(key, true) == null) {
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

    private fun isCurrentlyOnWifi(): Boolean {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun showToast(msg: String) {
        toastJob?.cancel()
        _toastMessage.value = msg
        toastJob = viewModelScope.launch {
            delay(2300L)
            _toastMessage.value = null
        }
    }

    fun selectMainTab(tab: MainNavTab) {
        if (tab == MainNavTab.SETTINGS && _activeMainTab.value == MainNavTab.SETTINGS) {
            _settingsPage.value = SettingsPage.MAIN
        }
        _activeMainTab.value = tab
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
        val hlsFlag = isHls || url.lowercase().substringBefore('?').endsWith(".m3u8")
        val rawName = fileName?.takeIf { it.isNotBlank() } ?: DownloadEngine.inferFileName(url, hlsFlag)
        val initialName = if (settings.value.assistantEnabled) {
            DownloadEngine.cleanSmartFileName(rawName)
        } else {
            DownloadEngine.sanitizeFileName(rawName)
        }
        _pendingDownloadPrompt.value = PendingDownloadPrompt(
            url = url.trim(),
            fileName = initialName,
            pageUrl = pageUrl,
            headers = headers,
            isHls = hlsFlag,
            knownSizeBytes = knownSizeBytes,
            resumeSupported = if (hlsFlag) true else null,
            isProbing = url.startsWith("http", ignoreCase = true)
        )
        if (url.startsWith("http", ignoreCase = true)) {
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
            _pendingDownloadPrompt.update { cur ->
                if (cur == null) null
                else {
                    val resolvedName = if (cur.fileName.isBlank() || cur.fileName.startsWith("download_")) {
                        val candidate = probe.suggestedName?.takeIf { it.isNotBlank() }
                            ?: DownloadEngine.inferFileName(cleanUrl, probe.isHls)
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
        val folder = options.customFolder?.trim()
        if (!folder.isNullOrBlank()) {
            _recentFolders.update { list -> (listOf(folder) + list).distinct().take(6) }
        }
        downloadEngine.startNewDownload(options)
        _transfersScrollTopTick.value += 1
        val msg = when {
            options.useSystemDownloadManager -> "Handed off to System Download Manager"
            !options.startImmediately -> "Added to Transfers queue"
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

    fun pauseAllDownloads() {
        downloadEngine.pauseAll()
        showToast("All active downloads paused")
    }

    fun beginRefreshLinkFlow(item: DownloadEntity) {
        if (item.pageUrl.isBlank()) {
            showToast("No source page saved for this link")
            return
        }
        _refreshTargetDownloadId.value = item.id
        openUrlInActiveOrNewTab(item.pageUrl, newTab = true)
        _activeMainTab.value = MainNavTab.BROWSER
        showToast("Play/load media on page to refresh link")
    }

    fun cancelRefreshLinkFlow() {
        _refreshTargetDownloadId.value = null
    }

    fun applyRefreshedMedia(media: DetectedMediaItem) {
        val targetId = _refreshTargetDownloadId.value ?: return
        downloadEngine.refreshUrlAndResume(targetId, media.url, media.headers)
        _refreshTargetDownloadId.value = null
        _activeMainTab.value = MainNavTab.TRANSFERS
        showToast("Link refreshed — resuming download")
    }

    // WebView registry & Tab management
    fun getOrCreateWebView(
        tab: BrowserTab,
        activityContext: Context,
        factory: (Context) -> WebView
    ): WebView {
        val existing = webViews[tab.id]
        if (existing != null) {
            (existing.context as? MutableContextWrapper)?.baseContext = activityContext
            (existing.parent as? ViewGroup)?.removeView(existing)
            return existing
        }
        val wrapped = MutableContextWrapper(activityContext)
        val created = factory(wrapped)
        webViews[tab.id] = created
        return created
    }

    fun releaseWebViewContext(tabId: String) {
        webViews[tabId]?.let { wv ->
            (wv.context as? MutableContextWrapper)?.baseContext = app.applicationContext
        }
    }

    fun markInitialUrlLoaded(tabId: String) {
        webViewLoadedInitialUrl[tabId] = true
    }

    fun hasLoadedInitialUrl(tabId: String): Boolean = webViewLoadedInitialUrl[tabId] == true

    fun getWebView(tabId: String): WebView? = webViews[tabId]

    fun getActiveTab(): BrowserTab =
        _browserTabs.value.firstOrNull { it.id == _activeBrowserTabId.value } ?: _browserTabs.value.first()

    fun addBrowserTab(url: String = "", incognito: Boolean = _incognitoMode.value) {
        val s = settings.value
        val id = "tab_${UUID.randomUUID().toString().take(6)}"
        val resolved = if (url.isNotBlank()) buildAddressOrSearchUrl(url, s) else ""
        val tab = BrowserTab(
            id = id,
            title = if (resolved.isBlank()) (if (incognito) "Incognito Tab" else "New Tab") else url,
            subtitle = if (resolved.isBlank()) (if (incognito) "Private Browsing" else "Start Page") else resolved,
            url = resolved,
            incognito = incognito || s.privateBrowsingDefault,
            desktopSite = s.desktopSiteByDefault
        )
        backExhaustedTabIds.clear()
        _browserTabs.update { it + tab }
        _activeBrowserTabId.value = id
    }

    fun switchBrowserTab(tabId: String) {
        if (_browserTabs.value.any { it.id == tabId }) {
            backExhaustedTabIds.clear()
            _activeBrowserTabId.value = tabId
        }
    }

    fun closeBrowserTab(tabId: String) {
        val closingTab = _browserTabs.value.firstOrNull { it.id == tabId }
        webViews.remove(tabId)?.let { wv ->
            if (closingTab?.incognito == true) {
                wv.clearCache(true)
                wv.clearHistory()
                wv.clearFormData()
            }
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        webViewLoadedInitialUrl.remove(tabId)
        backExhaustedTabIds.remove(tabId)
        mediaExtractor.clearForTab(tabId)

        val currentTabs = _browserTabs.value
        val (remainingIds, nextActiveId) = TabNavigationLogic.resolveTabAfterClose(
            tabIds = currentTabs.map { it.id },
            activeTabId = _activeBrowserTabId.value,
            closingTabId = tabId
        )
        if (remainingIds.isEmpty() || nextActiveId == null) {
            val fresh = BrowserTab(id = "tab_${UUID.randomUUID().toString().take(6)}", incognito = _incognitoMode.value)
            _browserTabs.value = listOf(fresh)
            _activeBrowserTabId.value = fresh.id
        } else {
            val byId = currentTabs.associateBy { it.id }
            _browserTabs.value = remainingIds.mapNotNull { byId[it] }
            _activeBrowserTabId.value = nextActiveId
        }
        if (closingTab?.incognito == true && _browserTabs.value.none { it.incognito }) {
            clearIncognitoSessionStorage()
        }
    }

    private fun clearIncognitoSessionStorage() {
        runCatching {
            CookieManager.getInstance().removeSessionCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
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
            wv.goBack()
            return true
        }

        val tabs = _browserTabs.value
        if (tabs.size <= 1) {
            if (activeTab.url.isNotBlank()) {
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
                if (t.incognito) {
                    wv.clearCache(true)
                    wv.clearHistory()
                    wv.clearFormData()
                }
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            }
            webViewLoadedInitialUrl.remove(t.id)
            mediaExtractor.clearForTab(t.id)
        }
        if (hadIncognitoClosed && !current.incognito) {
            clearIncognitoSessionStorage()
        }
        backExhaustedTabIds.clear()
        _browserTabs.value = listOf(current)
    }

    fun closeAllTabs() {
        val hadIncognito = _browserTabs.value.any { it.incognito }
        _browserTabs.value.forEach { t ->
            webViews.remove(t.id)?.let { wv ->
                if (t.incognito) {
                    wv.clearCache(true)
                    wv.clearHistory()
                    wv.clearFormData()
                }
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            }
            webViewLoadedInitialUrl.remove(t.id)
            mediaExtractor.clearForTab(t.id)
        }
        if (hadIncognito) {
            clearIncognitoSessionStorage()
        }
        backExhaustedTabIds.clear()
        val fresh = BrowserTab(id = "tab_${UUID.randomUUID().toString().take(6)}", incognito = false)
        _browserTabs.value = listOf(fresh)
        _activeBrowserTabId.value = fresh.id
    }

    fun toggleIncognitoMode() {
        val next = !_incognitoMode.value
        _incognitoMode.value = next
        if (!next && _browserTabs.value.none { it.incognito }) {
            clearIncognitoSessionStorage()
        }
        showToast(if (next) "Incognito mode on" else "Incognito mode off")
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
        updateTab(active.id) {
            it.copy(url = resolved, title = input, subtitle = resolved, isLoading = true)
        }
        val wv = webViews[active.id]
        if (wv != null) {
            webViewLoadedInitialUrl[active.id] = true
            wv.loadUrl(resolved)
        }
    }

    fun refreshAddressSuggestions(query: String) {
        suggestionJob?.cancel()
        val trimmed = query.trim()
        val localMatches = buildList {
            bookmarks.value.forEach { bm ->
                if (trimmed.isBlank() || bm.title.contains(trimmed, true) || bm.url.contains(trimmed, true)) {
                    add(AddressSuggestion(text = bm.title, subtitle = bm.url, isHistoryOrBookmark = true, url = bm.url))
                }
            }
            history.value.forEach { h ->
                if (trimmed.isBlank() || h.title.contains(trimmed, true) || h.url.contains(trimmed, true)) {
                    if (none { it.url == h.url }) {
                        add(AddressSuggestion(text = h.title, subtitle = h.url, isHistoryOrBookmark = true, url = h.url))
                    }
                }
            }
        }.take(6)

        _addressSuggestions.value = localMatches
        if (trimmed.length < 2 || trimmed.contains("://")) return

        suggestionJob = viewModelScope.launch {
            delay(180L)
            val webSugs = searchSuggestionService.fetchWebSuggestions(trimmed, settings.value.searchEngine)
            val combined = buildList {
                addAll(localMatches)
                webSugs.forEach { sug ->
                    if (none { it.text.equals(sug, true) && !it.isHistoryOrBookmark }) {
                        add(AddressSuggestion(text = sug, isHistoryOrBookmark = false))
                    }
                }
            }.take(10)
            _addressSuggestions.value = combined
        }
    }

    fun clearAddressSuggestions() {
        suggestionJob?.cancel()
        _addressSuggestions.value = emptyList()
    }

    fun returnTabToStartPage(tabId: String) {
        webViews.remove(tabId)?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        webViewLoadedInitialUrl.remove(tabId)
        mediaExtractor.clearForTab(tabId)
        updateTab(tabId) {
            it.copy(
                url = "",
                title = if (it.incognito) "Incognito Tab" else "New Tab",
                subtitle = if (it.incognito) "Private Browsing" else "Start Page",
                canGoBack = false,
                canGoForward = false,
                isLoading = false,
                loadProgress = 0
            )
        }
    }

    fun updateTab(tabId: String, transform: (BrowserTab) -> BrowserTab) {
        _browserTabs.update { list -> list.map { if (it.id == tabId) transform(it) else it } }
    }

    fun recordShieldBlock(verdict: BlockVerdict) {
        _shieldsStats.update { s ->
            when (verdict) {
                BlockVerdict.BLOCK_AD -> s.copy(adsBlocked = s.adsBlocked + 1)
                BlockVerdict.BLOCK_POPUP -> s.copy(popupsBlocked = s.popupsBlocked + 1)
                BlockVerdict.BLOCK_TRACKER -> s.copy(trackersBlocked = s.trackersBlocked + 1)
                BlockVerdict.ALLOW -> s
            }
        }
    }

    // Redirect & Popup Permission handling
    fun consumeOneTimeAllowed(url: String): Boolean = oneTimeAllowedUrls.remove(url) != null

    fun isRedirectAlreadyAllowed(fromUrl: String?, toUrl: String): Boolean {
        val fromHost = adBlockEngine.extractHost(fromUrl.orEmpty())?.let(adBlockEngine::extractBaseDomain) ?: return false
        val toHost = adBlockEngine.extractHost(toUrl)?.let(adBlockEngine::extractBaseDomain) ?: return false
        return sessionAllowedRedirects[fromHost]?.contains(toHost) == true
    }

    fun requestRedirectPermission(tabId: String, targetUrl: String, isPopup: Boolean) {
        val domain = adBlockEngine.extractHost(targetUrl) ?: targetUrl.take(40)
        _pendingRedirect.value = PendingRedirectRequest(
            tabId = tabId,
            targetUrl = targetUrl,
            targetDomain = domain,
            isPopup = isPopup
        )
    }

    fun allowRedirectAlways() {
        val req = _pendingRedirect.value ?: return
        _pendingRedirect.value = null
        val tab = _browserTabs.value.firstOrNull { it.id == req.tabId }
        val fromBase = tab?.url?.let(adBlockEngine::extractHost)?.let(adBlockEngine::extractBaseDomain)
        val toBase = adBlockEngine.extractHost(req.targetUrl)?.let(adBlockEngine::extractBaseDomain)
        if (!fromBase.isNullOrBlank() && !toBase.isNullOrBlank()) {
            sessionAllowedRedirects.getOrPut(fromBase) { mutableSetOf() }.add(toBase)
        }
        oneTimeAllowedUrls[req.targetUrl] = true
        navigateAfterPermission(req)
    }

    fun allowRedirectOnce() {
        val req = _pendingRedirect.value ?: return
        _pendingRedirect.value = null
        oneTimeAllowedUrls[req.targetUrl] = true
        navigateAfterPermission(req)
    }

    fun blockPendingRedirect() {
        val req = _pendingRedirect.value ?: return
        _pendingRedirect.value = null
        _shieldsStats.update { it.copy(popupsBlocked = it.popupsBlocked + 1) }
        showToast("Blocked redirect to ${req.targetDomain}")
    }

    private fun navigateAfterPermission(req: PendingRedirectRequest) {
        if (req.isPopup) {
            addBrowserTab(req.targetUrl, _incognitoMode.value)
        } else {
            updateTab(req.tabId) { it.copy(url = req.targetUrl, subtitle = req.targetUrl, isLoading = true) }
            webViews[req.tabId]?.loadUrl(req.targetUrl)
        }
    }

    // Bookmarks & History & Credentials
    fun toggleBookmarkForTab(tab: BrowserTab) {
        if (tab.url.isBlank()) {
            showToast("Open a page first")
            return
        }
        viewModelScope.launch {
            val existing = bookmarks.value.any { it.url == tab.url }
            if (existing) {
                browserDao.deleteBookmarkByUrl(tab.url)
                showToast("Bookmark removed")
            } else {
                browserDao.insertBookmark(BookmarkEntity(title = tab.title.ifBlank { tab.url }, url = tab.url))
                showToast("Bookmark saved")
            }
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
            browserDao.insertHistory(HistoryEntity(title = title.ifBlank { url }, url = url))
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
        val encoded = android.util.Base64.encodeToString(password.toByteArray(), android.util.Base64.NO_WRAP)
        viewModelScope.launch {
            browserDao.upsertCredential(SavedCredentialEntity(host = host, username = username, encryptedPassword = encoded))
            showToast("Credential saved")
        }
    }

    fun deleteCredential(id: Long) {
        viewModelScope.launch { browserDao.deleteCredential(id) }
    }

    // In-app Player
    fun launchPlayer(
        title: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        subtitles: List<SubtitleTrack> = emptyList()
    ) {
        _playerRequest.value = PlayerLaunchRequest(
            title = title,
            url = url,
            headers = headers,
            subtitles = subtitles
        )
    }

    fun closePlayer() {
        _playerRequest.value = null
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

    fun isVaultLocked(): Boolean = settings.value.vaultPin.isNotBlank()

    fun verifyVaultPin(pin: String): Boolean = settings.value.vaultPin == pin.trim()

    fun updateVaultPin(pin: String) {
        val clean = pin.trim()
        updateSettings { it.copy(vaultPin = clean) }
        showToast(if (clean.isEmpty()) "Vault PIN removed" else "Vault PIN updated")
    }

    // Settings helper
    fun updateSettings(transform: (UdmSettings) -> UdmSettings) {
        viewModelScope.launch { settingsRepo.update(transform) }
    }

    suspend fun buildBackupJson(): String {
        val dlList = downloadDao.getAllOnce()
        val arr = JSONArray().apply {
            dlList.forEach { d ->
                put(
                    JSONObject()
                        .put("fileName", d.fileName)
                        .put("url", d.url)
                        .put("pageUrl", d.pageUrl)
                        .put("status", d.status.name)
                )
            }
        }
        return settingsRepo.exportJson(arr)
    }

    suspend fun restoreFromBackupJson(raw: String): Boolean {
        val ok = settingsRepo.importJson(raw)
        if (ok) {
            runCatching {
                val root = JSONObject(raw)
                val arr = root.optJSONArray("downloads")
                if (arr != null && settingsRepo.getCurrent().backupIncludeDownloads) {
                    val existingUrls = downloadDao.getAllOnce().map { it.url }.toSet()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val url = obj.optString("url")
                        if (url.isNotBlank() && !existingUrls.contains(url)) {
                            downloadEngine.startNewDownload(
                                url = url,
                                fileName = obj.optString("fileName"),
                                pageUrl = obj.optString("pageUrl")
                            )
                        }
                    }
                }
            }
            showToast("Backup restored")
        } else {
            showToast("Invalid backup file")
        }
        return ok
    }

    fun buildAddressOrSearchUrl(input: String, currentSettings: UdmSettings): String {
        val trimmed = input.trim()
        if (trimmed.isBlank()) return ""
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            return trimmed
        }
        val looksLikeDomain = !trimmed.contains(' ') && trimmed.contains('.') && !trimmed.endsWith('.')
        if (looksLikeDomain) {
            val scheme = if (currentSettings.tryHttpsFirst) "https://" else "http://"
            return "$scheme$trimmed"
        }
        val encoded = java.net.URLEncoder.encode(trimmed, "UTF-8")
        return when (currentSettings.searchEngine) {
            "Google" -> "https://www.google.com/search?q=$encoded"
            "Brave" -> "https://search.brave.com/search?q=$encoded"
            "Bing" -> "https://www.bing.com/search?q=$encoded"
            "DuckDuckGo" -> "https://html.duckduckgo.com/html/?q=$encoded"
            else -> {
                val custom: CustomSearchEngine? = currentSettings.customSearchEngines.firstOrNull {
                    it.name.equals(currentSettings.searchEngine, true)
                }
                if (custom != null) {
                    val tpl = if (custom.urlTemplate.startsWith("http")) custom.urlTemplate else "https://${custom.urlTemplate}"
                    if (tpl.contains("%s")) tpl.replace("%s", encoded) else "$tpl$encoded"
                } else {
                    "https://www.google.com/search?q=$encoded"
                }
            }
        }
    }

    override fun onCleared() {
        webViews.values.forEach { it.destroy() }
        webViews.clear()
        super.onCleared()
    }
}
