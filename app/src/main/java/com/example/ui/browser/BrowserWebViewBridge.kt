package com.example.ui.browser

import android.content.Context
import android.net.Uri
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import com.example.browser.AdBlockEngine
import com.example.browser.BlockVerdict
import com.example.browser.NavigationInitiation
import com.example.browser.RedirectAction
import com.example.browser.RedirectNavigationContext
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel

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

internal class WebViewUiCallbacks(
    var onFindMatches: (Int, Int) -> Unit,
    var onFullscreenShow: (View, WebChromeClient.CustomViewCallback) -> Unit,
    var onFullscreenHide: () -> Unit,
    var onLoadFinished: () -> Unit,
    var onLongPressTarget: (BrowserLongPressTarget) -> Unit,
    var isDarkTheme: Boolean,
    @Volatile var currentMainUrl: String = "",
    @Volatile var lastLegacyInjectedUrl: String = ""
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

    fun loadUrlOnce(targetView: WebView?, urlToLoad: String): Boolean {
        val now = System.currentTimeMillis()
        if (lastAutoLoadedUrl == urlToLoad && (now - lastAutoLoadedTs) < 2500L) {
            return false
        }
        lastAutoLoadedUrl = urlToLoad
        lastAutoLoadedTs = now
        targetView?.loadUrl(urlToLoad)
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
    val ph = viewModel.adBlockEngine.extractHost(pageUrl.orEmpty()) ?: return false
    return s.allowedSites.any { allowed ->
        val clean = allowed.lowercase().removePrefix("www.")
        ph == clean || ph.endsWith(".$clean")
    }
}

internal class UdmJsBridge(
    private val tabId: String,
    private val initialTab: BrowserTab,
    private val context: Context,
    private val viewModel: UdmViewModel,
    private val webView: WebView,
    private val tapTargetState: TapTargetState
) {
    private fun latestTab(): BrowserTab =
        viewModel.browserTabs.value.firstOrNull { it.id == tabId } ?: initialTab

    private fun latestSettings(): UdmSettings = viewModel.settings.value

    @JavascriptInterface
    fun onPageUrlChanged(newUrl: String) {
        if (newUrl.startsWith("http://", true) || newUrl.startsWith("https://", true)) {
            (webView.tag as? WebViewUiCallbacks)?.currentMainUrl = newUrl
            viewModel.mediaExtractor.onPageNavigated(tabId, newUrl)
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
        val cookie = runCatching {
            CookieManager.getInstance().getCookie(url)
                ?: CookieManager.getInstance().getCookie(effectiveReferer)
        }.getOrNull().orEmpty()
        val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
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
        val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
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
            val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
            val searchUnwrapped = viewModel.adBlockEngine.unwrapSearchClickUrl(url)
            val searchTarget = searchUnwrapped ?: url
            val cleanUrl = if (s.adBlocking && !t.disableAdblockOnSite) {
                viewModel.adBlockEngine.stripTrackingParams(searchTarget, enabledLists)
            } else {
                searchTarget
            }
            if (!cleanUrl.startsWith("http", true)) {
                viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                return@post
            }

            if (viewModel.redirectProtectionEngine.isWithinBlockCooldown(tabId, cleanUrl)) {
                return@post
            }
            if (viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, cleanUrl)) {
                viewModel.addBrowserTab(cleanUrl, t.incognito)
                return@post
            }

            val isFromSearch = viewModel.adBlockEngine.isSearchEngineHost(t.url)
            val siteExempt = isSiteShieldExempt(viewModel, t.url, s, t)
            val age = System.currentTimeMillis() - tapTargetState.ts
            val isFreshTap = age in 0..1600L
            val unwrapped = if (!siteExempt) {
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
                redirectMode = s.redirectProtectionMode,
                adProtectionMode = s.protectionMode,
                adBlockingEnabled = s.adBlocking,
                siteDisabled = t.disableAdblockOnSite,
                allowedSites = s.allowedSites,
                allowedRedirectPairs = viewModel.mergedAllowedRedirectPairs(),
                blockedRedirectPairs = viewModel.mergedBlockedRedirectPairs(),
                allowedRedirectDomains = s.allowedRedirectDomains,
                blockedRedirectDomains = s.blockedRedirectDomains,
                popupPolicy = s.popupPolicy,
                enabledLists = enabledLists
            )
            when (decision.action) {
                RedirectAction.BLOCK -> {
                    viewModel.redirectProtectionEngine.recordBlockedCooldown(tabId, decision.resolvedUrl)
                    viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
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
                    viewModel.addBrowserTab(decision.resolvedUrl, t.incognito)
                }
            }
        }
    }

    @JavascriptInterface
    fun isShieldActiveForUrl(url: String): Boolean {
        val t = latestTab()
        val s = latestSettings()
        if (!s.adBlocking || s.protectionMode == ProtectionMode.DISABLED || t.disableAdblockOnSite) {
            return false
        }
        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        if (!enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) &&
            !enabledLists.contains(AdBlockEngine.LIST_EASYLIST)
        ) {
            return false
        }
        val mainUrl = t.url
        val targetUrl = url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: mainUrl
        if (targetUrl.isNotBlank() && (
                isSiteShieldExempt(viewModel, targetUrl, s, t) ||
                    viewModel.adBlockEngine.isCompatProtectedUrl(targetUrl) ||
                    viewModel.adBlockEngine.isSearchEngineHost(targetUrl)
                )
        ) {
            return false
        }
        if (mainUrl.isNotBlank() && isSiteShieldExempt(viewModel, mainUrl, s, t)) {
            return false
        }
        return true
    }

    @JavascriptInterface
    fun isPrivacyActiveForUrl(url: String): Boolean {
        val t = latestTab()
        val s = latestSettings()
        if (!s.adBlocking || s.protectionMode == ProtectionMode.DISABLED || t.disableAdblockOnSite) {
            return false
        }
        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        if (!enabledLists.contains(AdBlockEngine.LIST_EASYPRIVACY) &&
            !enabledLists.contains(AdBlockEngine.LIST_UBLOCK_PRIVACY)
        ) {
            return false
        }
        val targetUrl = url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: t.url
        return targetUrl.isBlank() || (
            !isSiteShieldExempt(viewModel, targetUrl, s, t) &&
                !viewModel.adBlockEngine.isCompatProtectedUrl(targetUrl) &&
                !viewModel.adBlockEngine.isSearchEngineHost(targetUrl)
            )
    }

    @JavascriptInterface
    fun isQuickFixesActiveForUrl(url: String): Boolean {
        val t = latestTab()
        val s = latestSettings()
        if (!s.adBlocking || s.protectionMode == ProtectionMode.DISABLED || t.disableAdblockOnSite) {
            return false
        }
        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
        if (!enabledLists.contains(AdBlockEngine.LIST_UBLOCK_QUICKFIXES)) {
            return false
        }
        val targetUrl = url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: t.url
        return targetUrl.isBlank() || (
            !isSiteShieldExempt(viewModel, targetUrl, s, t) &&
                !viewModel.adBlockEngine.isCompatProtectedUrl(targetUrl) &&
                !viewModel.adBlockEngine.isSearchEngineHost(targetUrl)
            )
    }

    @JavascriptInterface
    fun onElementHidden(tagName: String) {
        webView.post { viewModel.showToast("Hidden <${tagName.lowercase()}> element") }
    }
}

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
