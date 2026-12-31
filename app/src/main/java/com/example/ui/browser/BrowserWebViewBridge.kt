package com.example.ui.browser

import android.content.Context
import android.net.Uri
import android.view.View
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import com.example.browser.AdBlockEngine
import com.example.browser.BlockVerdict
import com.example.browser.BrowserProtectionPolicy
import com.example.browser.NavigationInitiation
import com.example.browser.PageMediaMetadata
import com.example.browser.RedirectAction
import com.example.browser.RedirectNavigationContext
import com.example.browser.ResourceType
import com.example.browser.ShieldBlockCategory
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel
import org.json.JSONObject

private val IGNORED_COOKIE_ASSET_EXTS = hashSetOf(
    "css", "js", "mjs", "png", "jpg", "jpeg", "webp", "gif", "svg", "woff", "woff2", "ico"
)

private val MEDIA_COOKIE_EXTS = hashSetOf(
    "m3u8", "mpd", "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "3gp", "wmv", "m2ts",
    "ogv", "mpeg", "mpg", "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav",
    "vtt", "srt", "zip", "rar", "7z", "pdf", "apk"
)

private val MEDIA_COOKIE_KEYWORDS = arrayOf(
    "videoplayback", "mime=video", "mime=audio", "/manifest", "/playlist", "/hls", "/dash",
    "/stream", "/get_video", "/get_file", "/dl/", "/media/",
    "master.txt", "index.txt", "playlist.txt", "stream.txt"
)

internal fun isMediaOrStreamUrlForCookies(url: String): Boolean {
    val lower = url.lowercase()
    val path = lower.substringBefore('?').substringBefore('#')
    val lastSlash = path.lastIndexOf('/')
    val lastDot = path.lastIndexOf('.')
    if (lastDot > lastSlash && lastDot + 1 < path.length) {
        val ext = path.substring(lastDot + 1)
        if (IGNORED_COOKIE_ASSET_EXTS.contains(ext)) return false
        if (MEDIA_COOKIE_EXTS.contains(ext)) return true
    }
    for (kw in MEDIA_COOKIE_KEYWORDS) {
        if (lower.contains(kw)) return true
    }
    return false
}

internal fun isCandidateApiOrMediaRequest(
    url: String,
    requestHeaders: Map<String, String>?,
    resType: ResourceType
): Boolean {
    if (isMediaOrStreamUrlForCookies(url)) return true
    if (resType == ResourceType.MEDIA) return true
    if (resType == ResourceType.SCRIPT || resType == ResourceType.STYLESHEET ||
        resType == ResourceType.FONT || resType == ResourceType.IMAGE
    ) {
        return false
    }
    val lower = url.lowercase()
    val path = lower.substringBefore('?').substringBefore('#')
    val lastSlash = path.lastIndexOf('/')
    val lastDot = path.lastIndexOf('.')
    if (lastDot > lastSlash && lastDot + 1 < path.length) {
        val ext = path.substring(lastDot + 1)
        if (IGNORED_COOKIE_ASSET_EXTS.contains(ext) || ext == "html" || ext == "htm" || ext == "xml") {
            return false
        }
    }
    val hasRange = requestHeaders?.keys?.any { it.equals("Range", ignoreCase = true) } == true
    val accept = requestHeaders?.entries?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
        ?.value?.lowercase().orEmpty()
    val secDest = requestHeaders?.entries?.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
        ?.value?.lowercase().orEmpty()
    return hasRange ||
        secDest == "video" ||
        secDest == "audio" ||
        accept.contains("video/") ||
        accept.contains("audio/") ||
        accept.contains("mpegurl") ||
        accept.contains("dash+xml") ||
        resType == ResourceType.XHR
}

internal sealed class PendingSitePermission {
    abstract val origin: String

    data class MediaCapture(
        override val origin: String,
        val request: PermissionRequest,
        val needsCamera: Boolean,
        val needsMic: Boolean
    ) : PendingSitePermission()

    data class Geolocation(
        override val origin: String,
        val callback: GeolocationPermissions.Callback
    ) : PendingSitePermission()
}

