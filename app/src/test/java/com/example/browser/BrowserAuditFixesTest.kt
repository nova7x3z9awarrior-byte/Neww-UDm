package com.example.browser

import android.os.Looper
import android.webkit.WebViewClient
import androidx.test.core.app.ApplicationProvider
import com.example.UdmApplication
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.SiteProtectionConfig
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.BrowserTabSerializer
import com.example.ui.UdmViewModel
import com.example.ui.browser.BrowserMediaHelpers
import com.example.ui.browser.isDownloadableHttpUrl
import com.example.ui.browser.shouldAttemptHttpFallback
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BrowserAuditFixesTest {

    private fun newViewModel(): UdmViewModel {
        val app = ApplicationProvider.getApplicationContext<UdmApplication>()
        return UdmViewModel(app)
    }

    private fun awaitCondition(timeoutMs: Long = 2000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(30L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // 1. Desktop mode does not leak between unrelated websites
    @Test
    fun desktopModeDoesNotLeakBetweenUnrelatedSites() = runBlocking {
        val vm = newViewModel()
        val tabId = vm.activeBrowserTabId.value

        vm.openUrlInActiveOrNewTab("https://site-a.example.org/home")
        vm.toggleTabDesktopMode(tabId)
        awaitCondition { vm.resolvedDesktopModeForUrl("https://site-a.example.org/page2") }
        assertTrue(vm.getActiveTab().desktopSite)

        // Navigating to an unrelated host without a saved override must revert to default (mobile)
        vm.openUrlInActiveOrNewTab("https://site-b.example.net/article")
        assertFalse(vm.getActiveTab().desktopSite)
    }

    // 2. Default desktop preference works correctly
    @Test
    fun defaultDesktopPreferenceAppliedWhenNoPerSiteOverride() {
        val mobileDefault = UdmSettings(desktopSiteByDefault = false)
        val desktopDefault = UdmSettings(desktopSiteByDefault = true)

        assertFalse(BrowserProtectionPolicy.resolveDesktopMode("https://news.example.com", mobileDefault))
        assertTrue(BrowserProtectionPolicy.resolveDesktopMode("https://news.example.com", desktopDefault))

        // Explicit per-site false overrides global desktop default
        val withOverride = desktopDefault.copy(
            perSiteDesktopMode = mapOf("news.example.com" to false)
        )
        assertFalse(BrowserProtectionPolicy.resolveDesktopMode("https://news.example.com/world", withOverride))
    }

    // 3. Per-site desktop preference persists and matches subdomains
    @Test
    fun perSiteDesktopOverrideMatchesSubdomainsWithLongestMatch() {
        val settings = UdmSettings(
            desktopSiteByDefault = false,
            perSiteDesktopMode = mapOf(
                "example.org" to true,
                "m.example.org" to false
            )
        )
        assertTrue(BrowserProtectionPolicy.resolveDesktopMode("https://example.org", settings))
        assertTrue(BrowserProtectionPolicy.resolveDesktopMode("https://docs.example.org/api", settings))
        assertFalse(BrowserProtectionPolicy.resolveDesktopMode("https://m.example.org/feed", settings))
        assertNull(BrowserProtectionPolicy.findDesktopModeOverride("other.org", settings.perSiteDesktopMode))
    }

    // 4. LIST_UBLOCK_FILTERS ad matches return BLOCK_AD, not BLOCK_POPUP, while popup/document rules return BLOCK_POPUP
    @Test
    fun ublockFiltersClassifySubresourcesAsBlockAdAndMainFrameAsBlockPopup() {
        val app = ApplicationProvider.getApplicationContext<UdmApplication>()
        val engine = AdBlockEngine(app)
        val onlyUblock = setOf(AdBlockEngine.LIST_UBLOCK_FILTERS)

        val scriptVerdict = engine.evaluateRequest(
            requestUrl = "https://popads.net/pop.js",
            pageHost = "movie-site.example.org",
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            enabledLists = onlyUblock,
            isMainFrame = false,
            resourceType = ResourceType.SCRIPT,
            protectionMode = ProtectionMode.STANDARD
        )
        assertEquals(BlockVerdict.BLOCK_AD, scriptVerdict)

        val adsterraSub = engine.evaluateRequest(
            requestUrl = "https://adsterra.com/banner.js",
            pageHost = "movie-site.example.org",
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            enabledLists = onlyUblock,
            isMainFrame = false,
            resourceType = ResourceType.SCRIPT,
            protectionMode = ProtectionMode.STANDARD
        )
        assertEquals(BlockVerdict.BLOCK_AD, adsterraSub)

        val mainFramePopup = engine.evaluateRequest(
            requestUrl = "https://popads.net/landing",
            pageHost = "movie-site.example.org",
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            enabledLists = onlyUblock,
            isMainFrame = true,
            resourceType = ResourceType.DOCUMENT,
            protectionMode = ProtectionMode.STANDARD
        )
        assertEquals(BlockVerdict.BLOCK_POPUP, mainFramePopup)
    }

    // 5. analytics.google.com blocked despite broad @@||google.com^ while core Google hosts remain allowed
    @Test
    fun analyticsGoogleBlockedDespiteBroadGoogleException() {
        val app = ApplicationProvider.getApplicationContext<UdmApplication>()
        val engine = AdBlockEngine(app)

        val analyticsVerdict = engine.evaluateRequest(
            requestUrl = "https://analytics.google.com/g/collect?v=2",
            pageHost = "publisher.example.org",
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            enabledLists = AdBlockEngine.ALL_LIST_IDS,
            isMainFrame = false,
            resourceType = ResourceType.XHR,
            protectionMode = ProtectionMode.STANDARD
        )
        assertEquals(BlockVerdict.BLOCK_TRACKER, analyticsVerdict)

        val googleSearchVerdict = engine.evaluateRequest(
            requestUrl = "https://www.google.com/search?q=udm",
            pageHost = "publisher.example.org",
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            enabledLists = AdBlockEngine.ALL_LIST_IDS,
            isMainFrame = false,
            resourceType = ResourceType.SUBDOCUMENT,
            protectionMode = ProtectionMode.STANDARD
        )
        assertEquals(BlockVerdict.ALLOW, googleSearchVerdict)
    }

    // 6. Saved scroll position round-trips cleanly and pending scroll restore clears on navigation/cancel
    @Test
    fun savedScrollPositionSerializedAndPendingRestoreClearedOnNavigation() = runBlocking {
        val original = listOf(
            BrowserTab(id = "tab-scroll-1", url = "https://reader.example.org/post", title = "Post", scrollY = 840)
        )
        val json = BrowserTabSerializer.encodeTabsJson(original, activeTabId = "tab-scroll-1")
        val decoded = BrowserTabSerializer.decodeTabsJson(json)
        assertNotNull(decoded)
        assertEquals(840, decoded!!.tabs.first().scrollY)

        val vm = newViewModel()
        val tabId = vm.activeBrowserTabId.value
        vm.openUrlInActiveOrNewTab("https://reader.example.org/other")
        assertNull(vm.getPendingScrollRestore(tabId))
        vm.clearPendingScrollRestore(tabId)
        assertNull(vm.consumePendingScrollRestore(tabId))
    }

    // 7 & 8. Protection drawer state & toggleSiteException reflect siteProtections, allowedSites, and temp allow
    @Test
    fun toggleSiteExceptionReflectsAndRevokesTempAllowAndPerSiteDisables() = runBlocking {
        val vm = newViewModel()
        val tabId = vm.activeBrowserTabId.value
        val url = "https://portal.example.org/dashboard"
        vm.openUrlInActiveOrNewTab(url)

        // Grant temp allow -> effective protection reports isTemporarilyAllowed = true
        vm.grantTemporaryAllow(tabId, url, durationMinutes = 5)
        assertTrue(vm.resolveSiteProtection(vm.getActiveTab()).isTemporarilyAllowed)

        // Calling toggleSiteException while temp allow is active revokes it and restores protection
        vm.toggleSiteException(tabId, url)
        assertFalse(vm.resolveSiteProtection(vm.getActiveTab()).isTemporarilyAllowed)

        // Per-site all-disabled state must report allProtectionsDisabled and clear when toggled back on
        val host = BrowserProtectionPolicy.normalizeHost(url)
        vm.updateSiteProtectionConfig(host) {
            SiteProtectionConfig(
                adBlocking = false,
                trackerBlocking = false,
                cosmeticFiltering = false,
                popupBlocking = false,
                redirectBlocking = false,
                thirdPartyCookies = true
            )
        }
        awaitCondition {
            vm.settings.value.siteProtections.containsKey(host)
        }
        val disabledEffective = vm.resolveSiteProtection(vm.getActiveTab())
        assertTrue(disabledEffective.allProtectionsDisabled)

        vm.toggleSiteException(tabId, url)
        awaitCondition {
            !vm.resolveSiteProtection(vm.getActiveTab()).allProtectionsDisabled
        }
        assertFalse(vm.resolveSiteProtection(vm.getActiveTab()).allProtectionsDisabled)
    }

    // 9. Context menu actions and URL filtering guards
    @Test
    fun contextMenuActionsAndVideoUrlGuardsPresent() {
        assertTrue(isDownloadableHttpUrl("https://cdn.example.org/clip.mp4"))
        assertFalse(isDownloadableHttpUrl("blob:https://example.org/abc"))
        val srcFile = File("src/main/java/com/example/ui/browser/BrowserContextMenu.kt")
            .takeIf { it.exists() } ?: File("app/src/main/java/com/example/ui/browser/BrowserContextMenu.kt")
        val content = srcFile.readText()
        assertTrue(content.contains("context_open_video_background_tab"))
        assertTrue(content.contains("context_open_image_background_tab"))
        assertTrue(content.contains("context_copy_image_link"))
        assertTrue(content.contains("context_share_image"))
    }

    // 10. Global protection-off indicator present in SiteProtectionSheet and wired from BrowserScreen
    @Test
    fun globalProtectionOffIndicatorPresentAndWired() {
        val overlayFile = File("src/main/java/com/example/ui/browser/BrowserOverlaysAndManagers.kt")
            .takeIf { it.exists() } ?: File("app/src/main/java/com/example/ui/browser/BrowserOverlaysAndManagers.kt")
        val screenFile = File("src/main/java/com/example/ui/browser/BrowserScreen.kt")
            .takeIf { it.exists() } ?: File("app/src/main/java/com/example/ui/browser/BrowserScreen.kt")
        val modalsFile = File("src/main/java/com/example/ui/browser/BrowserScreenModals.kt")
            .takeIf { it.exists() } ?: File("app/src/main/java/com/example/ui/browser/BrowserScreenModals.kt")
        val overlaySrc = overlayFile.readText()
        val screenSrc = screenFile.readText() + "\n" + modalsFile.readText()
        assertTrue(overlaySrc.contains("global_protection_off_indicator"))
        assertTrue(overlaySrc.contains("globalAdBlockingEnabled"))
        assertTrue(screenSrc.contains("BrowserScreenModals("))
        assertTrue(screenSrc.contains("globalAdBlockingEnabled = settings.adBlocking"))
        assertTrue(screenSrc.contains("globalPopupBlockingEnabled ="))
        assertTrue(screenSrc.contains("globalRedirectBlockingEnabled ="))
    }

    // 11. Dynamic Find-in-Page observer JS has dedup, debounce, hidden-tab guard, and stop cleanup
    @Test
    fun findInPageObserverScriptsHaveDedupDebounceAndCleanup() {
        val startJs = AdBlockEngine.FIND_IN_PAGE_START_JS
        val stopJs = AdBlockEngine.FIND_IN_PAGE_STOP_JS
        assertTrue(startJs.contains("window.__udmFindObs"))
        assertTrue(startJs.contains("450"))
        assertTrue(startJs.contains("document.hidden"))
        assertTrue(startJs.contains("window.__udmTabActive === false"))
        assertTrue(startJs.contains("window.UDMBridge.onFindDomChanged"))
        assertTrue(stopJs.contains("window.__udmFindObs.disconnect()"))
        assertTrue(stopJs.contains("clearTimeout(window.__udmFindTimer)"))
    }

    // 12 & 13. Background media pauses video + audio; MutationObservers deduped, disconnected, and cleaned up
    @Test
    fun backgroundMediaPauseAndObserverLifecycleAreComplete() {
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("querySelectorAll('video, audio')"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("window.__udmCleanupObservers"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("__udmCosmeticObs"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("__udmDomGuardObs"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("__udmVideoObs"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("__udmFindObs"))

        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("window.__udmDomGuardObs"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("window.__udmSetDomGuardActive"))

        assertTrue(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS.contains("window.__udmVideoObs"))
        assertTrue(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS.contains("window.__udmSetVideoObsActive"))
        assertFalse(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS.contains("cdn.jsdelivr.net"))
        assertFalse(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS.contains("HLS_CDN"))
    }

    // 14. HTTPS fallback NEVER downgrades on ERROR_FAILED_SSL_HANDSHAKE
    @Test
    fun httpsFallbackDoesNotDowngradeOnSslHandshakeError() {
        assertFalse(shouldAttemptHttpFallback("https://secure.example.org/login", WebViewClient.ERROR_FAILED_SSL_HANDSHAKE))
        assertFalse(shouldAttemptHttpFallback("https://secure.example.org/login", WebViewClient.ERROR_HOST_LOOKUP))
        assertFalse(shouldAttemptHttpFallback("https://secure.example.org/login", WebViewClient.ERROR_AUTHENTICATION))
        assertTrue(shouldAttemptHttpFallback("https://plain.example.org", WebViewClient.ERROR_CONNECT))
        assertTrue(shouldAttemptHttpFallback("https://plain.example.org", WebViewClient.ERROR_TIMEOUT))
        assertFalse(shouldAttemptHttpFallback("http://plain.example.org", WebViewClient.ERROR_CONNECT))
    }

    // 15. isCompatProtectedUrl avoids false-positive substring matches while preserving real auth/payment flows
    @Test
    fun compatProtectedUrlUsesSafeTokenBoundaries() {
        assertFalse(AdBlockThreatDetector.isCompatProtectedUrl("https://blog.example.org/author/jane-doe"))
        assertFalse(AdBlockThreatDetector.isCompatProtectedUrl("https://docs.example.org/authority/guide"))
        assertFalse(AdBlockThreatDetector.isCompatProtectedUrl("https://news.example.org/play-review"))

        assertTrue(AdBlockThreatDetector.isCompatProtectedUrl("https://example.org/oauth/authorize"))
        assertTrue(AdBlockThreatDetector.isCompatProtectedUrl("https://example.org/login"))
        assertTrue(AdBlockThreatDetector.isCompatProtectedUrl("https://example.org/checkout"))
        assertTrue(AdBlockThreatDetector.isCompatProtectedUrl("https://accounts.google.com/ServiceLogin"))
        assertTrue(AdBlockThreatDetector.isCompatProtectedUrl("https://shop.example.org/order?pay=1"))
        assertTrue(AdBlockThreatDetector.isCompatProtectedUrl("https://js.stripe.com/v3/"))
    }
}
