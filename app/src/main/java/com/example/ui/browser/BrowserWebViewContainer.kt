package com.example.ui.browser

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.browser.AdBlockEngine
import com.example.browser.BrowserProtectionPolicy
import com.example.browser.MediaExtractorEngine
import com.example.data.preferences.UdmSettings
import com.example.download.DownloadEngine
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel
import com.example.ui.components.MainNavTab
import com.example.ui.theme.LocalUdmPalette
import org.json.JSONObject

private val EARLY_PRIVACY_AND_FIXES_JS = """
(function() {
    try {
        var u = String((window.location && window.location.href) || '');
        if (window.UDMBridge && window.UDMBridge.isPrivacyActiveForUrl && window.UDMBridge.isPrivacyActiveForUrl(u)) {
            ${AdBlockEngine.PRIVACY_SHIELD_JS}
        }
        if (window.UDMBridge && window.UDMBridge.isQuickFixesActiveForUrl && window.UDMBridge.isQuickFixesActiveForUrl(u)) {
            ${AdBlockEngine.QUICK_FIXES_JS}
        }
        if (!window.__udmSpaHooked && window.history) {
            window.__udmSpaHooked = true;
            var notifySpa = function() {
                try {
                    if (window.UDMBridge && window.UDMBridge.onSpaHistoryChanged) {
                        window.UDMBridge.onSpaHistoryChanged(String(window.location.href || ''));
                    }
                } catch (e) {}
            };
            var origPush = history.pushState;
            var origReplace = history.replaceState;
            if (typeof origPush === 'function') {
                history.pushState = function() {
                    var res = origPush.apply(this, arguments);
                    notifySpa();
                    return res;
                };
            }
            if (typeof origReplace === 'function') {
                history.replaceState = function() {
                    var res = origReplace.apply(this, arguments);
                    notifySpa();
                    return res;
                };
            }
            window.addEventListener('popstate', notifySpa);
            window.addEventListener('hashchange', notifySpa);
        }
    } catch (e) {}
})();
""".trimIndent()

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
internal fun UdmWebViewContainer(
    tab: BrowserTab,
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onFindMatches: (Int, Int) -> Unit,
    onFullscreenShow: (View, WebChromeClient.CustomViewCallback) -> Unit,
    onFullscreenHide: () -> Unit,
    onLoadFinished: () -> Unit,
    onLongPressTarget: (BrowserLongPressTarget) -> Unit,
    onScrollYChanged: (Int) -> Unit = {},
    onFindDomChanged: () -> Unit = {},
    isPullToRefreshEnabled: () -> Boolean = { false },
    onPullStateChanged: (Float, Boolean) -> Unit = { _, _ -> },
    onPullRefreshTriggered: () -> Unit = {}
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    val tabId = tab.id
    val rendererGens by viewModel.rendererGeneration.collectAsStateWithLifecycle()
    val rendererGen = rendererGens[tabId] ?: 0
    val tempAllowGrants by viewModel.tempAllowGrants.collectAsStateWithLifecycle()
    val activeTempAllow = tempAllowGrants[tabId]?.takeIf { !it.isExpired() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var pendingPermission by remember(tabId) { mutableStateOf<PendingSitePermission?>(null) }

    fun denyPendingPermission(req: PendingSitePermission?) {
        when (req) {
            is PendingSitePermission.MediaCapture -> runCatching { req.request.deny() }
            is PendingSitePermission.Geolocation -> runCatching { req.callback.invoke(req.origin, false, false) }
            null -> Unit
        }
    }

    val runtimePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val req = pendingPermission
        pendingPermission = null
        when (req) {
            is PendingSitePermission.MediaCapture -> {
                val camOk = !req.needsCamera || (results[Manifest.permission.CAMERA] == true) ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val micOk = !req.needsMic || (results[Manifest.permission.RECORD_AUDIO] == true) ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                val grantedResources = buildList {
                    if (req.needsCamera && camOk) add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    if (req.needsMic && micOk) add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                }
                if (grantedResources.isNotEmpty()) {
                    runCatching { req.request.grant(grantedResources.toTypedArray()) }
                } else {
                    runCatching { req.request.deny() }
                    viewModel.showToast("Camera/microphone permission denied")
                }
            }
            is PendingSitePermission.Geolocation -> {
                val locOk = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                runCatching { req.callback.invoke(req.origin, locOk, false) }
                if (!locOk) viewModel.showToast("Location permission denied")
            }
            null -> Unit
        }
    }

    val effectiveSite = remember(tabId, tab.url, tab.disableAdblockOnSite, settings, activeTempAllow) {
        viewModel.resolveSiteProtection(tab)
    }

    val webView = remember(tabId, rendererGen) {
        viewModel.getOrCreateWebView(tab, context) { wrappedContext ->
            val callbacks = WebViewUiCallbacks(
                onFindMatches = onFindMatches,
                onFullscreenShow = onFullscreenShow,
                onFullscreenHide = onFullscreenHide,
                onLoadFinished = onLoadFinished,
                onLongPressTarget = onLongPressTarget,
                isDarkTheme = p.isDark,
                onSitePermissionPrompt = { req ->
                    mainHandler.post {
                        denyPendingPermission(pendingPermission)
                        pendingPermission = req
                    }
                },
                onScrollYChanged = onScrollYChanged,
                onFindDomChanged = onFindDomChanged,
                isPullToRefreshEnabled = isPullToRefreshEnabled,
                onPullStateChanged = onPullStateChanged,
                onPullRefreshTriggered = onPullRefreshTriggered,
                currentMainUrl = tab.url
            )
            val tapTargetState = TapTargetState()
            val navLoopGuard = NavLoopGuard()

            WebView(wrappedContext).apply {
                tag = callbacks
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(
                    if (p.isDark) android.graphics.Color.parseColor("#0A0A0A")
                    else android.graphics.Color.WHITE
                )

                this.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    @Suppress("DEPRECATION")
                    databaseEnabled = !tab.incognito
                    mediaPlaybackRequiresUserGesture = false
                    allowFileAccess = false
                    @Suppress("DEPRECATION")
                    allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    allowUniversalAccessFromFileURLs = false
                    allowContentAccess = true
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = true
                    loadWithOverviewMode = true
                    useWideViewPort = true
                    builtInZoomControls = true
                    displayZoomControls = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    userAgentString = if (tab.desktopSite) {
                        BrowserMediaHelpers.DESKTOP_UA
                    } else {
                        BrowserMediaHelpers.getMobileUserAgent(context)
                    }
                    textZoom = settings.textSizePct
                    cacheMode = if (tab.incognito) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
                    @Suppress("DEPRECATION")
                    saveFormData = !tab.incognito
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                        WebSettingsCompat.setAlgorithmicDarkeningAllowed(this, settings.darkPages && p.isDark)
                    }
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, !tab.incognito && effectiveSite.thirdPartyCookies)

                setOnScrollChangeListener { _, _, scrollY, _, _ ->
                    (tag as? WebViewUiCallbacks)?.onScrollYChanged?.invoke(scrollY.coerceAtLeast(0))
                }

                var lastTouchCssX = -1f
                var lastTouchCssY = -1f
                val viewConfig = android.view.ViewConfiguration.get(wrappedContext)
                val density = resources.displayMetrics.density.coerceAtLeast(1f)
                val pullController = PullToRefreshController(
                    activationSlopPx = viewConfig.scaledTouchSlop * 1.6f,
                    triggerThresholdPx = 96f * density,
                    maxPullPx = 152f * density
                )
                setOnTouchListener { v, ev ->
                    val wv = v as? WebView
                    val cb = wv?.tag as? WebViewUiCallbacks
                    val scrollY = wv?.scrollY ?: 0
                    val ptrEnabled = cb?.isPullToRefreshEnabled?.invoke() == true
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            viewModel.clearPendingScrollRestore(tabId)
                            cb?.lastUserTouchTs = System.currentTimeMillis()
                            @Suppress("DEPRECATION")
                            val scale = (wv?.scale?.takeIf { it > 0.1f } ?: v.resources.displayMetrics.density).coerceAtLeast(0.5f)
                            lastTouchCssX = ev.x / scale
                            lastTouchCssY = ev.y / scale
                            pullController.onDown(ev.rawX, ev.rawY, scrollY, ptrEnabled)
                            false
                        }
                        MotionEvent.ACTION_POINTER_DOWN -> {
                            if (pullController.isEngaged) {
                                pullController.onCancel()
                                cb?.onPullStateChanged?.invoke(0f, false)
                            }
                            false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val result = pullController.onMove(
                                rawX = ev.rawX,
                                rawY = ev.rawY,
                                scrollY = scrollY,
                                pointerCount = ev.pointerCount,
                                enabled = ptrEnabled
                            )
                            if (result.justEngaged && wv != null) {
                                val cancelEv = MotionEvent.obtain(ev).apply {
                                    action = MotionEvent.ACTION_CANCEL
                                }
                                wv.onTouchEvent(cancelEv)
                                cancelEv.recycle()
                            }
                            if (result.consumed) {
                                cb?.onPullStateChanged?.invoke(result.offsetPx, result.isReady)
                                true
                            } else {
                                false
                            }
                        }
                        MotionEvent.ACTION_UP -> {
                            val wasEngaged = pullController.isEngaged
                            val shouldRefresh = pullController.onUp()
                            if (wasEngaged) {
                                cb?.onPullStateChanged?.invoke(0f, false)
                                if (shouldRefresh && ptrEnabled) {
                                    cb?.onPullRefreshTriggered?.invoke()
                                }
                                true
                            } else {
                                false
                            }
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            val wasEngaged = pullController.isEngaged
                            pullController.onCancel()
                            if (wasEngaged) {
                                cb?.onPullStateChanged?.invoke(0f, false)
                            }
                            false
                        }
                        else -> false
                    }
                }

                setOnLongClickListener { v ->
                    val wv = v as? WebView ?: return@setOnLongClickListener false
                    val hit = wv.hitTestResult
                    val cb = tag as? WebViewUiCallbacks ?: return@setOnLongClickListener false
                    val hitLink = when (hit.type) {
                        WebView.HitTestResult.SRC_ANCHOR_TYPE,
                        @Suppress("DEPRECATION") WebView.HitTestResult.ANCHOR_TYPE ->
                            hit.extra?.trim()?.takeIf(::isDownloadableHttpUrl)
                        else -> null
                    }
                    val hitImg = when (hit.type) {
                        WebView.HitTestResult.IMAGE_TYPE,
                        WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE ->
                            hit.extra?.trim()?.takeIf(::isDownloadableHttpUrl)
                        else -> null
                    }
                    val isKnownHitType = hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                        @Suppress("DEPRECATION") (hit.type == WebView.HitTestResult.ANCHOR_TYPE) ||
                        hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE ||
                        hit.type == WebView.HitTestResult.IMAGE_TYPE

                    fun dispatchMergedTarget(
                        jsLink: String? = null,
                        jsImg: String? = null,
                        jsVid: String? = null,
                        jsPoster: String? = null,
                        jsTitle: String? = null,
                        hasBlobVideo: Boolean = false
                    ) {
                        val resolvedTarget = BrowserLongPressTarget(
                            linkUrl = jsLink?.takeIf(::isDownloadableHttpUrl) ?: hitLink,
                            imageUrl = jsImg?.takeIf(::isDownloadableHttpUrl) ?: hitImg,
                            videoUrl = jsVid?.takeIf(::isDownloadableHttpUrl),
                            posterUrl = jsPoster?.takeIf(::isDownloadableHttpUrl),
                            title = jsTitle?.takeIf { it.isNotBlank() },
                            hasBlobVideo = hasBlobVideo
                        )
                        if (resolvedTarget.hasAnyTarget) {
                            wv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            cb.onLongPressTarget(resolvedTarget)
                        }
                    }

                    wv.evaluateJavascript(AdBlockEngine.buildLongPressInspectJs(lastTouchCssX, lastTouchCssY)) { rawJson ->
                        val parsed = runCatching {
                            val unquoted = if (rawJson.startsWith("\"") && rawJson.endsWith("\"")) {
                                JSONObject("{\"v\":$rawJson}").optString("v")
                            } else rawJson
                            JSONObject(unquoted)
                        }.getOrNull()
                        val jsLink = parsed?.optString("linkUrl")?.takeIf { it.isNotBlank() }
                        val jsImg = parsed?.optString("imageUrl")?.takeIf { it.isNotBlank() }
                        val jsVid = parsed?.optString("videoUrl")?.takeIf { it.isNotBlank() }
                        val jsPoster = parsed?.optString("posterUrl")?.takeIf { it.isNotBlank() }
                        val jsTitle = parsed?.optString("title")?.takeIf { it.isNotBlank() }
                        val hasBlob = parsed?.optBoolean("hasBlobVideo", false) == true

                        if (hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE && jsLink == null) {
                            val msg = mainHandler.obtainMessage().apply {
                                target = Handler(Looper.getMainLooper()) { m ->
                                    val bundle = m.data
                                    val href = bundle.getString("url")?.trim()?.takeIf(::isDownloadableHttpUrl)
                                    val src = bundle.getString("src")?.trim()?.takeIf(::isDownloadableHttpUrl)
                                    dispatchMergedTarget(href, jsImg ?: src, jsVid, jsPoster, jsTitle, hasBlob)
                                    true
                                }
                            }
                            wv.requestFocusNodeHref(msg)
                        } else {
                            dispatchMergedTarget(jsLink, jsImg, jsVid, jsPoster, jsTitle, hasBlob)
                        }
                    }
                    isKnownHitType
                }

                setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                    (tag as? WebViewUiCallbacks)?.onFindMatches?.invoke(activeMatchOrdinal, numberOfMatches)
                }

                addJavascriptInterface(
                    UdmJsBridge(
                        tabId = tabId,
                        initialTab = tab,
                        context = context.applicationContext ?: context,
                        viewModel = viewModel,
                        webView = this,
                        tapTargetState = tapTargetState
                    ),
                    "UDMBridge"
                )

                val hasDocStartScript = if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(this, AdBlockEngine.EARLY_SHIELD_JS, setOf("*"))
                        WebViewCompat.addDocumentStartJavaScript(this, BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS, setOf("*"))
                        WebViewCompat.addDocumentStartJavaScript(this, MediaExtractorEngine.MEDIA_SNIFFER_JS, setOf("*"))
                        WebViewCompat.addDocumentStartJavaScript(this, EARLY_PRIVACY_AND_FIXES_JS, setOf("*"))
                        true
                    }.getOrDefault(false)
                } else false

                webViewClient = createUdmWebViewClient(
                    tabId = tabId,
                    initialTab = tab,
                    context = context,
                    viewModel = viewModel,
                    hasDocStartScript = hasDocStartScript,
                    tapTargetState = tapTargetState,
                    navLoopGuard = navLoopGuard
                )

                webChromeClient = createUdmWebChromeClient(
                    tabId = tabId,
                    initialTab = tab,
                    wrappedContext = wrappedContext,
                    viewModel = viewModel,
                    tapTargetState = tapTargetState,
                    sharedMainHandler = mainHandler
                )

                setDownloadListener { dlUrl, userAgent, contentDisposition, mimetype, contentLength ->
                    val cleanDlUrl = dlUrl?.trim().orEmpty()
                    if (!cleanDlUrl.startsWith("http://", ignoreCase = true) &&
                        !cleanDlUrl.startsWith("https://", ignoreCase = true)
                    ) {
                        viewModel.showToast("Unsupported download link scheme")
                        return@setDownloadListener
                    }
                    val t = viewModel.browserTabs.value.firstOrNull { it.id == tabId } ?: tab
                    val cookie = runCatching { CookieManager.getInstance().getCookie(cleanDlUrl) }.getOrNull().orEmpty()
                    val headers = buildMap {
                        if (t.url.isNotBlank()) put("Referer", t.url)
                        if (cookie.isNotBlank()) put("Cookie", cookie)
                        if (!userAgent.isNullOrBlank()) put("User-Agent", userAgent)
                    }
                    val guessed = URLUtil.guessFileName(cleanDlUrl, contentDisposition, mimetype)
                    val safeName = DownloadEngine.sanitizeFileName(guessed)
                    viewModel.openDownloadPrompt(
                        url = cleanDlUrl,
                        fileName = safeName,
                        pageUrl = t.url,
                        headers = headers,
                        knownSizeBytes = contentLength
                    )
                }
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(tabId, webView, lifecycleOwner) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    if (viewModel.activeBrowserTabId.value == tabId &&
                        viewModel.activeMainTab.value == MainNavTab.BROWSER
                    ) {
                        runCatching {
                            webView.visibility = View.VISIBLE
                            webView.onResume()
                            webView.resumeTimers()
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> runCatching {
                    webView.visibility = View.GONE
                    webView.onPause()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            denyPendingPermission(pendingPermission)
            pendingPermission = null
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
                }
            }
            runCatching { webView.evaluateJavascript(AdBlockEngine.FIND_IN_PAGE_STOP_JS, null) }
            viewModel.releaseWebViewContext(tabId)
        }
    }

    LaunchedEffect(
        webView, tab.url, settings.textSizePct, settings.darkPages, tab.desktopSite, tab.incognito,
        effectiveSite.thirdPartyCookies, p.isDark, onFindMatches, onFullscreenShow, onFullscreenHide,
        onLoadFinished, onLongPressTarget, onScrollYChanged, onFindDomChanged,
        isPullToRefreshEnabled, onPullStateChanged, onPullRefreshTriggered
    ) {
        (webView.tag as? WebViewUiCallbacks)?.let { cb ->
            cb.onFindMatches = onFindMatches
            cb.onFullscreenShow = onFullscreenShow
            cb.onFullscreenHide = onFullscreenHide
            cb.onLoadFinished = onLoadFinished
            cb.onLongPressTarget = onLongPressTarget
            cb.onScrollYChanged = onScrollYChanged
            cb.onFindDomChanged = onFindDomChanged
            cb.isPullToRefreshEnabled = isPullToRefreshEnabled
            cb.onPullStateChanged = onPullStateChanged
            cb.onPullRefreshTriggered = onPullRefreshTriggered
            cb.isDarkTheme = p.isDark
            if (tab.url.isNotBlank()) {
                cb.currentMainUrl = tab.url
            }
        }
        webView.setBackgroundColor(
            if (p.isDark) android.graphics.Color.parseColor("#0A0A0A")
            else android.graphics.Color.WHITE
        )
        webView.settings.textZoom = settings.textSizePct
        val desiredUa = if (tab.desktopSite) {
            BrowserMediaHelpers.DESKTOP_UA
        } else {
            BrowserMediaHelpers.getMobileUserAgent(context)
        }
        if (webView.settings.userAgentString != desiredUa) {
            webView.settings.userAgentString = desiredUa
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, !tab.incognito && effectiveSite.thirdPartyCookies)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, settings.darkPages && p.isDark)
        }
    }

    fun resumeIfVisibleAndActive() {
        val isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val isActiveTab = viewModel.activeBrowserTabId.value == tabId &&
            viewModel.activeMainTab.value == MainNavTab.BROWSER
        if (isResumed && isActiveTab) {
            runCatching {
                webView.visibility = View.VISIBLE
                webView.onResume()
                webView.resumeTimers()
            }
        } else {
            runCatching { webView.visibility = View.GONE }
        }
    }

    fun restoreOrLoadInitialUrlIfNeeded() {
        if (tab.url.isNotBlank() && !viewModel.hasLoadedInitialUrl(tabId)) {
            viewModel.markInitialUrlLoaded(tabId)
            val savedBundle = viewModel.consumeRestoredWebViewState(tabId)
            val restoredOk = if (savedBundle != null) {
                runCatching { webView.restoreState(savedBundle) != null }.getOrDefault(false)
            } else false
            if (!restoredOk) {
                webView.loadUrl(tab.url)
            } else {
                // Chromium restored its own scroll position; drop any queued fallback scroll offset
                viewModel.clearPendingScrollRestore(tabId)
                viewModel.updateTab(tabId) {
                    it.copy(
                        isLoading = false,
                        loadProgress = 0,
                        canGoBack = webView.canGoBack(),
                        canGoForward = webView.canGoForward()
                    )
                }
            }
        }
    }

    AndroidView(
        factory = { hostCtx ->
            FrameLayout(hostCtx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                (webView.parent as? ViewGroup)?.removeView(webView)
                addView(
                    webView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                resumeIfVisibleAndActive()
                if (tab.url.isNotBlank() && !viewModel.hasLoadedInitialUrl(tabId)) {
                    post {
                        resumeIfVisibleAndActive()
                        restoreOrLoadInitialUrlIfNeeded()
                    }
                }
            }
        },
        update = { container ->
            val reattached = webView.parent !== container
            if (reattached) {
                (webView.parent as? ViewGroup)?.removeView(webView)
                container.removeAllViews()
                container.addView(
                    webView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                resumeIfVisibleAndActive()
            }
            if (tab.url.isNotBlank() && !viewModel.hasLoadedInitialUrl(tabId)) {
                container.post {
                    resumeIfVisibleAndActive()
                    restoreOrLoadInitialUrlIfNeeded()
                }
            }
        },
        onRelease = { container ->
            runCatching {
                webView.visibility = View.GONE
                webView.onPause()
            }
            container.removeAllViews()
        },
        modifier = Modifier.fillMaxSize()
    )

    val siteReq = pendingPermission
    if (siteReq != null) {
        val siteHost = BrowserProtectionPolicy.normalizeHost(siteReq.origin).ifBlank { siteReq.origin }
        val permLabel = when (siteReq) {
            is PendingSitePermission.MediaCapture -> when {
                siteReq.needsCamera && siteReq.needsMic -> "camera and microphone"
                siteReq.needsCamera -> "camera"
                else -> "microphone"
            }
            is PendingSitePermission.Geolocation -> "location"
        }
        AlertDialog(
            onDismissRequest = {
                denyPendingPermission(siteReq)
                pendingPermission = null
            },
            title = { Text("Allow $siteHost to access your $permLabel?", fontWeight = FontWeight.SemiBold) },
            text = { Text("Only allow trusted websites to access device hardware or location.") },
            confirmButton = {
                TextButton(onClick = {
                    val permsNeeded = when (siteReq) {
                        is PendingSitePermission.MediaCapture -> buildList {
                            if (siteReq.needsCamera) add(Manifest.permission.CAMERA)
                            if (siteReq.needsMic) add(Manifest.permission.RECORD_AUDIO)
                        }
                        is PendingSitePermission.Geolocation -> listOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    }
                    val missing = permsNeeded.filter {
                        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                    }
                    if (missing.isEmpty()) {
                        pendingPermission = null
                        when (siteReq) {
                            is PendingSitePermission.MediaCapture -> {
                                val res = buildList {
                                    if (siteReq.needsCamera) add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                                    if (siteReq.needsMic) add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                                }
                                runCatching { siteReq.request.grant(res.toTypedArray()) }
                            }
                            is PendingSitePermission.Geolocation -> {
                                runCatching { siteReq.callback.invoke(siteReq.origin, true, false) }
                            }
                        }
                    } else {
                        runtimePermLauncher.launch(missing.toTypedArray())
                    }
                }) {
                    Text("Allow")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    denyPendingPermission(siteReq)
                    pendingPermission = null
                }) {
                    Text("Deny")
                }
            }
        )
    }
}
