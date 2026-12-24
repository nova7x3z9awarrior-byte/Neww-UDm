package com.example.ui.browser

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.browser.AdBlockEngine
import com.example.browser.BrowserPageError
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
    val clipboardManager = LocalClipboardManager.current
    val textToolbar = LocalTextToolbar.current
    val addressSuggestions by viewModel.addressSuggestions.collectAsStateWithLifecycle()
    val bookmarkFolders by viewModel.bookmarkFolders.collectAsStateWithLifecycle()
    val protectionStats by viewModel.protectionStats.collectAsStateWithLifecycle()
    val tempAllowGrants by viewModel.tempAllowGrants.collectAsStateWithLifecycle()
    val refreshTargetFileName by viewModel.refreshTargetFileName.collectAsStateWithLifecycle()

    var addressValue by remember(activeTab.id) { mutableStateOf(TextFieldValue(activeTab.url)) }
    var isAddressFocused by remember { mutableStateOf(false) }
    var addressFieldEverFocused by remember { mutableStateOf(false) }
    var hasTypedAddress by remember(activeTab.id) { mutableStateOf(false) }
    var userPlacedCursor by remember(activeTab.id) { mutableStateOf(false) }
    var lockFullSelection by remember(activeTab.id) { mutableStateOf(false) }
    var addressFocusedAtMs by remember(activeTab.id) { mutableLongStateOf(0L) }
    var addressBarBounds by remember { mutableStateOf(Rect.Zero) }
    var pendingShowToolbarToken by remember { mutableIntStateOf(0) }
    val addressFocusRequester = remember { FocusRequester() }

    LaunchedEffect(activeTab.id, activeTab.url, isAddressFocused) {
        if (!isAddressFocused) {
            addressValue = TextFieldValue(activeTab.url, TextRange.Zero)
        }
    }

    LaunchedEffect(isAddressFocused) {
        if (isAddressFocused) {
            addressFieldEverFocused = false
            addressFocusedAtMs = SystemClock.uptimeMillis()
            if (!hasTypedAddress) {
                val txt = activeTab.url
                lockFullSelection = txt.isNotEmpty()
                userPlacedCursor = false
                // Reversed range keeps the entire URL selected while anchoring horizontal scroll at the start.
                addressValue = TextFieldValue(txt, selection = TextRange(txt.length, 0))
            }
            runCatching { addressFocusRequester.requestFocus() }
            if (!hasTypedAddress && activeTab.url.isNotEmpty()) {
                delay(40L)
                if (isAddressFocused && !hasTypedAddress && !userPlacedCursor && lockFullSelection) {
                    val txt = addressValue.text
                    addressValue = addressValue.copy(selection = TextRange(txt.length, 0), composition = null)
                }
            }
        } else {
            addressFieldEverFocused = false
            userPlacedCursor = false
            lockFullSelection = false
            textToolbar.hide()
        }
    }

    LaunchedEffect(pendingShowToolbarToken) {
        if (pendingShowToolbarToken == 0) return@LaunchedEffect
        delay(260L)
        if (!isAddressFocused) return@LaunchedEffect
        showAddressTextToolbar(
            textToolbar = textToolbar,
            clipboardManager = clipboardManager,
            anchorBounds = addressBarBounds,
            currentTextProvider = { addressValue.text },
            onPaste = { pasted ->
                hasTypedAddress = true
                userPlacedCursor = true
                lockFullSelection = false
                addressValue = TextFieldValue(pasted, TextRange(pasted.length))
                viewModel.refreshAddressSuggestions(pasted)
            },
            onCutClear = {
                hasTypedAddress = true
                userPlacedCursor = true
                lockFullSelection = false
                addressValue = TextFieldValue("")
                viewModel.refreshAddressSuggestions("")
            },
            onSelectAll = {
                val txt = addressValue.text
                addressValue = addressValue.copy(selection = TextRange(txt.length, 0), composition = null)
            }
        )
    }

    var showTabsDrawer by remember { mutableStateOf(false) }
    var showMenuDrawer by remember { mutableStateOf(false) }
    var showFilesDialog by remember { mutableStateOf(false) }
    var filesDialogCategoryOverride by remember { mutableStateOf<String?>(null) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var showSiteShieldSheet by remember { mutableStateOf(false) }
    var showBookmarkManager by remember { mutableStateOf(false) }
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var findMatchSummary by remember { mutableStateOf("0/0") }
    var findDomRevision by remember(activeTab.id) { mutableIntStateOf(0) }
    var fullscreenCustomView by remember { mutableStateOf<View?>(null) }
    var fullscreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    var isPullRefreshing by remember { mutableStateOf(false) }
    var pullOffsetPx by remember(activeTab.id) { mutableFloatStateOf(0f) }
    var pullReady by remember(activeTab.id) { mutableStateOf(false) }
    var longPressTarget by remember { mutableStateOf<BrowserLongPressTarget?>(null) }
    var selectedHistoryMenuEntry by remember { mutableStateOf<HistoryEntity?>(null) }

    val activeTempAllowGrant = tempAllowGrants[activeTab.id]?.takeIf { !it.isExpired() }
    var tempAllowRemainingSec by remember(activeTab.id, activeTempAllowGrant) {
        mutableLongStateOf(
            activeTempAllowGrant?.let { ((it.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L) } ?: 0L
        )
    }
    LaunchedEffect(activeTab.id, activeTempAllowGrant?.expiresAtMs) {
        val g = activeTempAllowGrant
        if (g == null) {
            tempAllowRemainingSec = 0L
        } else {
            while (true) {
                val rem = ((g.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                tempAllowRemainingSec = rem
                if (rem <= 0L) break
                delay(1000L)
            }
        }
    }

    val effectiveSite = remember(activeTab.id, activeTab.url, activeTab.disableAdblockOnSite, settings, activeTempAllowGrant) {
        viewModel.resolveSiteProtection(activeTab)
    }

    val hasPage = activeTab.url.isNotBlank()

    LaunchedEffect(activeTab.id) {
        isPullRefreshing = false
        pullOffsetPx = 0f
        pullReady = false
        showFindBar = false
        findQuery = ""
        findMatchSummary = "0/0"
    }

    LaunchedEffect(activeTab.pageError) {
        if (activeTab.pageError != null) {
            isPullRefreshing = false
            pullOffsetPx = 0f
            pullReady = false
        }
    }

    LaunchedEffect(activeTab.id, showFindBar, findQuery.isNotBlank(), hasPage, activeTab.pageError) {
        val wv = viewModel.getWebView(activeTab.id)
        if (showFindBar && findQuery.isNotBlank() && hasPage && activeTab.pageError == null) {
            wv?.evaluateJavascript(AdBlockEngine.FIND_IN_PAGE_START_JS, null)
        } else {
            wv?.evaluateJavascript(AdBlockEngine.FIND_IN_PAGE_STOP_JS, null)
        }
    }

    LaunchedEffect(activeTab.id, findDomRevision) {
        if (findDomRevision > 0 && showFindBar && findQuery.isNotBlank() && hasPage && activeTab.pageError == null) {
            delay(300L)
            if (showFindBar && findQuery.isNotBlank()) {
                viewModel.getWebView(activeTab.id)?.findAllAsync(findQuery)
            }
        }
    }

    DisposableEffect(activeTab.id) {
        onDispose {
            viewModel.getWebView(activeTab.id)?.evaluateJavascript(AdBlockEngine.FIND_IN_PAGE_STOP_JS, null)
        }
    }

    LaunchedEffect(isPullRefreshing, activeTab.isLoading) {
        if (isPullRefreshing) {
            if (!activeTab.isLoading) {
                delay(600L)
                if (!activeTab.isLoading) isPullRefreshing = false
            } else {
                delay(10_000L)
                isPullRefreshing = false
            }
        }
    }

    LaunchedEffect(activeTab.id, activeTab.isLoading, activeTab.url, activeTab.loadProgress) {
        if (activeTab.url.isNotBlank() && activeTab.isLoading && activeTab.pageError == null && activeTab.loadProgress < 80) {
            delay(12_000L)
            val cur = viewModel.getActiveTab()
            if (cur.id == activeTab.id && cur.isLoading && cur.loadProgress < 85 && cur.pageError == null) {
                viewModel.updateTab(activeTab.id) { it.copy(slowLoading = true) }
            }
        } else if (!activeTab.isLoading && activeTab.slowLoading) {
            viewModel.updateTab(activeTab.id) { it.copy(slowLoading = false) }
        }
    }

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
        textToolbar.hide()
        focusManager.clearFocus()
        isAddressFocused = false
        hasTypedAddress = false
        userPlacedCursor = false
        lockFullSelection = false
        viewModel.clearAddressSuggestions()
        addressValue = TextFieldValue(activeTab.url, TextRange.Zero)
    }

    BackHandler(enabled = fullscreenCustomView != null || isAddressFocused || showTabsDrawer || showMenuDrawer || showFindBar || hasPage || activeTab.pageError != null || tabs.size > 1) {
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
                findMatchSummary = "0/0"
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
                    userPlacedCursor = false
                    lockFullSelection = activeTab.url.isNotEmpty()
                    addressFocusedAtMs = SystemClock.uptimeMillis()
                    addressValue = TextFieldValue(
                        text = activeTab.url,
                        selection = TextRange(activeTab.url.length, 0)
                    )
                    isAddressFocused = true
                },
                onLongPressAddress = {
                    hasTypedAddress = false
                    userPlacedCursor = false
                    lockFullSelection = activeTab.url.isNotEmpty()
                    addressFocusedAtMs = SystemClock.uptimeMillis()
                    addressValue = TextFieldValue(
                        text = activeTab.url,
                        selection = TextRange(activeTab.url.length, 0)
                    )
                    isAddressFocused = true
                    if (activeTab.url.isNotEmpty() || clipboardManager.hasText()) {
                        pendingShowToolbarToken++
                    }
                },
                onAddressBarBoundsChanged = { addressBarBounds = it },
                onAddressValueChange = { newVal ->
                    if (newVal.text != addressValue.text) {
                        hasTypedAddress = true
                        userPlacedCursor = true
                        lockFullSelection = false
                        textToolbar.hide()
                        viewModel.refreshAddressSuggestions(newVal.text)
                        addressValue = newVal
                        return@BrowserTopAddressBar
                    }
                    val keepWholeSelected = lockFullSelection &&
                        !hasTypedAddress &&
                        !userPlacedCursor &&
                        newVal.text.isNotEmpty()
                    if (keepWholeSelected) {
                        val withinInitialFocusWindow = (SystemClock.uptimeMillis() - addressFocusedAtMs) < 160L
                        val isPartialSelection = !newVal.selection.collapsed &&
                            newVal.selection.length < newVal.text.length
                        val isForwardFullSelection = newVal.selection.start == 0 &&
                            newVal.selection.end == newVal.text.length
                        if (isPartialSelection || withinInitialFocusWindow || isForwardFullSelection) {
                            addressValue = newVal.copy(
                                selection = TextRange(newVal.text.length, 0),
                                composition = null
                            )
                            if (isPartialSelection) {
                                pendingShowToolbarToken++
                            }
                            return@BrowserTopAddressBar
                        }
                        if (newVal.selection.collapsed) {
                            userPlacedCursor = true
                            lockFullSelection = false
                        }
                    }
                    addressValue = newVal
                },
                onAddressFocusChanged = { focused ->
                    if (focused) {
                        addressFieldEverFocused = true
                    } else if (addressFieldEverFocused && isAddressFocused) {
                        textToolbar.hide()
                        addressFieldEverFocused = false
                        isAddressFocused = false
                        hasTypedAddress = false
                        userPlacedCursor = false
                        lockFullSelection = false
                        viewModel.clearAddressSuggestions()
                        addressValue = TextFieldValue(activeTab.url, TextRange.Zero)
                    }
                },
                onClearAddress = {
                    textToolbar.hide()
                    hasTypedAddress = true
                    userPlacedCursor = true
                    lockFullSelection = false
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
                    pullOffsetPx = 0f
                    pullReady = false
                    viewModel.updateTab(activeTab.id) { it.copy(isLoading = false, loadProgress = 0) }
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
                onOpenMenu = { showMenuDrawer = true },
                hasActiveTempAllow = effectiveSite.isTemporarilyAllowed,
                hasError = activeTab.pageError != null,
                onOpenSiteShield = { showSiteShieldSheet = true }
            )

            if (refreshTargetDownloadId != null) {
                BrowserRefreshLinkBanner(
                    targetFileName = refreshTargetFileName,
                    onCancel = { viewModel.cancelRefreshLinkFlow() }
                )
            }

            TempAllowStatusBanner(
                grant = activeTempAllowGrant,
                remainingSeconds = tempAllowRemainingSec,
                onRestoreNow = { viewModel.revokeTemporaryAllow(activeTab.id) }
            )

            AntiAdblockBanner(
                message = activeTab.antiAdblockMessage,
                onAllowTemporarily = { viewModel.grantTemporaryAllow(activeTab.id, activeTab.url) },
                onDismiss = { viewModel.dismissAntiAdblockNotice(activeTab.id) }
            )

            SlowLoadingBanner(
                visible = hasPage && activeTab.isLoading && activeTab.slowLoading && activeTab.pageError == null,
                onStop = {
                    viewModel.getWebView(activeTab.id)?.stopLoading()
                    isPullRefreshing = false
                    viewModel.updateTab(activeTab.id) { it.copy(isLoading = false, slowLoading = false) }
                },
                onRetry = {
                    viewModel.markUserInitiatedHistoryNav(activeTab.id)
                    viewModel.updateTab(activeTab.id) { it.copy(slowLoading = false, pageError = null, isLoading = true, loadProgress = 10) }
                    viewModel.getWebView(activeTab.id)?.reload()
                }
            )

            BrowserFindInPageBar(
                visible = showFindBar && hasPage && activeTab.pageError == null,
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
                onRescanMatches = {
                    if (findQuery.isNotBlank()) {
                        viewModel.getWebView(activeTab.id)?.findAllAsync(findQuery)
                    }
                },
                onClose = {
                    showFindBar = false
                    findQuery = ""
                    findMatchSummary = "0/0"
                    viewModel.getWebView(activeTab.id)?.clearMatches()
                }
            )

            val showProgress = hasPage && activeTab.isLoading && activeTab.pageError == null && activeTab.loadProgress in 1..99
            val animatedProgress by animateFloatAsState(
                targetValue = (activeTab.loadProgress / 100f).coerceIn(0.04f, 0.99f),
                animationSpec = tween(durationMillis = 160),
                label = "pageLoadProgress"
            )
            if (showProgress) {
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    color = p.accent,
                    trackColor = p.surface2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                val pageError = activeTab.pageError
                if (!hasPage && pageError == null) {
                    StartPageContent(
                        startPageMode = settings.startPageMode,
                        bookmarks = bookmarks,
                        history = history,
                        onOpenUrl = { url ->
                            if (isAddressFocused) dismissAddressEdit()
                            viewModel.openUrlInActiveOrNewTab(url)
                        },
                        onDeleteBookmark = { bm -> viewModel.deleteBookmark(bm.id) },
                        onManageBookmarks = { showBookmarkManager = true },
                        onSwipeRightToTabs = { showTabsDrawer = true },
                        onTapBlank = { if (isAddressFocused) dismissAddressEdit() }
                    )
                } else {
                    val density = LocalDensity.current
                    val triggerThresholdPx = remember(density) { with(density) { 96.dp.toPx() } }
                    val restingRefreshOffsetPx = remember(density) { with(density) { 64.dp.toPx() } }
                    val hiddenOffsetPx = remember(density) { with(density) { (-52).dp.toPx() } }
                    val ptrEnabled = settings.pullToRefresh &&
                        hasPage &&
                        pageError == null &&
                        !activeTab.isLoading &&
                        !isPullRefreshing

                    val indicatorTargetY = when {
                        isPullRefreshing -> restingRefreshOffsetPx
                        pullOffsetPx > 0f -> (pullOffsetPx * 0.78f).coerceAtMost(with(density) { 104.dp.toPx() })
                        else -> hiddenOffsetPx
                    }
                    val animatedIndicatorY by animateFloatAsState(
                        targetValue = indicatorTargetY,
                        animationSpec = tween(durationMillis = if (pullOffsetPx > 0f && !isPullRefreshing) 0 else 180),
                        label = "ptrIndicatorOffset"
                    )
                    val pullFraction = (pullOffsetPx / triggerThresholdPx).coerceIn(0f, 1f)
                    val showIndicator = isPullRefreshing || pullOffsetPx > 4f || animatedIndicatorY > hiddenOffsetPx + 2f

                    Box(modifier = Modifier.fillMaxSize()) {
                        if (hasPage && pageError !is BrowserPageError.RendererCrash) {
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
                                    onLoadFinished = {
                                        isPullRefreshing = false
                                        pullOffsetPx = 0f
                                        pullReady = false
                                        if (showFindBar && findQuery.isNotBlank()) {
                                            viewModel.getWebView(activeTab.id)?.findAllAsync(findQuery)
                                        }
                                    },
                                    onLongPressTarget = { target -> longPressTarget = target },
                                    onFindDomChanged = {
                                        if (showFindBar && findQuery.isNotBlank()) {
                                            findDomRevision += 1
                                        }
                                    },
                                    isPullToRefreshEnabled = { ptrEnabled },
                                    onPullStateChanged = { offsetPx, ready ->
                                        pullOffsetPx = offsetPx
                                        pullReady = ready
                                    },
                                    onPullRefreshTriggered = {
                                        if (!isPullRefreshing && !activeTab.isLoading && hasPage && pageError == null) {
                                            pullOffsetPx = 0f
                                            pullReady = false
                                            isPullRefreshing = true
                                            viewModel.markUserInitiatedHistoryNav(activeTab.id)
                                            viewModel.updateTab(activeTab.id) {
                                                it.copy(isLoading = true, loadProgress = 10, slowLoading = false, pageError = null)
                                            }
                                            viewModel.getWebView(activeTab.id)?.reload()
                                        }
                                    }
                                )
                            }
                        }

                        if (pageError != null) {
                            BrowserPageErrorOverlay(
                                error = pageError,
                                canGoBack = activeTab.canGoBack || (viewModel.getWebView(activeTab.id)?.canGoBack() == true),
                                onRetry = {
                                    if (pageError is BrowserPageError.RendererCrash) {
                                        viewModel.retryCrashedTab(activeTab.id)
                                    } else {
                                        val targetUrl = pageError.url.ifBlank { activeTab.url }
                                        viewModel.markUserInitiatedHistoryNav(activeTab.id)
                                        viewModel.updateTab(activeTab.id) {
                                            it.copy(pageError = null, slowLoading = false, isLoading = true, loadProgress = 10)
                                        }
                                        val wv = viewModel.getWebView(activeTab.id)
                                        if (wv != null && targetUrl.isNotBlank()) {
                                            wv.loadUrl(targetUrl)
                                        } else {
                                            wv?.reload()
                                        }
                                    }
                                },
                                onGoBack = { viewModel.handleBrowserBack() },
                                onOpenStartPage = { viewModel.returnTabToStartPage(activeTab.id) }
                            )
                        }

                        if (showIndicator) {
                            Surface(
                                shape = CircleShape,
                                color = p.surface2,
                                border = BorderStroke(
                                    width = if (pullReady || isPullRefreshing) 1.5.dp else 1.dp,
                                    color = if (pullReady || isPullRefreshing) p.accent else p.borderStrong
                                ),
                                shadowElevation = 6.dp,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .offset { IntOffset(0, animatedIndicatorY.roundToInt()) }
                                    .size(40.dp)
                                    .alpha(if (isPullRefreshing) 1f else (0.35f + 0.65f * pullFraction))
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    if (isPullRefreshing) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(20.dp),
                                            color = p.accent,
                                            strokeWidth = 2.2.dp
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = if (pullReady) "Release to refresh" else "Pull to refresh",
                                            tint = if (pullReady) p.accent else p.textSecondary,
                                            modifier = Modifier
                                                .size(20.dp)
                                                .graphicsLayer {
                                                    rotationZ = pullFraction * 270f
                                                    val s = 0.85f + (0.15f * pullFraction)
                                                    scaleX = s
                                                    scaleY = s
                                                }
                                        )
                                    }
                                }
                            }
                        }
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
            onShowBookmarks = { showBookmarkManager = true },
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
                if (hasPage && activeTab.pageError == null) showFindBar = true else viewModel.showToast("Open a webpage first")
            },
            onToggleDesktopSite = {
                viewModel.toggleTabDesktopMode(activeTab.id)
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
            },
            effectiveSiteProtection = effectiveSite,
            onOpenSiteShields = { showSiteShieldSheet = true },
            bookmarks = bookmarks,
            bookmarkFolders = bookmarkFolders,
            onOpenBookmarkUrl = { url -> viewModel.openUrlInActiveOrNewTab(url) },
            onOpenBookmarkInNewTab = { url -> viewModel.addBrowserTab(url, incognito = activeTab.incognito, switchToTab = true) },
            onOpenBookmarkInBackgroundTab = { url -> viewModel.addBrowserTab(url, incognito = activeTab.incognito, switchToTab = false) },
            onOpenBookmarkInIncognitoTab = { url -> viewModel.addBrowserTab(url, incognito = true, switchToTab = true) },
            onCopyBookmarkLink = { url ->
                copyToClipboard(context, url)
                viewModel.showToast("Link copied")
            },
            onSaveBookmark = { id, title, url, folderId ->
                viewModel.saveOrUpdateBookmark(id, title, url, folderId)
            },
            onDeleteBookmark = { id -> viewModel.deleteBookmark(id) }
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

    BrowserScreenModals(
        activeTab = activeTab,
        hasPage = hasPage,
        settings = settings,
        viewModel = viewModel,
        detectedMedia = detectedMedia,
        bookmarks = bookmarks,
        bookmarkFolders = bookmarkFolders,
        history = history,
        credentials = credentials,
        effectiveSite = effectiveSite,
        protectionStats = protectionStats,
        tempAllowRemainingSec = tempAllowRemainingSec,
        refreshTargetDownloadId = refreshTargetDownloadId,
        longPressTarget = longPressTarget,
        onDismissLongPress = { longPressTarget = null },
        showFilesDialog = showFilesDialog,
        filesDialogCategoryOverride = filesDialogCategoryOverride,
        onDismissFilesDialog = { showFilesDialog = false },
        showHistoryDialog = showHistoryDialog,
        onDismissHistoryDialog = { showHistoryDialog = false },
        selectedHistoryMenuEntry = selectedHistoryMenuEntry,
        onSelectHistoryMenuEntry = { selectedHistoryMenuEntry = it },
        showPasswordDialog = showPasswordDialog,
        onDismissPasswordDialog = { showPasswordDialog = false },
        showSiteShieldSheet = showSiteShieldSheet,
        onDismissSiteShieldSheet = { showSiteShieldSheet = false },
        showBookmarkManager = showBookmarkManager,
        onDismissBookmarkManager = { showBookmarkManager = false }
    )
}
