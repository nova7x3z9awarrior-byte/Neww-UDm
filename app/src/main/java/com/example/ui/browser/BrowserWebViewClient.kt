package com.example.ui.browser

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewFeature
import com.example.browser.AdBlockEngine
import com.example.browser.BlockVerdict
import com.example.browser.BrowserPageError
import com.example.browser.BrowserProtectionPolicy
import com.example.browser.MediaExtractorEngine
import com.example.browser.NavigationInitiation
import com.example.browser.RedirectAction
import com.example.browser.RedirectNavigationContext
import com.example.browser.ResourceType
import com.example.browser.ShieldBlockCategory
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.UdmSettings
import com.example.download.DownloadHelpers
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel
import java.io.ByteArrayInputStream
import java.text.DateFormat

private val EMPTY_BYTES = ByteArray(0)
private val EMPTY_JS_BYTES = "/* */".toByteArray(Charsets.UTF_8)
private val EMPTY_HTML_BYTES = "<!doctype html><html><body></body></html>".toByteArray(Charsets.UTF_8)
private val EMPTY_JSON_BYTES = "{}".toByteArray(Charsets.UTF_8)
private val EMPTY_VAST_BYTES = "<VAST version=\"3.0\"></VAST>".toByteArray(Charsets.UTF_8)
private val IMA_STUB_BYTES = """
(function(){
  window.google=window.google||{};
  var noop=function(){};
  var AdEvType={ALL_ADS_COMPLETED:'allAdsCompleted',CONTENT_RESUME_REQUESTED:'contentResumeRequested',CONTENT_PAUSE_REQUESTED:'contentPauseRequested',COMPLETE:'complete',LOADED:'loaded',STARTED:'started',SKIPPED:'skipped'};
  var ErrEvType={AD_ERROR:'adError'};
  var MgrEvType={ADS_MANAGER_LOADED:'adsManagerLoaded'};
  function FakeAdsManager(){
    this._ls={};
    this.addEventListener=function(t,fn){(this._ls[t]=this._ls[t]||[]).push(fn);};
    this.removeEventListener=noop;
    this._emit=function(t,d){var a=this._ls[t]||[];for(var i=0;i<a.length;i++){try{a[i](d||{});}catch(e){}}};
    this.init=noop;
    this.resize=noop;
    this.setVolume=noop;
    this.getVolume=function(){return 1;};
    this.getRemainingTime=function(){return 0;};
    this.destroy=noop;
    this.stop=noop;
    this.pause=noop;
    this.resume=noop;
    this.start=function(){
      var self=this;
      setTimeout(function(){
        self._emit(AdEvType.CONTENT_RESUME_REQUESTED,{});
        self._emit(AdEvType.ALL_ADS_COMPLETED,{});
        self._emit(AdEvType.COMPLETE,{});
      },0);
    };
  }
  window.google.ima={
    settings:{setVpaidMode:noop,setLocale:noop,setDisableCustomPlaybackForIOS10Plus:noop,setNumRedirects:noop,setPlayerType:noop,setPlayerVersion:noop},
    ViewMode:{NORMAL:'normal',FULLSCREEN:'fullscreen'},
    ImaSdkSettings:{VpaidMode:{DISABLED:0,ENABLED:1,INSECURE:2}},
    AdDisplayContainer:function(){this.initialize=noop;this.destroy=noop;},
    AdsRenderingSettings:function(){},
    AdsRequest:function(){},
    AdEvent:{Type:AdEvType},
    AdErrorEvent:{Type:ErrEvType},
    AdsManagerLoadedEvent:{Type:MgrEvType},
    AdsLoader:function(){
      this._ls={};
      this.getSettings=function(){return window.google.ima.settings;};
      this.addEventListener=function(t,fn){(this._ls[t]=this._ls[t]||[]).push(fn);};
      this.removeEventListener=noop;
      this.contentComplete=noop;
      this.destroy=noop;
      this.requestAds=function(){
        var ls=this._ls;
        setTimeout(function(){
          var mgr=new FakeAdsManager();
          var loaded=(ls[MgrEvType.ADS_MANAGER_LOADED]||[]);
          if(loaded.length){
            for(var i=0;i<loaded.length;i++){try{loaded[i]({getAdsManager:function(){return mgr;}});}catch(e){}}
          }else{
            var errs=ls[ErrEvType.AD_ERROR]||[];
            for(var j=0;j<errs.length;j++){try{errs[j]({getError:function(){return {getMessage:function(){return 'Ad blocked';}};}});}catch(e){}}
          }
        },0);
      };
    }
  };
})();
""".trimIndent().toByteArray(Charsets.UTF_8)

internal fun shouldAttemptHttpFallback(failingUrl: String, errorCode: Int): Boolean =
    failingUrl.startsWith("https://", ignoreCase = true) &&
        (errorCode == WebViewClient.ERROR_CONNECT || errorCode == WebViewClient.ERROR_TIMEOUT)

internal fun isMainFrameSslError(
    errorUrl: String,
    candidateMainUrls: List<String>,
    extractHost: (String) -> String?
): Boolean {
    if (errorUrl.isBlank()) return true
    val errHost = extractHost(errorUrl)
    return candidateMainUrls.any { candidate ->
        if (candidate.isBlank()) return@any false
        errorUrl.equals(candidate, ignoreCase = true) ||
            (errHost != null && errHost.equals(extractHost(candidate), ignoreCase = true))
    }
}

