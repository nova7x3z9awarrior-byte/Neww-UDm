package com.example.ui.browser

import android.annotation.SuppressLint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.browser.AdBlockEngine
import com.example.browser.MediaExtractorEngine
import com.example.data.preferences.UdmSettings
import com.example.download.DownloadEngine
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel
import com.example.ui.components.MainNavTab
import com.example.ui.theme.LocalUdmPalette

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
    } catch (e) {}
})();
""".trimIndent()

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun UdmWebViewContainer(
    tab: BrowserTab,
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onFindMatches: (Int, Int) -> Unit,
    onFullscreenShow: (View, WebChromeClient.CustomViewCallback) -> Unit,
    onFullscreenHide: () -> Unit,
    onLoadFinished: () -> Unit,
    onLongPressTarget: (BrowserLongPressTarget) -> Unit
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    val tabId = tab.id
    val rendererGens by viewModel.rendererGeneration.collectAsStateWithLifecycle()
    val rendererGen = rendererGens[tabId] ?: 0
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val webView = remember(tabId, rendererGen) {
        viewModel.getOrCreateWebView(tab, context) { wrappedContext ->
            val callbacks = WebViewUiCallbacks(
                onFindMatches = onFindMatches,
                onFullscreenShow = onFullscreenShow,
                onFullscreenHide = onFullscreenHide,
                onLoadFinished = onLoadFinished,
                onLongPressTarget = onLongPressTarget,
                isDarkTheme = p.isDark,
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
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, !tab.incognito)

                setOnLongClickListener { v ->
                    val wv = v as? WebView ?: return@setOnLongClickListener false
                    val hit = wv.hitTestResult
                    val cb = tag as? WebViewUiCallbacks ?: return@setOnLongClickListener false
                    when (hit.type) {
                        WebView.HitTestResult.SRC_ANCHOR_TYPE,
                        @Suppress("DEPRECATION") WebView.HitTestResult.ANCHOR_TYPE -> {
                            val link = hit.extra?.trim().orEmpty()
                            if (link.startsWith("http://", true) || link.startsWith("https://", true)) {
                                wv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                cb.onLongPressTarget(BrowserLongPressTarget(linkUrl = link))
                                true
                            } else false
                        }
                        WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                            val imgSrc = hit.extra?.trim()?.takeIf {
                                it.startsWith("http://", true) || it.startsWith("https://", true)
                            }
                            wv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            val msg = mainHandler.obtainMessage().apply {
                                target = Handler(Looper.getMainLooper()) { m ->
                                    val bundle = m.data
                                    val href = bundle.getString("url")?.trim()?.takeIf {
                                        it.startsWith("http://", true) || it.startsWith("https://", true)
                                    }
                                    val src = bundle.getString("src")?.trim()?.takeIf {
                                        it.startsWith("http://", true) || it.startsWith("https://", true)
                                    } ?: imgSrc
                                    if (href != null || src != null) {
                                        cb.onLongPressTarget(BrowserLongPressTarget(linkUrl = href, imageUrl = src))
                                    }
                                    true
                                }
                            }
                            wv.requestFocusNodeHref(msg)
                            true
                        }
                        WebView.HitTestResult.IMAGE_TYPE -> {
                            val img = hit.extra?.trim().orEmpty()
                            if (img.startsWith("http://", true) || img.startsWith("https://", true)) {
                                wv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                cb.onLongPressTarget(BrowserLongPressTarget(imageUrl = img))
                                true
                            } else false
                        }
                        else -> false
                    }
                }

                setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                    (tag as? WebViewUiCallbacks)?.onFindMatches?.invoke(activeMatchOrdinal, numberOfMatches)
                }

                addJavascriptInterface(
                    UdmJsBridge(
                        tabId = tabId,
                        initialTab = tab,
                        context = context,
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
                            webView.onResume()
                            webView.resumeTimers()
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> runCatching { webView.onPause() }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { webView.onPause() }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
                }
            }
            viewModel.releaseWebViewContext(tabId)
        }
    }

    LaunchedEffect(
        webView, tab.url, settings.textSizePct, settings.darkPages, tab.desktopSite, tab.incognito,
        p.isDark, onFindMatches, onFullscreenShow, onFullscreenHide, onLoadFinished, onLongPressTarget
    ) {
        (webView.tag as? WebViewUiCallbacks)?.let { cb ->
            cb.onFindMatches = onFindMatches
            cb.onFullscreenShow = onFullscreenShow
            cb.onFullscreenHide = onFullscreenHide
            cb.onLoadFinished = onLoadFinished
            cb.onLongPressTarget = onLongPressTarget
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
        webView.settings.userAgentString = if (tab.desktopSite) {
            BrowserMediaHelpers.DESKTOP_UA
        } else {
            BrowserMediaHelpers.getMobileUserAgent(context)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, !tab.incognito)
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
                webView.onResume()
                webView.resumeTimers()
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
                webView.visibility = View.VISIBLE
                resumeIfVisibleAndActive()
                if (tab.url.isNotBlank() && !viewModel.hasLoadedInitialUrl(tabId)) {
                    viewModel.markInitialUrlLoaded(tabId)
                    post {
                        resumeIfVisibleAndActive()
                        webView.loadUrl(tab.url)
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
                webView.visibility = View.VISIBLE
                resumeIfVisibleAndActive()
            }
            if (tab.url.isNotBlank() && !viewModel.hasLoadedInitialUrl(tabId)) {
                viewModel.markInitialUrlLoaded(tabId)
                container.post {
                    resumeIfVisibleAndActive()
                    webView.loadUrl(tab.url)
                }
            }
        },
        onRelease = { container ->
            runCatching { webView.onPause() }
            container.removeAllViews()
        },
        modifier = Modifier.fillMaxSize()
    )
}