internal class WebViewUiCallbacks(
    var onFindMatches: (Int, Int) -> Unit,
    var onFullscreenShow: (View, WebChromeClient.CustomViewCallback) -> Unit,
    var onFullscreenHide: () -> Unit,
    var onLoadFinished: () -> Unit,
    var onLongPressTarget: (BrowserLongPressTarget) -> Unit,
    var isDarkTheme: Boolean,
    var onSitePermissionPrompt: (PendingSitePermission) -> Unit = {},
    var onScrollYChanged: (Int) -> Unit = {},
    var onFindDomChanged: () -> Unit = {},
    var isPullToRefreshEnabled: () -> Boolean = { false },
    var onPullStateChanged: (Float, Boolean) -> Unit = { _, _ -> },
    var onPullRefreshTriggered: () -> Unit = {},
    @Volatile var lastUserTouchTs: Long = 0L,
    @Volatile var currentMainUrl: String = "",
    @Volatile var lastLegacyInjectedUrl: String = "",
    @Volatile var lastCosmeticInjectedKey: String = "",
    @Volatile var lastAntiAdblockCheckKey: String = "",
    @Volatile var currentScanNonce: String = ""
)

internal class TapTargetState {
    @Volatile var tapType: String = ""
    @Volatile var href: String = ""
    @Volatile var ts: Long = 0L

    fun clear() {
        tapType = ""
        href = ""
        ts = 0L
    }
}

internal class NavLoopGuard {
    @Volatile var lastAutoLoadedUrl: String = ""
    @Volatile var lastAutoLoadedTs: Long = 0L
    @Volatile var lastEvaluatedMainUrl: String = ""
    @Volatile var lastEvaluatedMainTs: Long = 0L
    @Volatile var lastAllowedMainUrl: String = ""
    @Volatile var lastAllowedBase: String = ""
    @Volatile var lastAllowedTs: Long = 0L
    val httpFallbackTried = java.util.Collections.synchronizedSet(hashSetOf<String>())

    fun loadUrlOnce(targetView: WebView?, urlToLoad: String, refererUrl: String? = null): Boolean {
        val now = System.currentTimeMillis()
        if (lastAutoLoadedUrl == urlToLoad && (now - lastAutoLoadedTs) < 2500L) {
            return false
        }
        lastAutoLoadedUrl = urlToLoad
        lastAutoLoadedTs = now
        val cleanRef = refererUrl?.trim()?.takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        }
        if (cleanRef != null) {
            targetView?.loadUrl(urlToLoad, mapOf("Referer" to cleanRef))
        } else {
            targetView?.loadUrl(urlToLoad)
        }
        return true
    }
}

internal fun isSiteShieldExempt(
    viewModel: UdmViewModel,
    pageUrl: String?,
    s: UdmSettings,
    t: BrowserTab
): Boolean {
    if (s.protectionMode == ProtectionMode.DISABLED || !s.adBlocking || t.disableAdblockOnSite) return true
    return viewModel.resolveSiteProtection(t, pageUrl).allProtectionsDisabled
}

