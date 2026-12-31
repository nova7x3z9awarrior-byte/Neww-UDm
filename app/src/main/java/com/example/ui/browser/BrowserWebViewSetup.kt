package com.example.ui.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.browser.AdBlockEngine
import com.example.browser.EffectiveSiteProtection
import com.example.browser.MediaExtractorEngine
import com.example.data.preferences.UdmSettings
import com.example.download.DownloadEngine
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel
import org.json.JSONObject

internal val EARLY_PRIVACY_AND_FIXES_JS = """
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
internal fun configureUdmWebViewInstance(
    webView: WebView,
    wrappedContext: MutableContextWrapper,
    tabId: String,
    tab: BrowserTab,
    settings: UdmSettings,
    effectiveSite: EffectiveSiteProtection,
    viewModel: UdmViewModel,
    isDarkTheme: Boolean,
    mainHandler: Handler,
    onFindMatches: (Int, Int) -> Unit = { _, _ -> },
    onFullscreenShow: (View, WebChromeClient.CustomViewCallback) -> Unit = { _, _ -> },
    onFullscreenHide: () -> Unit = {},
    onLoadFinished: () -> Unit = {},
    onLongPressTarget: (BrowserLongPressTarget) -> Unit = {},
    onSitePermissionPrompt: (PendingSitePermission) -> Unit = {},
    onScrollYChanged: (Int) -> Unit = {},
    onFindDomChanged: () -> Unit = {},
    isPullToRefreshEnabled: () -> Boolean = { false },
    onPullStateChanged: (Float, Boolean) -> Unit = { _, _ -> },
    onPullRefreshTriggered: () -> Unit = {}
): WebView {
    val callbacks = WebViewUiCallbacks(
        onFindMatches = onFindMatches,
        onFullscreenShow = onFullscreenShow,
        onFullscreenHide = onFullscreenHide,
        onLoadFinished = onLoadFinished,
        onLongPressTarget = onLongPressTarget,
        isDarkTheme = isDarkTheme,
        onSitePermissionPrompt = onSitePermissionPrompt,
        onScrollYChanged = onScrollYChanged,
        onFindDomChanged = onFindDomChanged,
        isPullToRefreshEnabled = isPullToRefreshEnabled,
        onPullStateChanged = onPullStateChanged,
        onPullRefreshTriggered = onPullRefreshTriggered,
        currentMainUrl = tab.url
    )
    val tapTargetState = TapTargetState()
    val navLoopGuard = NavLoopGuard()
    val appCtx = wrappedContext.applicationContext ?: wrappedContext

    return webView.apply {
        tag = callbacks
        visibility = View.VISIBLE
        setWillNotDraw(false)
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(
            if (isDarkTheme) android.graphics.Color.parseColor("#0A0A0A")
            else android.graphics.Color.WHITE
        )

        this.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadsImagesAutomatically = true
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
                BrowserMediaHelpers.getMobileUserAgent(appCtx)
            }
            textZoom = settings.textSizePct
            cacheMode = if (tab.incognito) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
            @Suppress("DEPRECATION")
            saveFormData = !tab.incognito
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(this, settings.darkPages && isDarkTheme)
            }
        }
        runCatching {
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, !tab.incognito && effectiveSite.thirdPartyCookies)
        }

        setOnScrollChangeListener { _, _, scrollY, _, _ ->
            (tag as? WebViewUiCallbacks)?.onScrollYChanged?.invoke(scrollY.coerceAtLeast(0))
        }

        var lastTouchCssX = -1f
        var lastTouchCssY = -1f
        val viewConfig = ViewConfiguration.get(wrappedContext)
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
                            cb.onPullRefreshTriggered.invoke()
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
                context = appCtx,
                viewModel = viewModel,
                webView = this,
                tapTargetState = tapTargetState
            ),
            "UDMBridge"
        )
        addJavascriptInterface(
            MaglevPageScanBridge(
                tabId = tabId,
                initialTab = tab,
                context = appCtx,
                viewModel = viewModel,
                webView = this
            ),
            com.maglev.engine.browser.PageScan.BRIDGE_NAME
        )

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            runCatching {
                WebViewCompat.addWebMessageListener(
                    this,
                    com.maglev.engine.browser.FrameScan.WORLD_OBJECT,
                    setOf("*")
                ) { _, message, sourceOrigin, isMainFrame, replyProxy ->
                    if (isMainFrame) return@addWebMessageListener
                    val data = message.data ?: return@addWebMessageListener
                    val cb = tag as? WebViewUiCallbacks ?: return@addWebMessageListener
                    val nonce = cb.currentScanNonce
                    if (nonce.isBlank()) return@addWebMessageListener
                    if (data.contains("\"ready\":true")) {
                        runCatching { replyProxy.postMessage(nonce) }
                        return@addWebMessageListener
                    }
                    if (data.contains("\"gone\":true")) return@addWebMessageListener
                    val report = com.maglev.engine.browser.FrameScan.parse(data, nonce) ?: return@addWebMessageListener
                    if (report.entries.isEmpty()) return@addWebMessageListener
                    val t = viewModel.browserTabs.value.firstOrNull { it.id == tabId } ?: tab
                    val s = viewModel.settings.value
                    val page = cb.currentMainUrl.takeIf { it.isNotBlank() } ?: t.url
                    val frameRef = sourceOrigin.toString().takeIf {
                        it.startsWith("http://", true) || it.startsWith("https://", true)
                    } ?: page
                    val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(appCtx)
                    val frameCookie = runCatching { CookieManager.getInstance().getCookie(frameRef) }.getOrNull().orEmpty()
                    for (entry in report.entries) {
                        val found = com.maglev.engine.browser.PageScan.toItem(entry, page, t.title, referer = frameRef) ?: continue
                        val itemCookie = runCatching {
                            val direct = CookieManager.getInstance().getCookie(found.url).orEmpty()
                            if (direct.isNotBlank()) direct
                            else if (com.example.network.HttpCompatibility.isSameSite(found.url, frameRef)) frameCookie
                            else ""
                        }.getOrNull().orEmpty()
                        val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
                            buildMap {
                                put("Referer", frameRef)
                                if (itemCookie.isNotBlank()) put("Cookie", itemCookie)
                                put("User-Agent", ua)
                            },
                            fallbackReferer = frameRef
                        )
                        viewModel.mediaExtractor.onMaglevFoundItem(
                            tabId = tabId,
                            found = found.copy(userAgent = ua),
                            headers = headers,
                            subtitlesEnabled = s.subtitlesEnabled,
                            preferredSubtitleLang = s.subtitlesLanguage,
                            isTopFrame = false
                        )
                    }
                }
            }
        }

        val hasDocStartScript = if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(this, AdBlockEngine.EARLY_SHIELD_JS, setOf("*"))
                WebViewCompat.addDocumentStartJavaScript(this, BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS, setOf("*"))
                WebViewCompat.addDocumentStartJavaScript(this, MediaExtractorEngine.MEDIA_SNIFFER_JS, setOf("*"))
                WebViewCompat.addDocumentStartJavaScript(this, com.maglev.engine.browser.FrameScan.SCRIPT, setOf("*"))
                WebViewCompat.addDocumentStartJavaScript(this, EARLY_PRIVACY_AND_FIXES_JS, setOf("*"))
                true
            }.getOrDefault(false)
        } else false

        webViewClient = createUdmWebViewClient(
            tabId = tabId,
            initialTab = tab,
            context = appCtx,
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
