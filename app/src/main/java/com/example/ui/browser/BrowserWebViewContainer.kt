package com.example.ui.browser

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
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
import androidx.webkit.WebViewFeature
import com.example.browser.AdBlockEngine
import com.example.browser.BrowserProtectionPolicy
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel
import com.example.ui.components.MainNavTab
import com.example.ui.theme.LocalUdmPalette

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
            configureUdmWebViewInstance(
                webView = WebView(wrappedContext),
                wrappedContext = wrappedContext,
                tabId = tabId,
                tab = tab,
                settings = settings,
                effectiveSite = effectiveSite,
                viewModel = viewModel,
                isDarkTheme = p.isDark,
                mainHandler = mainHandler,
                onFindMatches = onFindMatches,
                onFullscreenShow = onFullscreenShow,
                onFullscreenHide = onFullscreenHide,
                onLoadFinished = onLoadFinished,
                onLongPressTarget = onLongPressTarget,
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
                onPullRefreshTriggered = onPullRefreshTriggered
            )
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
                val ref = tab.initialReferer.trim().takeIf {
                    it.startsWith("http://", true) || it.startsWith("https://", true)
                }
                if (ref != null) {
                    webView.loadUrl(tab.url, mapOf("Referer" to ref))
                } else {
                    webView.loadUrl(tab.url)
                }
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