internal fun createUdmWebViewClient(
    tabId: String,
    initialTab: BrowserTab,
    context: Context,
    viewModel: UdmViewModel,
    hasDocStartScript: Boolean,
    tapTargetState: TapTargetState,
    navLoopGuard: NavLoopGuard
): WebViewClient = object : WebViewClient() {

    private fun latestTab(): BrowserTab =
        viewModel.browserTabs.value.firstOrNull { it.id == tabId } ?: initialTab

    private fun latestSettings(): UdmSettings = viewModel.settings.value

    private fun shouldSkipRuntimeShield(url: String, s: UdmSettings, t: BrowserTab): Boolean =
        isSiteShieldExempt(viewModel, url, s, t) ||
            viewModel.adBlockEngine.isCompatProtectedUrl(url) ||
            viewModel.adBlockEngine.isSearchEngineHost(url)

    private fun isDeviceOffline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return true
        val caps = cm.getNetworkCapabilities(network) ?: return true
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun classifyWebError(url: String, errorCode: Int, description: String): BrowserPageError {
        val offline = isDeviceOffline()
        return when {
            offline -> BrowserPageError.NoInternet(url = url, errorCode = errorCode)
            errorCode == ERROR_FAILED_SSL_HANDSHAKE -> BrowserPageError.SslCertificateError(
                url = url,
                primaryError = SslError.SSL_INVALID,
                reason = "Secure TLS/SSL handshake failed."
            )
            errorCode == ERROR_HOST_LOOKUP -> BrowserPageError.DnsFailure(url = url, errorCode = errorCode)
            errorCode == ERROR_TIMEOUT -> BrowserPageError.Timeout(url = url, errorCode = errorCode)
            errorCode == ERROR_UNSUPPORTED_SCHEME ||
                errorCode == ERROR_BAD_URL ||
                errorCode == ERROR_FILE_NOT_FOUND -> BrowserPageError.InvalidUrl(url = url, errorCode = errorCode)
            description.contains("ERR_CLEARTEXT_NOT_PERMITTED", ignoreCase = true) ||
                (description.contains("cleartext", ignoreCase = true) && description.contains("not permitted", ignoreCase = true)) ->
                BrowserPageError.ConnectionFailed(
                    url = url,
                    errorCode = errorCode,
                    detail = DownloadHelpers.CLEARTEXT_BLOCKED_MESSAGE
                )
            else -> BrowserPageError.ConnectionFailed(
                url = url,
                errorCode = errorCode,
                detail = description.takeIf { it.isNotBlank() }.orEmpty()
            )
        }
    }

    private fun mapSslErrorReason(primaryError: Int): String = when (primaryError) {
        SslError.SSL_EXPIRED -> "The site's security certificate has expired."
        SslError.SSL_NOTYETVALID -> "The site's security certificate is not yet valid."
        SslError.SSL_IDMISMATCH -> "The certificate does not match the website address."
        SslError.SSL_UNTRUSTED -> "The certificate authority that issued this certificate is not trusted."
        SslError.SSL_DATE_INVALID -> "The certificate validity dates are invalid."
        else -> "The site failed SSL/TLS certificate verification."
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        val safeUrl = url ?: return
        if (safeUrl.startsWith("chrome-error://", ignoreCase = true) || safeUrl == "about:blank") return
        val cb = view?.tag as? WebViewUiCallbacks
        cb?.currentMainUrl = safeUrl
        cb?.lastLegacyInjectedUrl = ""
        cb?.lastCosmeticInjectedKey = ""
        cb?.lastAntiAdblockCheckKey = ""
        viewModel.mediaExtractor.onPageNavigated(tabId, safeUrl)
        if (System.currentTimeMillis() - tapTargetState.ts > 1600L) {
            tapTargetState.clear()
        }
        val t = latestTab()
        val s = latestSettings()
        if (t.incognito) {
            viewModel.recordIncognitoOrigin(safeUrl)
        }
        val effective = viewModel.resolveSiteProtection(t, safeUrl)
        view?.let { wv ->
            runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(wv, !t.incognito && effective.thirdPartyCookies) }
        }
        val baseLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        val enabledLists = BrowserProtectionPolicy.filterEnabledListsForSite(baseLists, effective)
        if (viewModel.adBlockEngine.isSearchClickRedirect(safeUrl)) {
            viewModel.markSearchTransitionGrace(tabId, 10_000L)
        }
        val desktopForSite = viewModel.resolvedDesktopModeForUrl(safeUrl, s)
        if (view != null && desktopForSite != t.desktopSite) {
            val desiredUa = if (desktopForSite) {
                BrowserMediaHelpers.DESKTOP_UA
            } else {
                BrowserMediaHelpers.getMobileUserAgent(context)
            }
            if (view.settings.userAgentString != desiredUa) {
                view.settings.userAgentString = desiredUa
            }
        }
        viewModel.updateTab(tabId) {
            it.copy(
                url = safeUrl,
                subtitle = safeUrl,
                desktopSite = desktopForSite,
                isLoading = true,
                pageError = null,
                slowLoading = false,
                antiAdblockMessage = null,
                canGoBack = view?.canGoBack() ?: false,
                canGoForward = view?.canGoForward() ?: false
            )
        }
        if (!hasDocStartScript) {
            if (!shouldSkipRuntimeShield(safeUrl, s, t) && !effective.allProtectionsDisabled) {
                if (effective.adBlocking && (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) ||
                        enabledLists.contains(AdBlockEngine.LIST_EASYLIST))
                ) {
                    view?.evaluateJavascript(AdBlockEngine.EARLY_SHIELD_JS, null)
                }
                if (effective.trackerBlocking && (enabledLists.contains(AdBlockEngine.LIST_EASYPRIVACY) ||
                        enabledLists.contains(AdBlockEngine.LIST_UBLOCK_PRIVACY))
                ) {
                    view?.evaluateJavascript(AdBlockEngine.PRIVACY_SHIELD_JS, null)
                }
                if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_QUICKFIXES)) {
                    view?.evaluateJavascript(AdBlockEngine.QUICK_FIXES_JS, null)
                }
            }
            view?.evaluateJavascript(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS, null)
            view?.evaluateJavascript(MediaExtractorEngine.MEDIA_SNIFFER_JS, null)
        }
    }

    override fun onPageCommitVisible(view: WebView?, url: String?) {
        super.onPageCommitVisible(view, url)
        val cb = view?.tag as? WebViewUiCallbacks
        if (!url.isNullOrBlank() && !url.startsWith("chrome-error://", true)) {
            cb?.currentMainUrl = url
        }
        val safeUrl = url?.takeIf { !it.startsWith("chrome-error://", true) } ?: cb?.currentMainUrl ?: latestTab().url
        val t = latestTab()
        if (t.pageError != null) return
        val s = latestSettings()
        val effective = viewModel.resolveSiteProtection(t, safeUrl)
        val baseLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        val enabledLists = BrowserProtectionPolicy.filterEnabledListsForSite(baseLists, effective)
        if (!shouldSkipRuntimeShield(safeUrl, s, t) && !effective.allProtectionsDisabled && safeUrl.isNotBlank()) {
            val pageHost = viewModel.adBlockEngine.extractHost(safeUrl)
            if (effective.adBlocking && !hasDocStartScript &&
                (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) || enabledLists.contains(AdBlockEngine.LIST_EASYLIST))
            ) {
                view?.evaluateJavascript(AdBlockEngine.EARLY_SHIELD_JS, null)
            }
            val cosmeticKey = "$safeUrl|${effective.cosmeticFiltering}|${effective.isTemporarilyAllowed}"
            if (effective.cosmeticFiltering &&
                cb?.lastCosmeticInjectedKey != cosmeticKey &&
                (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) ||
                    enabledLists.contains(AdBlockEngine.LIST_EASYLIST) ||
                    enabledLists.contains(AdBlockEngine.LIST_ADGUARD_MOBILE))
            ) {
                cb?.lastCosmeticInjectedKey = cosmeticKey
                view?.evaluateJavascript(
                    viewModel.adBlockEngine.buildCosmeticScript(pageHost, enabledLists, s.protectionMode),
                    null
                )
            }
        }
        if (s.darkPages && (cb?.isDarkTheme == true) &&
            !WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)
        ) {
            view.evaluateJavascript(AdBlockEngine.DARK_PAGE_CSS_JS, null)
        }
        if (!hasDocStartScript) {
            view?.evaluateJavascript(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS, null)
        }
        view?.requestLayout()
        view?.invalidate()
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        val cb = view?.tag as? WebViewUiCallbacks
        cb?.onLoadFinished?.invoke()
        val safeUrl = url ?: return
        if (safeUrl.startsWith("chrome-error://", true) || safeUrl == "about:blank") return
        val t = latestTab()
        if (t.pageError != null && (t.pageError.url.isBlank() || t.pageError.url == safeUrl)) {
            viewModel.updateTab(tabId) {
                it.copy(
                    isLoading = false,
                    loadProgress = 0,
                    slowLoading = false,
                    canGoBack = view?.canGoBack() ?: it.canGoBack,
                    canGoForward = view?.canGoForward() ?: it.canGoForward
                )
            }
            return
        }
        cb?.currentMainUrl = safeUrl
        viewModel.mediaExtractor.onPageNavigated(tabId, safeUrl)
        val pageTitle = view?.title?.takeIf { it.isNotBlank() } ?: safeUrl
        viewModel.mediaExtractor.onPageTitleUpdated(tabId, safeUrl, pageTitle)
        val s = latestSettings()
        val effective = viewModel.resolveSiteProtection(t, safeUrl)
        val baseLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        val enabledLists = BrowserProtectionPolicy.filterEnabledListsForSite(baseLists, effective)
        viewModel.updateTab(tabId) {
            it.copy(
                url = safeUrl,
                title = pageTitle,
                subtitle = safeUrl,
                isLoading = false,
                loadProgress = 100,
                slowLoading = false,
                canGoBack = view?.canGoBack() ?: false,
                canGoForward = view?.canGoForward() ?: false
            )
        }
        viewModel.recordHistoryIfEnabled(t, pageTitle, safeUrl)
        val pendingScrollY = viewModel.consumePendingScrollRestore(tabId)
        if (pendingScrollY != null && pendingScrollY > 0 && view != null) {
            applyControlledScrollRestore(view, tabId, safeUrl, pendingScrollY, viewModel, attemptsLeft = 4)
        }
        if (!viewModel.adBlockEngine.isSearchEngineHost(safeUrl) &&
            !viewModel.adBlockEngine.isSearchClickRedirect(safeUrl)
        ) {
            viewModel.clearSearchTransitionGrace(tabId)
        }

        val skipRuntimeShield = shouldSkipRuntimeShield(safeUrl, s, t) || effective.allProtectionsDisabled
        if (!skipRuntimeShield && effective.cosmeticFiltering) {
            val pageHost = viewModel.adBlockEngine.extractHost(safeUrl)
            val cosmeticKey = "$safeUrl|${effective.cosmeticFiltering}|${effective.isTemporarilyAllowed}"
            if (cb?.lastCosmeticInjectedKey == cosmeticKey) {
                view.evaluateJavascript("window.__udmSweepAdSpaces && window.__udmSweepAdSpaces();", null)
            } else if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) ||
                enabledLists.contains(AdBlockEngine.LIST_EASYLIST) ||
                enabledLists.contains(AdBlockEngine.LIST_ADGUARD_MOBILE)
            ) {
                cb?.lastCosmeticInjectedKey = cosmeticKey
                view?.evaluateJavascript(
                    viewModel.adBlockEngine.buildCosmeticScript(pageHost, enabledLists, s.protectionMode),
                    null
                )
            }
        }
        if (s.darkPages && (cb?.isDarkTheme == true) &&
            !WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)
        ) {
            view.evaluateJavascript(AdBlockEngine.DARK_PAGE_CSS_JS, null)
        }
        if (!hasDocStartScript && cb?.lastLegacyInjectedUrl != safeUrl) {
            cb?.lastLegacyInjectedUrl = safeUrl
            if (!skipRuntimeShield) {
                if (effective.adBlocking && (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) ||
                        enabledLists.contains(AdBlockEngine.LIST_EASYLIST))
                ) {
                    view?.evaluateJavascript(AdBlockEngine.EARLY_SHIELD_JS, null)
                }
                if (effective.trackerBlocking && (enabledLists.contains(AdBlockEngine.LIST_EASYPRIVACY) ||
                        enabledLists.contains(AdBlockEngine.LIST_UBLOCK_PRIVACY))
                ) {
                    view?.evaluateJavascript(AdBlockEngine.PRIVACY_SHIELD_JS, null)
                }
                if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_QUICKFIXES)) {
                    view?.evaluateJavascript(AdBlockEngine.QUICK_FIXES_JS, null)
                }
            }
            view?.evaluateJavascript(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS, null)
            view?.evaluateJavascript(MediaExtractorEngine.MEDIA_SNIFFER_JS, null)
        }
        if (!skipRuntimeShield && effective.adBlocking && !effective.isTemporarilyAllowed &&
            cb?.lastAntiAdblockCheckKey != safeUrl
        ) {
            cb?.lastAntiAdblockCheckKey = safeUrl
            view?.postDelayed({
                if (view.url == safeUrl) {
                    view.evaluateJavascript(AdBlockEngine.ANTI_ADBLOCK_DETECT_JS, null)
                }
            }, 650L)
        }
    }

    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
        val reqUrl = request?.url?.toString() ?: return null
        val t = latestTab()
        val s = latestSettings()
        val liveMainUrl = (view?.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        val refererHeader = if (!request.isForMainFrame) {
            request.requestHeaders?.entries?.firstOrNull {
                it.key.equals("Referer", ignoreCase = true)
            }?.value?.trim()?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        } else null
        val pageUrl = when {
            request.isForMainFrame -> reqUrl
            refererHeader != null -> refererHeader
            else -> liveMainUrl
        }
        val pageHost = viewModel.adBlockEngine.extractHost(pageUrl)
        val effective = viewModel.resolveSiteProtection(t, pageUrl)
        val baseLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        val enabledLists = BrowserProtectionPolicy.filterEnabledListsForSite(baseLists, effective)
        val resType = AdBlockEngine.inferResourceType(reqUrl, request.requestHeaders, request.isForMainFrame)

        if (!request.isForMainFrame) {
            val verdict = viewModel.adBlockEngine.evaluateRequest(
                requestUrl = reqUrl,
                pageHost = pageHost,
                adBlockingEnabled = effective.adBlocking || effective.trackerBlocking,
                siteDisabled = effective.allProtectionsDisabled,
                allowedSites = s.allowedSites,
                enabledLists = enabledLists,
                isMainFrame = false,
                resourceType = resType,
                protectionMode = s.protectionMode
            )
            if (verdict != BlockVerdict.ALLOW) {
                viewModel.recordShieldVerdict(verdict, tabId, pageUrl, reqUrl)
                val lowerReq = reqUrl.lowercase()
                if (lowerReq.contains("imasdk.googleapis.com") || lowerReq.contains("ima3.js")) {
                    return WebResourceResponse("application/javascript", "utf-8", ByteArrayInputStream(IMA_STUB_BYTES))
                }
                if (lowerReq.contains("/vast") || lowerReq.contains("/vmap") || lowerReq.contains("vast.xml") || lowerReq.contains("vmap.xml")) {
                    return WebResourceResponse("application/xml", "utf-8", ByteArrayInputStream(EMPTY_VAST_BYTES))
                }
                val cleanPath = reqUrl.substringBefore('?').lowercase()
                val acceptHeader = request.requestHeaders?.entries
                    ?.firstOrNull { it.key.equals("Accept", true) }?.value?.lowercase().orEmpty()
                return when {
                    resType == ResourceType.SCRIPT || cleanPath.endsWith(".js") || cleanPath.endsWith(".mjs") ->
                        WebResourceResponse("application/javascript", "utf-8", ByteArrayInputStream(EMPTY_JS_BYTES))
                    resType == ResourceType.IMAGE || cleanPath.endsWith(".gif") || cleanPath.endsWith(".png") ||
                        cleanPath.endsWith(".jpg") || cleanPath.endsWith(".jpeg") || cleanPath.endsWith(".webp") ->
                        WebResourceResponse("image/gif", "utf-8", ByteArrayInputStream(BrowserMediaHelpers.TRANSPARENT_GIF_BYTES))
                    resType == ResourceType.STYLESHEET || cleanPath.endsWith(".css") ->
                        WebResourceResponse("text/css", "utf-8", ByteArrayInputStream(EMPTY_BYTES))
                    resType == ResourceType.SUBDOCUMENT ->
                        WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(EMPTY_HTML_BYTES))
                    resType == ResourceType.XHR || cleanPath.endsWith(".json") || acceptHeader.contains("application/json") ->
                        WebResourceResponse("application/json", "utf-8", ByteArrayInputStream(EMPTY_JSON_BYTES))
                    else ->
                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(EMPTY_BYTES))
                }
            }
        }

        if (isCandidateApiOrMediaRequest(reqUrl, request.requestHeaders, resType)) {
            val reqReferer = request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            val effectiveRef = reqReferer ?: pageUrl
            val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
                buildMap {
                    request.requestHeaders?.forEach { (k, v) -> put(k, v) }
                    val cookie = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull()
                    if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                },
                fallbackReferer = effectiveRef
            )
            val acceptMime = request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value?.lowercase().orEmpty()
            val hasExplicitMediaSignal = resType == ResourceType.MEDIA ||
                request.requestHeaders?.keys?.any { it.equals("Range", ignoreCase = true) } == true ||
                acceptMime.contains("video/") ||
                acceptMime.contains("audio/") ||
                acceptMime.contains("mpegurl") ||
                acceptMime.contains("dash+xml")
            val mimeHint = when {
                acceptMime.startsWith("video/") -> acceptMime.substringBefore(',').substringBefore(';').trim()
                acceptMime.startsWith("audio/") -> acceptMime.substringBefore(',').substringBefore(';').trim()
                else -> ""
            }
            viewModel.mediaExtractor.inspectNetworkRequest(
                tabId = tabId,
                url = reqUrl,
                pageUrl = pageUrl,
                headers = headers,
                searchSources = s.searchSources,
                subtitlesEnabled = s.subtitlesEnabled,
                frameUrl = reqReferer.orEmpty(),
                preferredSubtitleLang = s.subtitlesLanguage,
                resourceMimeHint = mimeHint,
                allowExtensionlessProbe = hasExplicitMediaSignal
            )
        }
        return super.shouldInterceptRequest(view, request)
    }

    override fun onLoadResource(view: WebView?, url: String?) {
        super.onLoadResource(view, url)
        val resUrl = url ?: return
        if (!resUrl.startsWith("http://", true) && !resUrl.startsWith("https://", true)) return
        if (!isMediaOrStreamUrlForCookies(resUrl)) return
        val t = latestTab()
        val s = latestSettings()
        val liveMainUrl = (view?.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        val cookie = runCatching { CookieManager.getInstance().getCookie(resUrl) }.getOrNull()
        val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
        val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
            buildMap {
                if (liveMainUrl.isNotBlank()) put("Referer", liveMainUrl)
                if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                put("User-Agent", ua)
            },
            fallbackReferer = liveMainUrl
        )
        viewModel.mediaExtractor.inspectNetworkRequest(
            tabId = tabId,
            url = resUrl,
            pageUrl = liveMainUrl,
            headers = headers,
            searchSources = s.searchSources,
            subtitlesEnabled = s.subtitlesEnabled,
            preferredSubtitleLang = s.subtitlesLanguage
        )
    }

    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        val newUrl = url ?: return
        if (isReload || (!newUrl.startsWith("http://", true) && !newUrl.startsWith("https://", true))) return
        val now = System.currentTimeMillis()
        if (navLoopGuard.lastEvaluatedMainUrl == newUrl && (now - navLoopGuard.lastEvaluatedMainTs) < 3000L) {
            return
        }
        val t = latestTab()
        val s = latestSettings()
        val prevUrl = (view?.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        if (newUrl != prevUrl) {
            val title = view?.title?.takeIf { it.isNotBlank() } ?: newUrl
            viewModel.recordHistoryIfEnabled(t, title, newUrl)
        }
        val srcHost = viewModel.adBlockEngine.extractHost(prevUrl)
        val dstHost = viewModel.adBlockEngine.extractHost(newUrl)
        val dstBase = dstHost?.let(viewModel.adBlockEngine::extractBaseDomain).orEmpty()
        val alreadyAllowed = (navLoopGuard.lastAllowedMainUrl == newUrl ||
            (dstBase.isNotBlank() && navLoopGuard.lastAllowedBase == dstBase)) &&
            (now - navLoopGuard.lastAllowedTs) < 12_000L
        val effective = viewModel.resolveSiteProtection(t, prevUrl)
        val isCrossDomainChange = srcHost != null && dstHost != null &&
            viewModel.adBlockEngine.extractBaseDomain(srcHost) != dstBase
        if (isCrossDomainChange &&
            effective.redirectBlocking &&
            !effective.allProtectionsDisabled &&
            !alreadyAllowed &&
            !viewModel.isWithinSearchGrace(tabId) &&
            !viewModel.isWithinUserHistoryNav(tabId) &&
            !viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, newUrl)
        ) {
            val baseLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
            val enabledLists = BrowserProtectionPolicy.filterEnabledListsForSite(baseLists, effective)
            val decision = viewModel.redirectProtectionEngine.evaluate(
                context = RedirectNavigationContext(
                    tabId = tabId,
                    sourceUrl = prevUrl,
                    destinationUrl = newUrl,
                    isMainFrame = true,
                    isNewWindow = false,
                    hasUserGesture = false,
                    isServerRedirect = false,
                    initiationMethod = viewModel.redirectProtectionEngine.consumeRecentJsInitiation(tabId, newUrl)
                        ?: NavigationInitiation.JS_LOCATION,
                    inSearchGrace = viewModel.isWithinSearchGrace(tabId)
                ),
                redirectMode = s.redirectProtectionMode,
                adProtectionMode = s.protectionMode,
                adBlockingEnabled = effective.adBlocking,
                siteDisabled = effective.allProtectionsDisabled,
                allowedSites = s.allowedSites,
                allowedRedirectPairs = viewModel.mergedAllowedRedirectPairs(),
                blockedRedirectPairs = viewModel.mergedBlockedRedirectPairs(),
                allowedRedirectDomains = s.allowedRedirectDomains,
                blockedRedirectDomains = s.blockedRedirectDomains,
                popupPolicy = if (effective.popupBlocking) s.popupPolicy else PopupPolicy.ALWAYS_ALLOW,
                enabledLists = enabledLists
            )
            if (decision.action == RedirectAction.BLOCK) {
                viewModel.redirectProtectionEngine.recordBlockedCooldown(tabId, decision.resolvedUrl)
                viewModel.recordShieldBlock(ShieldBlockCategory.REDIRECT, tabId, prevUrl, decision.resolvedUrl)
                if (view?.canGoBack() == true) {
                    viewModel.markUserInitiatedHistoryNav(tabId)
                    view.goBack()
                }
                return
            } else if (decision.action == RedirectAction.CONFIRM) {
                if (view?.canGoBack() == true) {
                    viewModel.markUserInitiatedHistoryNav(tabId)
                    view.goBack()
                }
                viewModel.requestRedirectPermission(
                    tabId = tabId,
                    targetUrl = decision.resolvedUrl,
                    isPopup = false,
                    sourceUrl = prevUrl,
                    reason = decision.reason,
                    riskScore = decision.riskScore,
                    category = decision.category,
                    initiationMethod = NavigationInitiation.JS_LOCATION
                )
                return
            }
        }
        (view?.tag as? WebViewUiCallbacks)?.currentMainUrl = newUrl
        viewModel.mediaExtractor.onPageNavigated(tabId, newUrl)
        viewModel.updateTab(tabId) {
            it.copy(
                url = newUrl,
                subtitle = newUrl,
                pageError = null,
                canGoBack = view?.canGoBack() ?: it.canGoBack,
                canGoForward = view?.canGoForward() ?: it.canGoForward
            )
        }
    }

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val targetUrl = request?.url?.toString() ?: return false
        val lowerTarget = targetUrl.lowercase()
        if (lowerTarget.startsWith("javascript:")) return true
        if (lowerTarget.startsWith("about:")) {
            return request.isForMainFrame
        }
        if (lowerTarget.startsWith("blob:") || lowerTarget.startsWith("data:")) {
            return false
        }
        val t = latestTab()
        val s = latestSettings()
        if (!targetUrl.startsWith("http://", true) && !targetUrl.startsWith("https://", true)) {
            val inSearchOrGesture = request.hasGesture() ||
                viewModel.isWithinSearchGrace(tabId) ||
                viewModel.adBlockEngine.isSearchEngineHost(t.url)
            if (!inSearchOrGesture) return true
            if (lowerTarget.startsWith("intent://")) {
                val parsed = runCatching { Intent.parseUri(targetUrl, Intent.URI_INTENT_SCHEME) }.getOrNull()
                if (parsed != null) {
                    parsed.addCategory(Intent.CATEGORY_BROWSABLE)
                    parsed.component = null
                    parsed.selector = null
                    val resolved = context.packageManager.resolveActivity(parsed, 0)
                    if (resolved != null) {
                        runCatching { context.startActivity(parsed) }
                        return true
                    }
                    val fallback = parsed.getStringExtra("browser_fallback_url")
                    if (!fallback.isNullOrBlank() &&
                        (fallback.startsWith("http://", true) || fallback.startsWith("https://", true))
                    ) {
                        view?.post { navLoopGuard.loadUrlOnce(view, fallback) }
                    }
                }
                return true
            }
            val scheme = runCatching { Uri.parse(targetUrl).scheme?.lowercase() }.getOrNull().orEmpty()
            if (scheme !in ALLOWED_EXTERNAL_SCHEMES) {
                return true
            }
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
            }
            return true
        }
        val effective = viewModel.resolveSiteProtection(t)
        val baseLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        val enabledLists = BrowserProtectionPolicy.filterEnabledListsForSite(baseLists, effective)

        if (!request.isForMainFrame) {
            val subVerdict = viewModel.adBlockEngine.evaluateRequest(
                requestUrl = targetUrl,
                pageHost = viewModel.adBlockEngine.extractHost(t.url),
                adBlockingEnabled = effective.adBlocking || effective.trackerBlocking,
                siteDisabled = effective.allProtectionsDisabled,
                allowedSites = s.allowedSites,
                enabledLists = enabledLists,
                isMainFrame = false,
                resourceType = ResourceType.SUBDOCUMENT,
                protectionMode = s.protectionMode
            )
            if (subVerdict != BlockVerdict.ALLOW) {
                viewModel.recordShieldVerdict(subVerdict, tabId, t.url, targetUrl)
                return true
            }
            return false
        }

        val nowMs = System.currentTimeMillis()
        navLoopGuard.lastEvaluatedMainUrl = targetUrl
        navLoopGuard.lastEvaluatedMainTs = nowMs

        if (viewModel.redirectProtectionEngine.isWithinBlockCooldown(tabId, targetUrl)) {
            tapTargetState.clear()
            return true
        }

        val isFromSearchPage = viewModel.adBlockEngine.isSearchEngineHost(t.url)
        val searchUnwrapped = viewModel.adBlockEngine.unwrapSearchClickUrl(targetUrl)
        if (searchUnwrapped != null) {
            tapTargetState.clear()
            viewModel.markSearchTransitionGrace(tabId, 10_000L)
            val cleanedSearchTarget = if (!effective.allProtectionsDisabled && effective.trackerBlocking) {
                viewModel.adBlockEngine.stripTrackingParams(searchUnwrapped, enabledLists)
            } else {
                searchUnwrapped
            }
            val decision = viewModel.redirectProtectionEngine.evaluate(
                context = RedirectNavigationContext(
                    tabId = tabId,
                    sourceUrl = t.url,
                    destinationUrl = cleanedSearchTarget,
                    isMainFrame = true,
                    isNewWindow = false,
                    hasUserGesture = true,
                    isServerRedirect = request.isRedirect,
                    initiationMethod = NavigationInitiation.LINK_CLICK,
                    intendedTargetUrl = cleanedSearchTarget,
                    tapType = "link",
                    inSearchGrace = true,
                    timestampMs = nowMs
                ),
                redirectMode = if (effective.redirectBlocking) s.redirectProtectionMode else RedirectProtectionMode.DISABLED,
                adProtectionMode = s.protectionMode,
                adBlockingEnabled = effective.adBlocking,
                siteDisabled = effective.allProtectionsDisabled,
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
                    viewModel.recordShieldBlock(ShieldBlockCategory.REDIRECT, tabId, t.url, decision.resolvedUrl)
                }
                RedirectAction.CONFIRM -> {
                    viewModel.requestRedirectPermission(
                        tabId = tabId,
                        targetUrl = decision.resolvedUrl,
                        isPopup = false,
                        sourceUrl = t.url,
                        reason = decision.reason,
                        riskScore = decision.riskScore,
                        category = decision.category,
                        initiationMethod = NavigationInitiation.LINK_CLICK
                    )
                }
                RedirectAction.ALLOW -> {
                    viewModel.redirectProtectionEngine.issueOneTimeApproval(tabId, decision.resolvedUrl)
                    navLoopGuard.lastEvaluatedMainUrl = decision.resolvedUrl
                    navLoopGuard.lastEvaluatedMainTs = nowMs
                    navLoopGuard.lastAllowedMainUrl = decision.resolvedUrl
                    navLoopGuard.lastAllowedBase = viewModel.adBlockEngine.extractHost(decision.resolvedUrl)
                        ?.let(viewModel.adBlockEngine::extractBaseDomain).orEmpty()
                    navLoopGuard.lastAllowedTs = nowMs
                    val refUrl = t.url
                    view?.post { navLoopGuard.loadUrlOnce(view, decision.resolvedUrl, refererUrl = refUrl) }
                }
            }
            return true
        }

        val cleanedUrl = if (!effective.allProtectionsDisabled && effective.trackerBlocking) {
            viewModel.adBlockEngine.stripTrackingParams(targetUrl, enabledLists)
        } else {
            targetUrl
        }

        if (viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, targetUrl, request.isRedirect, nowMs) ||
            viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, cleanedUrl, request.isRedirect, nowMs)
        ) {
            tapTargetState.clear()
            navLoopGuard.lastAllowedMainUrl = cleanedUrl
            navLoopGuard.lastAllowedBase = viewModel.adBlockEngine.extractHost(cleanedUrl)
                ?.let(viewModel.adBlockEngine::extractBaseDomain).orEmpty()
            navLoopGuard.lastAllowedTs = nowMs
            val isGetMethod = request.method.equals("GET", ignoreCase = true)
            if (isGetMethod && cleanedUrl != targetUrl && cleanedUrl != t.url) {
                viewModel.redirectProtectionEngine.issueOneTimeApproval(tabId, cleanedUrl, nowMs)
                navLoopGuard.lastEvaluatedMainUrl = cleanedUrl
                navLoopGuard.lastEvaluatedMainTs = nowMs
                val refUrl = t.url
                view?.post { navLoopGuard.loadUrlOnce(view, cleanedUrl, refererUrl = refUrl) }
                return true
            }
            return false
        }

        val tapType = tapTargetState.tapType
        val tappedHref = tapTargetState.href
        val tapAgeMs = nowMs - tapTargetState.ts
        val isFreshTap = tapAgeMs in 0..1600L
        val cleanTappedHref = if (isFreshTap && tappedHref.isNotBlank() && !effective.allProtectionsDisabled && effective.trackerBlocking) {
            viewModel.adBlockEngine.stripTrackingParams(tappedHref, enabledLists)
        } else if (isFreshTap) {
            tappedHref
        } else ""

        val siteExempt = effective.allProtectionsDisabled || !effective.redirectBlocking
        val unwrappedTarget = if (!siteExempt) {
            viewModel.adBlockEngine.unwrapRedirectTarget(cleanedUrl, enabledLists)
        } else null
        val finalCandidateUrl = unwrappedTarget ?: cleanedUrl

        val isPaidAdClick = finalCandidateUrl.lowercase().contains("/aclk?")
        if (isFromSearchPage && !isPaidAdClick) {
            viewModel.markSearchTransitionGrace(tabId, 10_000L)
        }
        val inSearchGrace = viewModel.isWithinSearchGrace(tabId)

        val jsHint = viewModel.redirectProtectionEngine.consumeRecentJsInitiation(tabId, finalCandidateUrl, nowMs)
        val initiation = when {
            jsHint != null -> jsHint
            request.isRedirect -> NavigationInitiation.HTTP_REDIRECT
            isFreshTap && tapType == "download" -> NavigationInitiation.DOWNLOAD_BUTTON
            isFreshTap && tapType == "link" -> NavigationInitiation.LINK_CLICK
            else -> NavigationInitiation.UNKNOWN
        }
        tapTargetState.clear()

        val decision = viewModel.redirectProtectionEngine.evaluate(
            context = RedirectNavigationContext(
                tabId = tabId,
                sourceUrl = t.url,
                destinationUrl = finalCandidateUrl,
                isMainFrame = true,
                isNewWindow = false,
                hasUserGesture = request.hasGesture() || isFromSearchPage || inSearchGrace,
                isServerRedirect = request.isRedirect,
                initiationMethod = initiation,
                intendedTargetUrl = cleanTappedHref.takeIf { it.isNotBlank() },
                tapType = if (isFreshTap) tapType else "",
                inSearchGrace = inSearchGrace,
                timestampMs = nowMs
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

        return when (decision.action) {
            RedirectAction.BLOCK -> {
                viewModel.redirectProtectionEngine.recordBlockedCooldown(tabId, decision.resolvedUrl)
                viewModel.recordShieldBlock(ShieldBlockCategory.REDIRECT, tabId, t.url, decision.resolvedUrl)
                true
            }
            RedirectAction.CONFIRM -> {
                viewModel.requestRedirectPermission(
                    tabId = tabId,
                    targetUrl = decision.resolvedUrl,
                    isPopup = false,
                    sourceUrl = t.url,
                    reason = decision.reason,
                    riskScore = decision.riskScore,
                    category = decision.category,
                    initiationMethod = initiation
                )
                true
            }
            RedirectAction.ALLOW -> {
                navLoopGuard.lastAllowedMainUrl = decision.resolvedUrl
                navLoopGuard.lastAllowedBase = viewModel.adBlockEngine.extractHost(decision.resolvedUrl)
                    ?.let(viewModel.adBlockEngine::extractBaseDomain).orEmpty()
                navLoopGuard.lastAllowedTs = nowMs
                val isGetMethod = request.method.equals("GET", ignoreCase = true)
                if (!siteExempt && unwrappedTarget != null && unwrappedTarget != t.url && isGetMethod) {
                    viewModel.redirectProtectionEngine.issueOneTimeApproval(tabId, decision.resolvedUrl, nowMs)
                    navLoopGuard.lastEvaluatedMainUrl = decision.resolvedUrl
                    navLoopGuard.lastEvaluatedMainTs = nowMs
                    viewModel.recordShieldBlock(ShieldBlockCategory.REDIRECT, tabId, t.url, decision.resolvedUrl)
                    val refUrl = t.url
                    view?.post { navLoopGuard.loadUrlOnce(view, decision.resolvedUrl, refererUrl = refUrl) }
                    true
                } else if (isGetMethod && decision.resolvedUrl != targetUrl && decision.resolvedUrl != t.url) {
                    viewModel.redirectProtectionEngine.issueOneTimeApproval(tabId, decision.resolvedUrl, nowMs)
                    navLoopGuard.lastEvaluatedMainUrl = decision.resolvedUrl
                    navLoopGuard.lastEvaluatedMainTs = nowMs
                    val refUrl = t.url
                    view?.post { navLoopGuard.loadUrlOnce(view, decision.resolvedUrl, refererUrl = refUrl) }
                    true
                } else {
                    false
                }
            }
        }
    }

    override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: WebResourceError?
    ) {
        super.onReceivedError(view, request, error)
        if (request?.isForMainFrame != true) return
        val failingUrl = request.url?.toString().orEmpty()
        val s = latestSettings()
        val code = error?.errorCode ?: ERROR_UNKNOWN
        if (s.tryHttpsFirst &&
            shouldAttemptHttpFallback(failingUrl, code) &&
            navLoopGuard.httpFallbackTried.add(failingUrl)
        ) {
            val httpUrl = "http://" + failingUrl.removePrefix("https://")
            viewModel.showToast("HTTPS unreachable — trying HTTP")
            view?.post { view.loadUrl(httpUrl) }
            return
        }
        (view?.tag as? WebViewUiCallbacks)?.onLoadFinished?.invoke()
        val mapped = classifyWebError(
            url = failingUrl.ifBlank { latestTab().url },
            errorCode = code,
            description = error?.description?.toString().orEmpty()
        )
        viewModel.updateTab(tabId) {
            it.copy(
                isLoading = false,
                loadProgress = 0,
                slowLoading = false,
                pageError = mapped
            )
        }
    }

    override fun onReceivedSslError(
        view: WebView?,
        handler: SslErrorHandler?,
        error: SslError?
    ) {
        // STRICT SECURITY POLICY: Never bypass invalid SSL certificates automatically.
        handler?.cancel()
        val errUrl = error?.url.orEmpty()
        val cbMain = (view?.tag as? WebViewUiCallbacks)?.currentMainUrl.orEmpty()
        val recentNavUrl = if ((System.currentTimeMillis() - navLoopGuard.lastEvaluatedMainTs) <= 15_000L) {
            navLoopGuard.lastEvaluatedMainUrl
        } else {
            ""
        }
        val isMainFrameSsl = isMainFrameSslError(
            errorUrl = errUrl,
            candidateMainUrls = listOf(cbMain, latestTab().url, recentNavUrl, view?.url.orEmpty()),
            extractHost = viewModel.adBlockEngine::extractHost
        )
        if (!isMainFrameSsl) return
        val currentMain = cbMain.ifBlank { latestTab().url }.ifBlank { recentNavUrl }
        (view?.tag as? WebViewUiCallbacks)?.onLoadFinished?.invoke()
        val primary = error?.primaryError ?: SslError.SSL_INVALID
        val cert = error?.certificate
        val validUntilStr = cert?.validNotAfterDate?.let {
            runCatching { DateFormat.getDateInstance(DateFormat.MEDIUM).format(it) }.getOrNull()
        }.orEmpty()
        viewModel.updateTab(tabId) {
            it.copy(
                isLoading = false,
                loadProgress = 0,
                slowLoading = false,
                pageError = BrowserPageError.SslCertificateError(
                    url = errUrl.ifBlank { currentMain },
                    primaryError = primary,
                    reason = mapSslErrorReason(primary),
                    issuedTo = cert?.issuedTo?.cName.orEmpty(),
                    issuedBy = cert?.issuedBy?.cName.orEmpty(),
                    validUntil = validUntilStr
                )
            )
        }
    }

    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        viewModel.onWebViewRendererCrashed(tabId, didCrash = detail?.didCrash() ?: true)
        return true
    }
}

