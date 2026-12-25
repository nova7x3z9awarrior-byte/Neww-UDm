package com.example.ui.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.browser.BrowserProtectionPolicy
import com.example.browser.NavigationInitiation
import com.example.browser.RedirectAction
import com.example.browser.RedirectNavigationContext
import com.example.browser.ShieldBlockCategory
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel
import java.io.ByteArrayInputStream

private val PROBE_EMPTY_BYTES = ByteArray(0)

internal fun createUdmWebChromeClient(
    tabId: String,
    initialTab: BrowserTab,
    wrappedContext: Context,
    viewModel: UdmViewModel,
    tapTargetState: TapTargetState,
    sharedMainHandler: Handler
): WebChromeClient = object : WebChromeClient() {

    private fun latestTab(): BrowserTab =
        viewModel.browserTabs.value.firstOrNull { it.id == tabId } ?: initialTab

    private fun latestSettings(): UdmSettings = viewModel.settings.value

    override fun onProgressChanged(view: WebView?, newProgress: Int) {
        viewModel.updateTab(tabId) {
            if (it.pageError != null) {
                it.copy(
                    loadProgress = 0,
                    isLoading = false,
                    slowLoading = false,
                    canGoBack = view?.canGoBack() ?: it.canGoBack,
                    canGoForward = view?.canGoForward() ?: it.canGoForward
                )
            } else {
                it.copy(
                    loadProgress = newProgress,
                    isLoading = newProgress < 100,
                    slowLoading = if (newProgress >= 90) false else it.slowLoading,
                    canGoBack = view?.canGoBack() ?: it.canGoBack,
                    canGoForward = view?.canGoForward() ?: it.canGoForward
                )
            }
        }
    }

    override fun onReceivedTitle(view: WebView?, title: String?) {
        if (!title.isNullOrBlank()) {
            val t = latestTab()
            if (t.pageError != null) return
            viewModel.updateTab(tabId) { it.copy(title = title) }
            val mainUrl = (view?.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() }
                ?: t.url
            if (mainUrl.isNotBlank()) {
                viewModel.mediaExtractor.onPageTitleUpdated(tabId, mainUrl, title)
                viewModel.updateHistoryTitleIfEnabled(t, mainUrl, title)
            }
        }
    }

    override fun onPermissionRequest(request: PermissionRequest?) {
        if (request == null) return
        val resources = request.resources.orEmpty()
        val protectedMedia = resources.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
        val needsCam = resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        val needsMic = resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        if (!needsCam && !needsMic) {
            if (protectedMedia.isNotEmpty()) {
                request.grant(protectedMedia.toTypedArray())
            } else {
                request.deny()
            }
            return
        }
        val origin = request.origin?.toString()?.takeIf { it.isNotBlank() } ?: latestTab().url
        val cb = latestViewTagOrNull()
        if (cb != null) {
            cb.onSitePermissionPrompt(
                PendingSitePermission.MediaCapture(
                    origin = origin,
                    request = request,
                    needsCamera = needsCam,
                    needsMic = needsMic
                )
            )
        } else {
            request.deny()
        }
    }

    override fun onGeolocationPermissionsShowPrompt(
        origin: String?,
        callback: GeolocationPermissions.Callback?
    ) {
        if (callback == null) return
        val cb = latestViewTagOrNull()
        if (cb != null && !origin.isNullOrBlank()) {
            cb.onSitePermissionPrompt(PendingSitePermission.Geolocation(origin = origin, callback = callback))
        } else {
            callback.invoke(origin, false, false)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreateWindow(
        view: WebView?,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message?
    ): Boolean {
        val t = latestTab()
        val s = latestSettings()
        val effective = viewModel.resolveSiteProtection(t)
        val baseLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        val enabledLists = BrowserProtectionPolicy.filterEnabledListsForSite(baseLists, effective)
        val hit = view?.hitTestResult
        val nativeAnchorUrl = if (hit?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
            hit.extra?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        } else null

        fun handleResolvedPopupTarget(target: String) {
            val searchUnwrapped = viewModel.adBlockEngine.unwrapSearchClickUrl(target)
            val baseTarget = searchUnwrapped ?: target
            val cleanTarget = if (!effective.allProtectionsDisabled && effective.trackerBlocking) {
                viewModel.adBlockEngine.stripTrackingParams(baseTarget, enabledLists)
            } else {
                baseTarget
            }
            if (viewModel.redirectProtectionEngine.isWithinBlockCooldown(tabId, cleanTarget)) {
                return
            }
            if (viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, cleanTarget)) {
                viewModel.addBrowserTab(cleanTarget, t.incognito)
                return
            }

            val isFromSearch = viewModel.adBlockEngine.isSearchEngineHost(t.url)
            val siteExempt = effective.allProtectionsDisabled || !effective.popupBlocking
            val age = System.currentTimeMillis() - tapTargetState.ts
            val isFreshTap = age in 0..1600L

            val unwrapped = if (!siteExempt && effective.redirectBlocking) {
                viewModel.adBlockEngine.unwrapRedirectTarget(cleanTarget, enabledLists)
            } else null
            val resolvedTarget = unwrapped ?: cleanTarget

            val decision = viewModel.redirectProtectionEngine.evaluate(
                context = RedirectNavigationContext(
                    tabId = tabId,
                    sourceUrl = t.url,
                    destinationUrl = resolvedTarget,
                    isMainFrame = true,
                    isNewWindow = true,
                    hasUserGesture = isUserGesture || isFromSearch || searchUnwrapped != null,
                    isServerRedirect = false,
                    initiationMethod = NavigationInitiation.JS_OPEN,
                    intendedTargetUrl = if (isFreshTap) tapTargetState.href.takeIf { it.isNotBlank() } else null,
                    tapType = if (isFreshTap) tapTargetState.tapType else "",
                    inSearchGrace = isFromSearch || searchUnwrapped != null || viewModel.isWithinSearchGrace(tabId)
                ),
                redirectMode = if (effective.redirectBlocking) s.redirectProtectionMode else RedirectProtectionMode.DISABLED,
                adProtectionMode = s.protectionMode,
                adBlockingEnabled = effective.adBlocking,
                siteDisabled = siteExempt,
                allowedSites = s.allowedSites,
                allowedRedirectPairs = viewModel.mergedAllowedRedirectPairs(),
                blockedRedirectPairs = viewModel.mergedBlockedRedirectPairs(),
                allowedRedirectDomains = s.allowedRedirectDomains,
                blockedRedirectDomains = s.blockedRedirectDomains,
                popupPolicy = if (effective.popupBlocking) s.popupPolicy else PopupPolicy.ALWAYS_ALLOW,
                enabledLists = enabledLists
            )
            when (decision.action) {
                RedirectAction.BLOCK -> {
                    viewModel.redirectProtectionEngine.recordBlockedCooldown(tabId, decision.resolvedUrl)
                    viewModel.recordShieldBlock(ShieldBlockCategory.POPUP, tabId, t.url, decision.resolvedUrl)
                }
                RedirectAction.CONFIRM -> {
                    viewModel.requestRedirectPermission(
                        tabId = tabId,
                        targetUrl = decision.resolvedUrl,
                        isPopup = true,
                        sourceUrl = t.url,
                        reason = decision.reason,
                        riskScore = decision.riskScore,
                        category = decision.category,
                        initiationMethod = NavigationInitiation.JS_OPEN
                    )
                }
                RedirectAction.ALLOW -> {
                    if (isFromSearch || searchUnwrapped != null) {
                        viewModel.markSearchTransitionGrace(tabId, 10_000L)
                    }
                    viewModel.addBrowserTab(decision.resolvedUrl, t.incognito)
                }
            }
        }

        if (nativeAnchorUrl != null) {
            handleResolvedPopupTarget(nativeAnchorUrl)
            return true
        }

        val transport = resultMsg?.obj as? WebView.WebViewTransport
        val age = System.currentTimeMillis() - tapTargetState.ts
        val isFromSearch = viewModel.adBlockEngine.isSearchEngineHost(t.url)
        val knownPassiveTap = !isUserGesture && !isFromSearch &&
            age in 0..1600L && tapTargetState.tapType == "passive" && !isSiteShieldExempt(viewModel, t.url, s, t)
        val allowTransportProbe = isSiteShieldExempt(viewModel, t.url, s, t) || isFromSearch || (
            !knownPassiveTap &&
                (isUserGesture || (s.protectionMode != ProtectionMode.STRICT && s.popupPolicy != PopupPolicy.ALWAYS_BLOCK))
            )
        if (transport != null && allowTransportProbe) {
            val allowProbeCookies = !t.incognito && effective.thirdPartyCookies
            val parentUa = view?.settings?.userAgentString
            val probeWebView = WebView(wrappedContext).apply {
                visibility = View.GONE
                setWillNotDraw(true)
                this.settings.javaScriptEnabled = isFromSearch || isUserGesture
                this.settings.javaScriptCanOpenWindowsAutomatically = false
                this.settings.domStorageEnabled = isFromSearch || isUserGesture
                this.settings.loadsImagesAutomatically = false
                if (!parentUa.isNullOrBlank()) {
                    this.settings.userAgentString = parentUa
                }
                runCatching {
                    android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, allowProbeCookies)
                }
            }
            var handled = false
            fun disposeProbe(pv: WebView?) {
                if (pv == null) return
                sharedMainHandler.post {
                    runCatching {
                        pv.onPause()
                        pv.stopLoading()
                        pv.loadUrl("about:blank")
                    }
                    sharedMainHandler.postDelayed({
                        runCatching {
                            (pv.parent as? ViewGroup)?.removeView(pv)
                            pv.destroy()
                        }
                    }, 180L)
                }
            }
            probeWebView.webViewClient = object : WebViewClient() {
                private fun consume(pv: WebView?, target: String?) {
                    if (handled) return
                    if (target.isNullOrBlank() || target == "about:blank") return
                    if (target.startsWith("blob:", true) || target.startsWith("data:", true)) {
                        handled = true
                        disposeProbe(pv)
                        return
                    }
                    if (!target.startsWith("http://", true) && !target.startsWith("https://", true)) return
                    handled = true
                    handleResolvedPopupTarget(target)
                    disposeProbe(pv)
                }

                override fun shouldInterceptRequest(
                    pv: WebView?,
                    req: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = req?.url?.toString().orEmpty()
                    if (req?.isForMainFrame == true &&
                        (reqUrl.startsWith("http://", true) || reqUrl.startsWith("https://", true))
                    ) {
                        pv?.post { consume(pv, reqUrl) }
                        return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(PROBE_EMPTY_BYTES))
                    }
                    return if (reqUrl.startsWith("http://", true) || reqUrl.startsWith("https://", true)) {
                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(PROBE_EMPTY_BYTES))
                    } else null
                }

                override fun shouldOverrideUrlLoading(
                    pv: WebView?,
                    req: WebResourceRequest?
                ): Boolean {
                    consume(pv, req?.url?.toString())
                    return true
                }

                override fun onPageStarted(
                    pv: WebView?,
                    url: String?,
                    favicon: Bitmap?
                ) {
                    consume(pv, url)
                }

                override fun onReceivedSslError(
                    pv: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?
                ) {
                    handler?.cancel()
                    handled = true
                    disposeProbe(pv)
                }

                override fun onRenderProcessGone(
                    pv: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    handled = true
                    disposeProbe(pv)
                    return true
                }
            }
            sharedMainHandler.postDelayed({
                if (!handled) {
                    handled = true
                    disposeProbe(probeWebView)
                }
            }, 4000L)
            transport.webView = probeWebView
            resultMsg.sendToTarget()
            return true
        }

        viewModel.recordShieldBlock(ShieldBlockCategory.POPUP, tabId, t.url, null)
        return true
    }

    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        if (view != null && callback != null) {
            (latestViewTagOrNull())?.onFullscreenShow?.invoke(view, callback)
        }
    }

    private fun latestViewTagOrNull(): WebViewUiCallbacks? =
        viewModel.getWebView(tabId)?.tag as? WebViewUiCallbacks

    override fun onHideCustomView() {
        (latestViewTagOrNull())?.onFullscreenHide?.invoke()
    }

    override fun getDefaultVideoPoster(): Bitmap? {
        return BrowserMediaHelpers.defaultVideoPosterBitmap
    }
}