internal class UdmJsBridge(
    private val tabId: String,
    private val initialTab: BrowserTab,
    context: Context,
    private val viewModel: UdmViewModel,
    private val webView: WebView,
    private val tapTargetState: TapTargetState
) {
    private val appContext: Context = context.applicationContext ?: context

    private fun latestTab(): BrowserTab =
        viewModel.browserTabs.value.firstOrNull { it.id == tabId } ?: initialTab

    private fun latestSettings(): UdmSettings = viewModel.settings.value

    private fun isSafeHttpUrl(url: String): Boolean {
        if (url.isBlank() || url.length > MAX_BRIDGE_URL_LENGTH) return false
        return url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
    }

    private fun isSameBaseDomainOrBlank(currentUrl: String, candidateUrl: String): Boolean {
        if (currentUrl.isBlank()) return true
        val curHost = viewModel.adBlockEngine.extractHost(currentUrl) ?: return false
        val newHost = viewModel.adBlockEngine.extractHost(candidateUrl) ?: return false
        return viewModel.adBlockEngine.extractBaseDomain(curHost) ==
            viewModel.adBlockEngine.extractBaseDomain(newHost)
    }

    @JavascriptInterface
    fun onPageUrlChanged(newUrl: String) {
        if (!isSafeHttpUrl(newUrl)) return
        val current = (webView.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: latestTab().url
        if (!isSameBaseDomainOrBlank(current, newUrl)) return
        (webView.tag as? WebViewUiCallbacks)?.currentMainUrl = newUrl
        viewModel.mediaExtractor.onPageNavigated(tabId, newUrl)
        webView.post {
            val t = latestTab()
            if (t.incognito) viewModel.recordIncognitoOrigin(newUrl)
            viewModel.updateTab(tabId) {
                it.copy(
                    url = newUrl,
                    subtitle = newUrl,
                    canGoBack = webView.canGoBack(),
                    canGoForward = webView.canGoForward(),
                    pageError = null
                )
            }
        }
    }

    @JavascriptInterface
    fun onSpaHistoryChanged(newUrl: String) {
        if (!isSafeHttpUrl(newUrl)) return
        val t = latestTab()
        val current = (webView.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        if (!isSameBaseDomainOrBlank(current, newUrl)) return
        val curHost = viewModel.adBlockEngine.extractHost(t.url)
        val newHost = viewModel.adBlockEngine.extractHost(newUrl)
        if (curHost != null && newHost != null &&
            viewModel.adBlockEngine.extractBaseDomain(curHost) == viewModel.adBlockEngine.extractBaseDomain(newHost)
        ) {
            viewModel.markUserInitiatedHistoryNav(tabId, 1500L)
        }
        (webView.tag as? WebViewUiCallbacks)?.currentMainUrl = newUrl
        viewModel.mediaExtractor.onPageNavigated(tabId, newUrl)
        webView.post {
            if (t.incognito) viewModel.recordIncognitoOrigin(newUrl)
            viewModel.updateTab(tabId) {
                it.copy(
                    url = newUrl,
                    subtitle = newUrl,
                    canGoBack = webView.canGoBack(),
                    canGoForward = webView.canGoForward(),
                    pageError = null,
                    antiAdblockMessage = null
                )
            }
        }
    }

    @JavascriptInterface
    fun onAntiAdblockDetected(reason: String) {
        val safeReason = reason.trim().take(MAX_REASON_LENGTH)
        if (safeReason.isBlank()) return
        webView.post {
            viewModel.onAntiAdblockDetected(tabId, safeReason)
        }
    }

    @JavascriptInterface
    fun onFindDomChanged() {
        webView.post {
            (webView.tag as? WebViewUiCallbacks)?.onFindDomChanged?.invoke()
        }
    }

    @JavascriptInterface
    fun onMediaDetected(url: String, mime: String, title: String, isNetworkHook: Boolean) {
        onMediaDetectedFromFrameV2(url, mime, title, isNetworkHook, "", false, true)
    }

    @JavascriptInterface
    fun onMediaDetectedFromFrame(
        url: String,
        mime: String,
        title: String,
        isNetworkHook: Boolean,
        frameUrl: String,
        isPlaying: Boolean
    ) {
        onMediaDetectedFromFrameV2(url, mime, title, isNetworkHook, frameUrl, isPlaying, frameUrl.isBlank())
    }

    @JavascriptInterface
    fun onMediaDetectedFromFrameV2(
        url: String,
        mime: String,
        title: String,
        isNetworkHook: Boolean,
        frameUrl: String,
        isPlaying: Boolean,
        isTopFrame: Boolean
    ) {
        val mediaUri = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val scheme = mediaUri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return
        val mediaHost = mediaUri.host?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return

        val t = latestTab()
        val s = latestSettings()
        val page = (webView.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        val pageHost = runCatching { Uri.parse(page).host?.lowercase()?.removePrefix("[")?.removeSuffix("]") }.getOrNull()
        if (isPrivateOrLoopbackHost(mediaHost) && mediaHost != pageHost) return

        val effectiveReferer = frameUrl.takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        } ?: page
        val sameSiteRef = com.example.network.HttpCompatibility.isSameSite(url, effectiveReferer)
        com.maglev.engine.browser.MediaHosts.note(
            page = page,
            url = url,
            others = !sameSiteRef,
            session = if (t.incognito) tabId else null
        )
        val cookie = runCatching {
            val direct = CookieManager.getInstance().getCookie(url).orEmpty()
            if (direct.isNotBlank()) direct
            else if (sameSiteRef) CookieManager.getInstance().getCookie(effectiveReferer).orEmpty()
            else ""
        }.getOrNull().orEmpty()
        val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(appContext)
        val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
            buildMap {
                if (effectiveReferer.isNotBlank()) put("Referer", effectiveReferer)
                if (cookie.isNotBlank()) put("Cookie", cookie)
                put("User-Agent", ua)
            },
            fallbackReferer = effectiveReferer
        )
        viewModel.mediaExtractor.onDomMediaDetected(
            tabId = tabId,
            url = url,
            pageUrl = page,
            mimeHint = mime,
            titleHint = title,
            headers = headers,
            fromFetchOrXhr = isNetworkHook,
            searchSources = s.searchSources,
            subtitlesEnabled = s.subtitlesEnabled,
            isPlaying = isPlaying,
            isTopFrame = isTopFrame,
            frameUrl = effectiveReferer,
            preferredSubtitleLang = s.subtitlesLanguage
        )
    }

    @JavascriptInterface
    fun onActiveIframesChanged(iframeUrlsJoined: String) {
        val t = latestTab()
        val page = (webView.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        val urls = iframeUrlsJoined.split('\n').filter { it.isNotBlank() }
        viewModel.mediaExtractor.onActiveIframesChanged(tabId, page, urls)
    }

    @JavascriptInterface
    fun onFramePlaybackActive(frameUrl: String, title: String) {
        val t = latestTab()
        val page = (webView.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        viewModel.mediaExtractor.onFramePlaybackActive(tabId, page, frameUrl, title)
    }

    @JavascriptInterface
    fun onDomMediaSnapshot(activeUrlsJoined: String, playingUrl: String, title: String) {
        val t = latestTab()
        val s = latestSettings()
        val page = (webView.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        val cookie = runCatching { CookieManager.getInstance().getCookie(page) }.getOrNull().orEmpty()
        val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(appContext)
        val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
            buildMap {
                if (page.isNotBlank()) put("Referer", page)
                if (cookie.isNotBlank()) put("Cookie", cookie)
                put("User-Agent", ua)
            },
            fallbackReferer = page
        )
        val activeUrls = activeUrlsJoined.split('\n').filter { it.isNotBlank() }
        viewModel.mediaExtractor.onDomMediaSnapshot(
            tabId = tabId,
            pageUrl = page,
            activeUrls = activeUrls,
            playingUrl = playingUrl,
            titleHint = title,
            headers = headers,
            searchSources = s.searchSources,
            subtitlesEnabled = s.subtitlesEnabled,
            preferredSubtitleLang = s.subtitlesLanguage
        )
    }

    @JavascriptInterface
    fun onPageMetadataExtractedJson(json: String) {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return
        val t = latestTab()
        val page = (webView.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        val meta = PageMediaMetadata(
            jsonLdTitle = obj.optString("jsonLdTitle"),
            ogTitle = obj.optString("ogTitle"),
            playerConfigTitle = obj.optString("playerConfigTitle"),
            elementTitle = obj.optString("elementTitle"),
            pageTitle = obj.optString("pageTitle"),
            durationSec = obj.optDouble("durationSec", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            playerType = obj.optString("playerType"),
            frameUrl = obj.optString("frameUrl")
        )
        viewModel.mediaExtractor.onPageMetadataUpdated(tabId, page, meta)
    }

    @JavascriptInterface
    fun onMseActivityJson(json: String) {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return
        val t = latestTab()
        val s = latestSettings()
        val page = (webView.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
        val frameUrl = obj.optString("frameUrl").takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        } ?: page
        val codecsArr = obj.optJSONArray("mimeCodecs")
        val codecs = buildList {
            if (codecsArr != null) {
                for (i in 0 until codecsArr.length()) {
                    val v = codecsArr.optString(i)
                    if (v.isNotBlank()) add(v)
                }
            }
        }
        val urlsArr = obj.optJSONArray("recentUrls")
        val pageHost = runCatching { Uri.parse(page).host?.lowercase()?.removePrefix("[")?.removeSuffix("]") }.getOrNull()
        val recentUrls = buildList {
            if (urlsArr != null) {
                for (i in 0 until urlsArr.length()) {
                    val raw = urlsArr.optString(i).trim()
                    val u = runCatching { Uri.parse(raw) }.getOrNull() ?: continue
                    val sch = u.scheme?.lowercase()
                    if (sch != "http" && sch != "https") continue
                    val h = u.host?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: continue
                    if (isPrivateOrLoopbackHost(h) && h != pageHost) continue
                    add(raw)
                }
            }
        }
        val cookie = runCatching {
            CookieManager.getInstance().getCookie(frameUrl) ?: CookieManager.getInstance().getCookie(page)
        }.getOrNull().orEmpty()
        val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(appContext)
        val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
            buildMap {
                if (frameUrl.isNotBlank()) put("Referer", frameUrl)
                if (cookie.isNotBlank()) put("Cookie", cookie)
                put("User-Agent", ua)
            },
            fallbackReferer = frameUrl
        )
        viewModel.mediaExtractor.onMseMediaActivity(
            tabId = tabId,
            pageUrl = page,
            frameUrl = frameUrl,
            mimeCodecs = codecs,
            recentUrls = recentUrls,
            playerType = obj.optString("playerType"),
            elementTitle = obj.optString("elementTitle"),
            durationSec = obj.optDouble("durationSec", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            headers = headers,
            searchSources = s.searchSources,
            subtitlesEnabled = s.subtitlesEnabled,
            preferredSubtitleLang = s.subtitlesLanguage
        )
    }

    @JavascriptInterface
    fun onTapClassified(tapType: String, url: String) {
        tapTargetState.tapType = tapType
        tapTargetState.href = if ((tapType == "link" || tapType == "download") &&
            (url.startsWith("http://", true) || url.startsWith("https://", true))
        ) url else ""
        tapTargetState.ts = System.currentTimeMillis()
    }

    @JavascriptInterface
    fun onRealLinkTapped(url: String) {
        onTapClassified("link", url)
    }

    @JavascriptInterface
    fun onJsNavigationAttempt(url: String, method: String, hasGesture: Boolean) {
        viewModel.redirectProtectionEngine.recordJsNavigationHint(
            tabId = tabId,
            url = url,
            methodName = method,
            hasGesture = hasGesture
        )
    }

    @JavascriptInterface
    fun onPopupAttempt(url: String, hasGesture: Boolean) {
        webView.post {
            val t = latestTab()
            val s = latestSettings()
            val effective = viewModel.resolveSiteProtection(t)
            val baseLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
            val enabledLists = BrowserProtectionPolicy.filterEnabledListsForSite(baseLists, effective)
            val searchUnwrapped = viewModel.adBlockEngine.unwrapSearchClickUrl(url)
            val searchTarget = searchUnwrapped ?: url
            val cleanUrl = if (!effective.allProtectionsDisabled && effective.trackerBlocking) {
                viewModel.adBlockEngine.stripTrackingParams(searchTarget, enabledLists)
            } else {
                searchTarget
            }
            if (!cleanUrl.startsWith("http", true)) {
                viewModel.recordShieldBlock(ShieldBlockCategory.POPUP, tabId, t.url, url)
                return@post
            }

            if (viewModel.redirectProtectionEngine.isWithinBlockCooldown(tabId, cleanUrl)) {
                return@post
            }
            if (viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, cleanUrl)) {
                viewModel.addBrowserTab(cleanUrl, t.incognito, initialReferer = t.url)
                return@post
            }
            if (!effective.popupBlocking && !effective.adBlocking) {
                viewModel.addBrowserTab(cleanUrl, t.incognito, initialReferer = t.url)
                return@post
            }

            val isFromSearch = viewModel.adBlockEngine.isSearchEngineHost(t.url)
            val siteExempt = effective.allProtectionsDisabled || !effective.popupBlocking
            val age = System.currentTimeMillis() - tapTargetState.ts
            val isFreshTap = age in 0..1600L
            val unwrapped = if (!siteExempt && effective.redirectBlocking) {
                viewModel.adBlockEngine.unwrapRedirectTarget(cleanUrl, enabledLists)
            } else null
            val finalUrl = unwrapped ?: cleanUrl

            val nativeGestureValid = isFreshTap && hasGesture
            val decision = viewModel.redirectProtectionEngine.evaluate(
                context = RedirectNavigationContext(
                    tabId = tabId,
                    sourceUrl = t.url,
                    destinationUrl = finalUrl,
                    isMainFrame = true,
                    isNewWindow = true,
                    hasUserGesture = nativeGestureValid || isFromSearch || searchUnwrapped != null,
                    isServerRedirect = false,
                    initiationMethod = NavigationInitiation.JS_OPEN,
                    intendedTargetUrl = if (isFreshTap) tapTargetState.href.takeIf { it.isNotBlank() } else null,
                    tapType = if (isFreshTap) tapTargetState.tapType else "",
                    inSearchGrace = isFromSearch || searchUnwrapped != null || viewModel.isWithinSearchGrace(tabId)
                ),
                redirectMode = if (effective.redirectBlocking) s.redirectProtectionMode else com.example.data.preferences.RedirectProtectionMode.DISABLED,
                adProtectionMode = s.protectionMode,
                adBlockingEnabled = effective.adBlocking,
                siteDisabled = siteExempt,
                allowedSites = s.allowedSites,
                allowedRedirectPairs = viewModel.mergedAllowedRedirectPairs(),
                blockedRedirectPairs = viewModel.mergedBlockedRedirectPairs(),
                allowedRedirectDomains = s.allowedRedirectDomains,
                blockedRedirectDomains = s.blockedRedirectDomains,
                popupPolicy = if (effective.popupBlocking) s.popupPolicy else com.example.data.preferences.PopupPolicy.ALWAYS_ALLOW,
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
                        viewModel.markSearchTransitionGrace(tabId)
                    }
                    viewModel.addBrowserTab(decision.resolvedUrl, t.incognito, initialReferer = t.url)
                }
            }
        }
    }

    @JavascriptInterface
    fun isShieldActiveForUrl(url: String): Boolean {
        val t = latestTab()
        val s = latestSettings()
        val mainUrl = t.url
        val targetUrl = url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: mainUrl
        val effective = viewModel.resolveSiteProtection(t, targetUrl)
        if (!effective.adBlocking && !effective.cosmeticFiltering) return false
        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        if (!enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) &&
            !enabledLists.contains(AdBlockEngine.LIST_EASYLIST)
        ) {
            return false
        }
        if (targetUrl.isNotBlank() && (
                effective.allProtectionsDisabled ||
                    viewModel.adBlockEngine.isCompatProtectedUrl(targetUrl) ||
                    viewModel.adBlockEngine.isSearchEngineHost(targetUrl)
                )
        ) {
            return false
        }
        if (mainUrl.isNotBlank() && viewModel.resolveSiteProtection(t, mainUrl).allProtectionsDisabled) {
            return false
        }
        return true
    }

    @JavascriptInterface
    fun isPrivacyActiveForUrl(url: String): Boolean {
        val t = latestTab()
        val s = latestSettings()
        val targetUrl = url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: t.url
        val effective = viewModel.resolveSiteProtection(t, targetUrl)
        if (!effective.trackerBlocking || effective.allProtectionsDisabled) return false
        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        if (!enabledLists.contains(AdBlockEngine.LIST_EASYPRIVACY) &&
            !enabledLists.contains(AdBlockEngine.LIST_UBLOCK_PRIVACY)
        ) {
            return false
        }
        return targetUrl.isBlank() || (
            !viewModel.adBlockEngine.isCompatProtectedUrl(targetUrl) &&
                !viewModel.adBlockEngine.isSearchEngineHost(targetUrl)
            )
    }

    @JavascriptInterface
    fun isQuickFixesActiveForUrl(url: String): Boolean {
        val t = latestTab()
        val s = latestSettings()
        val targetUrl = url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: t.url
        val effective = viewModel.resolveSiteProtection(t, targetUrl)
        if (effective.allProtectionsDisabled) return false
        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        if (!enabledLists.contains(AdBlockEngine.LIST_UBLOCK_QUICKFIXES)) {
            return false
        }
        return targetUrl.isBlank() || (
            !viewModel.adBlockEngine.isCompatProtectedUrl(targetUrl) &&
                !viewModel.adBlockEngine.isSearchEngineHost(targetUrl)
            )
    }

    @JavascriptInterface
    fun onElementHidden(tagName: String) {
        val clean = tagName.trim().lowercase()
        if (!SAFE_TAG_NAME_REGEX.matches(clean)) return
        webView.post { viewModel.showToast("Hidden <$clean> element") }
    }
}

/**
 * Single-method JS bridge for Maglev's PageScan (`window.MaglevScan.report(json)`).
 * Validates nonce, document URL, and every entry through Maglev's own `PageScan.parse` / `PageScan.toItem`.
 */
internal class MaglevPageScanBridge(
    private val tabId: String,
    private val initialTab: BrowserTab,
    context: Context,
    private val viewModel: UdmViewModel,
    private val webView: WebView
) {
    private val appContext: Context = context.applicationContext ?: context

    @JavascriptInterface
    fun report(json: String?) {
        val cb = webView.tag as? WebViewUiCallbacks ?: return
        val nonce = cb.currentScanNonce
        val t = viewModel.browserTabs.value.firstOrNull { it.id == tabId } ?: initialTab
        val page = cb.currentMainUrl.takeIf { it.isNotBlank() } ?: t.url
        val report = com.maglev.engine.browser.PageScan.parse(json, nonce, page) ?: return
        if (report.entries.isEmpty()) return
        val s = viewModel.settings.value
        val ua = report.userAgent?.takeIf { it.isNotBlank() }
            ?: if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(appContext)
        val pageCookie = runCatching { CookieManager.getInstance().getCookie(page) }.getOrNull().orEmpty()
        for (entry in report.entries) {
            val found = com.maglev.engine.browser.PageScan.toItem(entry, page, t.title, referer = page) ?: continue
            val itemCookie = runCatching {
                val direct = CookieManager.getInstance().getCookie(found.url).orEmpty()
                if (direct.isNotBlank()) direct
                else if (com.example.network.HttpCompatibility.isSameSite(found.url, page)) pageCookie
                else ""
            }.getOrNull().orEmpty()
            val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
                buildMap {
                    if (page.isNotBlank()) put("Referer", page)
                    if (itemCookie.isNotBlank()) put("Cookie", itemCookie)
                    put("User-Agent", ua)
                },
                fallbackReferer = page
            )
            viewModel.mediaExtractor.onMaglevFoundItem(
                tabId = tabId,
                found = found.copy(userAgent = ua),
                headers = headers,
                subtitlesEnabled = s.subtitlesEnabled,
                preferredSubtitleLang = s.subtitlesLanguage,
                isTopFrame = true
            )
        }
    }
}

internal const val MAX_BRIDGE_URL_LENGTH = 4096
internal const val MAX_REASON_LENGTH = 160
internal val SAFE_TAG_NAME_REGEX = Regex("^[a-z0-9_-]{1,24}$")

private fun isPrivateOrLoopbackHost(host: String): Boolean {
    val clean = host.trim().lowercase().removePrefix("[").removeSuffix("]")
    if (clean == "localhost" || clean == "0.0.0.0" || clean == "::1" ||
        clean.startsWith("fe80:") || clean.startsWith("fc") || clean.startsWith("fd") ||
        clean.endsWith(".local")
    ) {
        return true
    }
    val octets = clean.split('.')
    if (octets.size == 4) {
        val a = octets[0].toIntOrNull() ?: return false
        val b = octets[1].toIntOrNull() ?: return false
        if (a == 127 || a == 10 || a == 0) return true
        if (a == 169 && b == 254) return true
        if (a == 192 && b == 168) return true
        if (a == 172 && b in 16..31) return true
    }
    return false
}
