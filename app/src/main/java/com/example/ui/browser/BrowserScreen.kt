package com.example.ui.browser

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.browser.AdBlockEngine
import com.example.browser.DetectedMediaItem
import com.example.browser.MediaCategory
import com.example.browser.MediaExtractorEngine
import com.example.data.local.BookmarkEntity
import com.example.data.local.HistoryEntity
import com.example.data.local.SavedCredentialEntity
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.ShieldsStats
import com.example.ui.UdmViewModel
import com.example.ui.components.MainNavTab
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.transfers.copyToClipboard
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(
    viewModel: UdmViewModel,
    tabs: List<BrowserTab>,
    activeTab: BrowserTab,
    incognitoMode: Boolean,
    settings: UdmSettings,
    bookmarks: List<BookmarkEntity>,
    history: List<HistoryEntity>,
    credentials: List<SavedCredentialEntity>,
    detectedMedia: List<DetectedMediaItem>,
    shields: ShieldsStats,
    refreshTargetDownloadId: String?,
    modifier: Modifier = Modifier
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val addressSuggestions by viewModel.addressSuggestions.collectAsStateWithLifecycle()

    var addressValue by remember(activeTab.id) { mutableStateOf(TextFieldValue(activeTab.url)) }
    var isAddressFocused by remember { mutableStateOf(false) }
    var addressFieldEverFocused by remember { mutableStateOf(false) }
    var hasTypedAddress by remember(activeTab.id) { mutableStateOf(false) }
    val addressFocusRequester = remember { FocusRequester() }

    LaunchedEffect(activeTab.id, activeTab.url, isAddressFocused) {
        if (!isAddressFocused) {
            addressValue = TextFieldValue(activeTab.url, TextRange.Zero)
        }
    }

    LaunchedEffect(isAddressFocused) {
        if (isAddressFocused) {
            addressFieldEverFocused = false
            if (!hasTypedAddress) {
                val txt = activeTab.url
                addressValue = TextFieldValue(txt, selection = TextRange(0, txt.length))
            }
            runCatching { addressFocusRequester.requestFocus() }
            if (!hasTypedAddress && activeTab.url.isNotEmpty()) {
                delay(40L)
                if (isAddressFocused && !hasTypedAddress) {
                    val txt = addressValue.text
                    addressValue = addressValue.copy(selection = TextRange(0, txt.length))
                }
            }
        } else {
            addressFieldEverFocused = false
        }
    }

    var showTabsDrawer by remember { mutableStateOf(false) }
    var showMenuDrawer by remember { mutableStateOf(false) }
    var showFilesDialog by remember { mutableStateOf(false) }
    var filesDialogCategoryOverride by remember { mutableStateOf<String?>(null) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var findMatchSummary by remember { mutableStateOf("0/0") }
    var fullscreenCustomView by remember { mutableStateOf<View?>(null) }
    var fullscreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    var isPullRefreshing by remember { mutableStateOf(false) }
    var longPressTarget by remember { mutableStateOf<BrowserLongPressTarget?>(null) }
    var selectedHistoryMenuEntry by remember { mutableStateOf<HistoryEntity?>(null) }

    LaunchedEffect(isPullRefreshing) {
        if (isPullRefreshing) {
            delay(8000L)
            isPullRefreshing = false
        }
    }

    val hasPage = activeTab.url.isNotBlank()
    val isBookmarked = remember(hasPage, activeTab.url, bookmarks) {
        hasPage && bookmarks.any { it.url == activeTab.url }
    }

    val currentPageKey = remember(activeTab.url) {
        MediaExtractorEngine.normalizePageKey(activeTab.url)
    }

    val visibleDetectedCount = remember(
        detectedMedia,
        currentPageKey,
        settings.hideSmallFilesInFindVideos,
        settings.minVideoFileSizeBytes,
        settings.defaultFilesCategory
    ) {
        detectedMedia.count { item ->
            val matchesPage = currentPageKey.isBlank() ||
                item.pageUrl.isBlank() ||
                MediaExtractorEngine.normalizePageKey(item.pageUrl) == currentPageKey
            if (!matchesPage) return@count false

            val passesCategory = when (settings.defaultFilesCategory) {
                "Video" -> item.category == MediaCategory.VIDEO
                "Audio" -> item.category == MediaCategory.AUDIO
                "Image" -> item.category == MediaCategory.IMAGE
                else -> item.category != MediaCategory.IMAGE || item.sizeBytes >= 50L * 1024L
            }
            if (!passesCategory) return@count false

            if (!settings.hideSmallFilesInFindVideos) true
            else if ((item.isHls || item.isDash) && item.sizeBytes <= 0L) true
            else if (item.category == MediaCategory.IMAGE) item.sizeBytes >= 50L * 1024L
            else if (item.sizeBytes <= 0L) true
            else item.sizeBytes >= settings.minVideoFileSizeBytes
        }
    }

    fun dismissAddressEdit() {
        focusManager.clearFocus()
        isAddressFocused = false
        hasTypedAddress = false
        viewModel.clearAddressSuggestions()
        addressValue = TextFieldValue(activeTab.url)
    }

    BackHandler(enabled = fullscreenCustomView != null || isAddressFocused || showTabsDrawer || showMenuDrawer || showFindBar || hasPage || tabs.size > 1) {
        when {
            fullscreenCustomView != null -> {
                fullscreenCallback?.onCustomViewHidden()
                fullscreenCustomView = null
                fullscreenCallback = null
            }
            isAddressFocused -> dismissAddressEdit()
            showTabsDrawer -> showTabsDrawer = false
            showMenuDrawer -> showMenuDrawer = false
            showFindBar -> {
                showFindBar = false
                findQuery = ""
                viewModel.getWebView(activeTab.id)?.clearMatches()
            }
            else -> viewModel.handleBrowserBack()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            BrowserTopAddressBar(
                activeTab = activeTab,
                tabsCount = tabs.size,
                hasPage = hasPage,
                isAddressFocused = isAddressFocused,
                addressValue = addressValue,
                searchEngineName = settings.searchEngine,
                isPullRefreshing = isPullRefreshing,
                visibleDetectedCount = visibleDetectedCount,
                addressFocusRequester = addressFocusRequester,
                onOpenTabs = { showTabsDrawer = true },
                onFocusAddress = {
                    hasTypedAddress = false
                    addressValue = TextFieldValue(
                        text = activeTab.url,
                        selection = TextRange(0, activeTab.url.length)
                    )
                    isAddressFocused = true
                },
                onAddressValueChange = { newVal ->
                    if (newVal.text != addressValue.text) {
                        hasTypedAddress = true
                        viewModel.refreshAddressSuggestions(newVal.text)
                    }
                    addressValue = newVal
                },
                onAddressFocusChanged = { focused ->
                    if (focused) {
                        addressFieldEverFocused = true
                    } else if (addressFieldEverFocused && isAddressFocused) {
                        addressFieldEverFocused = false
                        isAddressFocused = false
                        hasTypedAddress = false
                        viewModel.clearAddressSuggestions()
                        addressValue = TextFieldValue(activeTab.url, TextRange.Zero)
                    }
                },
                onClearAddress = {
                    hasTypedAddress = true
                    addressValue = TextFieldValue("")
                    viewModel.refreshAddressSuggestions("")
                },
                onSubmitAddress = { q ->
                    dismissAddressEdit()
                    if (q.isNotBlank()) {
                        viewModel.openUrlInActiveOrNewTab(q)
                    }
                },
                onStopLoading = {
                    viewModel.getWebView(activeTab.id)?.stopLoading()
                    isPullRefreshing = false
                    viewModel.updateTab(activeTab.id) { it.copy(isLoading = false) }
                },
                onRefreshPage = {
                    if (hasPage) {
                        viewModel.markUserInitiatedHistoryNav(activeTab.id)
                        viewModel.getWebView(activeTab.id)?.reload()
                    } else {
                        viewModel.showToast("Open a page to refresh")
                    }
                },
                onOpenFiles = {
                    filesDialogCategoryOverride = null
                    showFilesDialog = true
                },
                onOpenMenu = { showMenuDrawer = true }
            )

            if (refreshTargetDownloadId != null) {
                BrowserRefreshLinkBanner(onCancel = { viewModel.cancelRefreshLinkFlow() })
            }

            BrowserFindInPageBar(
                visible = showFindBar && hasPage,
                findQuery = findQuery,
                findMatchSummary = findMatchSummary,
                onQueryChange = { q ->
                    findQuery = q
                    val wv = viewModel.getWebView(activeTab.id)
                    if (q.isBlank()) {
                        wv?.clearMatches()
                        findMatchSummary = "0/0"
                    } else {
                        wv?.findAllAsync(q)
                    }
                },
                onPrevMatch = { viewModel.getWebView(activeTab.id)?.findNext(false) },
                onNextMatch = { viewModel.getWebView(activeTab.id)?.findNext(true) },
                onClose = {
                    showFindBar = false
                    findQuery = ""
                    viewModel.getWebView(activeTab.id)?.clearMatches()
                }
            )

            if (hasPage && activeTab.isLoading) {
                LinearProgressIndicator(
                    progress = { (activeTab.loadProgress / 100f).coerceIn(0.05f, 1f) },
                    color = p.accent,
                    trackColor = p.surface2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (!hasPage) {
                    StartPageContent(
                        startPageMode = settings.startPageMode,
                        bookmarks = bookmarks,
                        history = history,
                        onOpenUrl = { url ->
                            if (isAddressFocused) dismissAddressEdit()
                            viewModel.openUrlInActiveOrNewTab(url)
                        },
                        onDeleteBookmark = { bm -> viewModel.deleteBookmark(bm.id) },
                        onSwipeRightToTabs = { showTabsDrawer = true },
                        onTapBlank = { if (isAddressFocused) dismissAddressEdit() }
                    )
                } else {
                    val webContent: @Composable () -> Unit = {
                        key(activeTab.id) {
                            UdmWebViewContainer(
                                tab = activeTab,
                                settings = settings,
                                viewModel = viewModel,
                                onFindMatches = { activeIdx, total ->
                                    findMatchSummary = if (total > 0) "${activeIdx + 1}/$total" else "0/0"
                                },
                                onFullscreenShow = { view, cb ->
                                    val prevView = fullscreenCustomView
                                    val prevCb = fullscreenCallback
                                    if (prevView != null && prevView !== view) {
                                        runCatching { (prevView.parent as? ViewGroup)?.removeView(prevView) }
                                    }
                                    if (prevCb != null && prevCb !== cb) {
                                        runCatching { prevCb.onCustomViewHidden() }
                                    }
                                    fullscreenCustomView = view
                                    fullscreenCallback = cb
                                },
                                onFullscreenHide = {
                                    fullscreenCustomView?.let { v ->
                                        runCatching { (v.parent as? ViewGroup)?.removeView(v) }
                                    }
                                    fullscreenCustomView = null
                                    fullscreenCallback = null
                                },
                                onLoadFinished = { isPullRefreshing = false },
                                onLongPressTarget = { target -> longPressTarget = target }
                            )
                        }
                    }

                    if (settings.pullToRefresh) {
                        PullToRefreshBox(
                            isRefreshing = isPullRefreshing,
                            onRefresh = {
                                isPullRefreshing = true
                                viewModel.markUserInitiatedHistoryNav(activeTab.id)
                                viewModel.updateTab(activeTab.id) { it.copy(isLoading = true) }
                                viewModel.getWebView(activeTab.id)?.reload()
                            },
                            modifier = Modifier.fillMaxSize()
                        ) {
                            webContent()
                        }
                    } else {
                        webContent()
                    }

                    var edgeDrag by remember { mutableFloatStateOf(0f) }
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(20.dp)
                            .align(Alignment.CenterStart)
                            .pointerInput(Unit) {
                                detectHorizontalDragGestures(
                                    onDragStart = { edgeDrag = 0f },
                                    onHorizontalDrag = { _, dragAmount ->
                                        edgeDrag += dragAmount
                                        if (edgeDrag > 48f) {
                                            edgeDrag = 0f
                                            showTabsDrawer = true
                                        }
                                    }
                                )
                            }
                    )
                }

                if (isAddressFocused) {
                    BrowserAddressSuggestionsOverlay(
                        hasTypedAddress = hasTypedAddress,
                        typedText = addressValue.text,
                        searchEngineName = settings.searchEngine,
                        addressSuggestions = addressSuggestions,
                        onDismiss = { dismissAddressEdit() },
                        onOpenUrl = { target ->
                            dismissAddressEdit()
                            viewModel.openUrlInActiveOrNewTab(target)
                        },
                        onFillQuery = { filledValue ->
                            addressValue = filledValue
                            viewModel.refreshAddressSuggestions(filledValue.text)
                        }
                    )
                }
            }
        }

        BrowserTabsDrawer(
            visible = showTabsDrawer,
            tabs = tabs,
            activeTabId = activeTab.id,
            incognitoMode = incognitoMode,
            onCloseDrawer = { showTabsDrawer = false },
            onToggleIncognito = { viewModel.toggleIncognitoMode() },
            onAddTab = { viewModel.addBrowserTab() },
            onSwitchTab = { viewModel.switchBrowserTab(it) },
            onCloseTab = { viewModel.closeBrowserTab(it) },
            onCloseOtherTabs = { viewModel.closeOtherTabs() },
            onCloseAllTabs = { viewModel.closeAllTabs() }
        )

        BrowserMenuDrawer(
            visible = showMenuDrawer,
            activeTab = activeTab,
            isBookmarked = isBookmarked,
            shields = shields,
            settings = settings,
            onCloseDrawer = { showMenuDrawer = false },
            onBack = { viewModel.handleBrowserBack() },
            onForward = {
                viewModel.markUserInitiatedHistoryNav(activeTab.id)
                viewModel.getWebView(activeTab.id)?.goForward()
            },
            onRefresh = {
                viewModel.markUserInitiatedHistoryNav(activeTab.id)
                viewModel.getWebView(activeTab.id)?.reload()
                viewModel.showToast("Page refreshed")
            },
            onToggleBookmark = { viewModel.toggleBookmarkForTab(activeTab) },
            onShare = {
                val url = activeTab.url.ifBlank { "https://start.udm.app" }
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, url)
                }
                context.startActivity(Intent.createChooser(sendIntent, "Share link"))
            },
            onNewTab = { viewModel.addBrowserTab(incognito = false) },
            onNewIncognitoTab = { viewModel.addBrowserTab(incognito = true) },
            onShowBookmarks = { viewModel.returnTabToStartPage(activeTab.id) },
            onShowHistory = { showHistoryDialog = true },
            onToggleCloudflareDns = {
                val next = !settings.cloudflareDns
                viewModel.updateSettings { it.copy(cloudflareDns = next) }
                viewModel.showToast(if (next) "Cloudflare 1.1.1.1 DNS enabled" else "System DNS enabled")
            },
            onOpenPasswordManager = { showPasswordDialog = true },
            onToggleBlockAds = {
                viewModel.setProtectionMode(
                    if (settings.protectionMode == ProtectionMode.DISABLED || !settings.adBlocking) {
                        ProtectionMode.STANDARD
                    } else {
                        ProtectionMode.DISABLED
                    }
                )
            },
            onToggleBlockPopups = { viewModel.toggleBlockPopups() },
            onToggleDisableAdblockSite = {
                viewModel.toggleSiteException(activeTab.id, activeTab.url)
            },
            onOpenFilesPopup = { category ->
                filesDialogCategoryOverride = category
                showFilesDialog = true
            },
            onHideElement = {
                val wv = viewModel.getWebView(activeTab.id)
                if (wv == null || !hasPage) {
                    viewModel.showToast("Open a webpage first")
                } else {
                    wv.evaluateJavascript(AdBlockEngine.ELEMENT_HIDE_PICKER_JS) { res ->
                        if (res?.contains("on") == true) {
                            viewModel.showToast("Tap any banner/element to hide it")
                        }
                    }
                }
            },
            onFindInPage = {
                if (hasPage) showFindBar = true else viewModel.showToast("Open a webpage first")
            },
            onToggleDesktopSite = {
                val nextDesktop = !activeTab.desktopSite
                viewModel.updateTab(activeTab.id) { it.copy(desktopSite = nextDesktop) }
                viewModel.getWebView(activeTab.id)?.apply {
                    this.settings.userAgentString = if (nextDesktop) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
                    reload()
                }
                viewModel.showToast("Desktop Site ${if (nextDesktop) "on" else "off"}")
            },
            onCopyLink = {
                val url = activeTab.url.ifBlank { "https://start.udm.app" }
                copyToClipboard(context, url)
                viewModel.showToast("Link copied")
            },
            onOpenInApp = {
                if (hasPage) {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(activeTab.url)))
                    }.onFailure { viewModel.showToast("No external app found") }
                } else {
                    viewModel.showToast("No active page URL")
                }
            },
            onRememberAndExit = {
                viewModel.selectMainTab(MainNavTab.TRANSFERS)
                viewModel.showToast("Tabs remembered • Switched to Transfers")
            },
            onExitBrowser = {
                viewModel.closeAllTabs()
                viewModel.selectMainTab(MainNavTab.TRANSFERS)
                viewModel.showToast("Exited Browser")
                (context as? Activity)?.finish()
            }
        )

        LaunchedEffect(activeTab.id) {
            if (fullscreenCustomView != null || fullscreenCallback != null) {
                fullscreenCallback?.let { cb -> runCatching { cb.onCustomViewHidden() } }
                fullscreenCustomView?.let { v -> runCatching { (v.parent as? ViewGroup)?.removeView(v) } }
                fullscreenCustomView = null
                fullscreenCallback = null
            }
        }

        fullscreenCustomView?.let { customView ->
            val activity = context as? Activity
            DisposableEffect(customView, settings.autoRotateFullscreen) {
                if (settings.autoRotateFullscreen) {
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
                }
                onDispose {
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                AndroidView(
                    factory = { hostCtx ->
                        FrameLayout(hostCtx).apply {
                            (customView.parent as? ViewGroup)?.removeView(customView)
                            addView(
                                customView,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                    },
                    update = { container ->
                        if (customView.parent !== container) {
                            (customView.parent as? ViewGroup)?.removeView(customView)
                            container.removeAllViews()
                            container.addView(
                                customView,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                    },
                    onRelease = { container ->
                        container.removeAllViews()
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    longPressTarget?.let { target ->
        fun cleanActionUrl(raw: String): String {
            val unwrapped = viewModel.adBlockEngine.unwrapSearchClickUrl(raw) ?: raw
            val enabledLists = viewModel.adBlockEngine.enabledSet(settings.filterLists)
            return if (settings.adBlocking && !activeTab.disableAdblockOnSite) {
                viewModel.adBlockEngine.stripTrackingParams(unwrapped, enabledLists)
            } else {
                unwrapped
            }
        }

        BrowserLinkContextSheet(
            target = target,
            onDismiss = { longPressTarget = null },
            onOpenInNewTab = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                if (viewModel.adBlockEngine.isSearchEngineHost(activeTab.url)) {
                    viewModel.markSearchTransitionGrace(activeTab.id, 10_000L)
                }
                viewModel.addBrowserTab(resolved, incognito = activeTab.incognito, switchToTab = true)
            },
            onOpenInBackgroundTab = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                viewModel.addBrowserTab(resolved, incognito = activeTab.incognito, switchToTab = false)
            },
            onCopyLink = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                copyToClipboard(context, resolved)
                viewModel.showToast("Link copied")
            },
            onDownloadLink = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                val cookie = runCatching { CookieManager.getInstance().getCookie(resolved) }.getOrNull().orEmpty()
                val ua = if (activeTab.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
                val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
                    buildMap {
                        if (activeTab.url.isNotBlank()) put("Referer", activeTab.url)
                        if (cookie.isNotBlank()) put("Cookie", cookie)
                        put("User-Agent", ua)
                    },
                    fallbackReferer = activeTab.url
                )
                val fileName = URLUtil.guessFileName(resolved, null, null)
                viewModel.openDownloadPrompt(
                    url = resolved,
                    fileName = fileName,
                    pageUrl = activeTab.url,
                    headers = headers
                )
            },
            onShareLink = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, resolved)
                }
                runCatching {
                    context.startActivity(Intent.createChooser(sendIntent, "Share link"))
                }
            }
        )
    }

    if (showFilesDialog) {
        DetectedFilesDialog(
            detectedItems = detectedMedia,
            settings = settings,
            isRefreshLinkMode = refreshTargetDownloadId != null,
            currentPageUrl = activeTab.url,
            initialCategoryOverride = filesDialogCategoryOverride,
            onDismiss = { showFilesDialog = false },
            onDownload = { media ->
                showFilesDialog = false
                if (refreshTargetDownloadId != null) {
                    viewModel.applyRefreshedMedia(media)
                } else {
                    viewModel.openDownloadPrompt(
                        url = media.url,
                        fileName = media.name,
                        pageUrl = media.pageUrl,
                        headers = media.headers,
                        isHls = media.isHls,
                        knownSizeBytes = media.sizeBytes
                    )
                }
            }
        )
    }

    if (showHistoryDialog) {
        BrowserHistoryDialog(
            history = history,
            viewModel = viewModel,
            onDismiss = { showHistoryDialog = false },
            onLongPressEntry = { selectedHistoryMenuEntry = it }
        )
    }

    selectedHistoryMenuEntry?.let { entry ->
        BrowserHistoryItemMenuDialog(
            entry = entry,
            activeTabIncognito = activeTab.incognito,
            viewModel = viewModel,
            onDismiss = { selectedHistoryMenuEntry = null },
            onCloseHistoryModal = { showHistoryDialog = false }
        )
    }

    if (showPasswordDialog) {
        BrowserPasswordManagerDialog(
            activeTabUrl = activeTab.url,
            credentials = credentials,
            viewModel = viewModel,
            onDismiss = { showPasswordDialog = false }
        )
    }
}