private fun applyControlledScrollRestore(
    view: WebView,
    tabId: String,
    expectedUrl: String,
    targetScrollY: Int,
    viewModel: UdmViewModel,
    attemptsLeft: Int,
    scheduledAtMs: Long = System.currentTimeMillis()
) {
    if (targetScrollY <= 0 || attemptsLeft <= 0) return
    view.postDelayed({
        val cb = view.tag as? WebViewUiCallbacks
        val curUrl = cb?.currentMainUrl.orEmpty()
        if (curUrl.isNotBlank() && curUrl != expectedUrl) return@postDelayed
        // Never overwrite scroll if the user touched or manually scrolled after restore was queued
        if ((cb?.lastUserTouchTs ?: 0L) > scheduledAtMs) return@postDelayed
        if (view.scrollY > 24 && attemptsLeft < 4) return@postDelayed
        @Suppress("DEPRECATION")
        val contentHeightPx = (view.contentHeight * view.scale).toInt()
        val maxScroll = (contentHeightPx - view.height).coerceAtLeast(0)
        if (maxScroll >= targetScrollY) {
            view.scrollTo(0, targetScrollY)
            viewModel.updateTab(tabId) { it.copy(scrollY = targetScrollY) }
        } else if (attemptsLeft > 1) {
            applyControlledScrollRestore(view, tabId, expectedUrl, targetScrollY, viewModel, attemptsLeft - 1, scheduledAtMs)
        } else if (maxScroll > 0) {
            view.scrollTo(0, maxScroll)
            viewModel.updateTab(tabId) { it.copy(scrollY = maxScroll) }
        }
    }, if (attemptsLeft == 4) 120L else 280L)
}

internal val ALLOWED_EXTERNAL_SCHEMES = setOf("mailto", "tel", "sms", "market", "geo")

