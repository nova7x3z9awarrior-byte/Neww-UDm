package com.example.download

import com.example.browser.AdBlockEngine
import com.example.browser.RedirectProtectionEngine
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.browser.NavigationInitiation
import com.example.browser.RedirectNavigationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AuditAndDuplicateFixesTest {

    @Test
    fun sanitizeFileNameBlocksTraversalControlCharsAndOversizeNames() {
        assertTrue(DownloadHelpers.sanitizeFileName("..").startsWith("download_"))
        assertTrue(DownloadHelpers.sanitizeFileName(".").startsWith("download_"))
        assertEquals("a_b_c.mp4", DownloadHelpers.sanitizeFileName("a\u0000b\nc.mp4"))
        val veryLong = "a".repeat(300) + ".mp4"
        val trimmed = DownloadHelpers.sanitizeFileName(veryLong)
        assertTrue(trimmed.toByteArray(Charsets.UTF_8).size <= 240)
        assertTrue(trimmed.endsWith(".mp4"))
    }

    @Test
    fun suggestRenamedFileNameAppendsIncrementingCopySuffix() {
        val existing = setOf("video.mp4", "video (1).mp4")
        assertEquals("video (2).mp4", DownloadHelpers.suggestRenamedFileName("video.mp4", existing))
        assertEquals("video (2).mp4", DownloadHelpers.suggestRenamedFileName("video (1).mp4", existing))
        assertEquals("other.mp4", DownloadHelpers.suggestRenamedFileName("other.mp4", existing))
    }

    @Test
    fun playlistSubUrlGuardAllowsSameHostAndBlocksCrossHostPrivateAddresses() {
        assertFalse(
            DownloadHelpers.isDisallowedPlaylistSubUrl(
                "http://127.0.0.1:8080/seg1.ts",
                "http://127.0.0.1:8080/master.m3u8"
            )
        )
        assertTrue(
            DownloadHelpers.isDisallowedPlaylistSubUrl(
                "http://127.0.0.1:9000/secret",
                "https://cdn.example.com/master.m3u8"
            )
        )
        assertTrue(
            DownloadHelpers.isDisallowedPlaylistSubUrl(
                "http://169.254.169.254/latest/meta-data/",
                "https://cdn.example.com/master.m3u8"
            )
        )
        assertTrue(
            DownloadHelpers.isDisallowedPlaylistSubUrl(
                "file:///etc/passwd",
                "https://cdn.example.com/master.m3u8"
            )
        )
        assertFalse(
            DownloadHelpers.isDisallowedPlaylistSubUrl(
                "https://edge.example.com/seg1.m4s",
                "https://cdn.example.com/manifest.mpd"
            )
        )
    }

    @Test
    fun hlsOrDashUrlDetectsMpdAndIgnoresFragments() {
        assertTrue(DownloadHelpers.isHlsOrDashUrl("https://example.com/stream.mpd?token=1#t=10"))
        assertTrue(DownloadHelpers.isHlsOrDashUrl("https://example.com/stream.m3u8#frag"))
        assertFalse(DownloadHelpers.isHlsOrDashUrl("https://example.com/video.mp4"))
    }

    @Test
    fun deriveOriginFormatsStandardAndCustomPorts() {
        assertEquals("https://example.com", DownloadHelpers.deriveOrigin("https://example.com/a/b?c=1"))
        assertEquals("http://example.com:8080", DownloadHelpers.deriveOrigin("http://example.com:8080/page"))
        assertEquals(null, DownloadHelpers.deriveOrigin("ftp://example.com/file"))
    }

    @Test
    fun redirectReputationCacheDoesNotPoisonOtherPathsOnSameHost() {
        val app = RuntimeEnvironment.getApplication()
        val adBlock = AdBlockEngine(app)
        val engine = RedirectProtectionEngine(adBlock)
        val enabled = adBlock.enabledSet(com.example.data.preferences.DEFAULT_FILTER_LISTS)

        val mp4Decision = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "t1",
                sourceUrl = "https://news.example.org/article",
                destinationUrl = "https://unknown-host.test/clip.mp4",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                isServerRedirect = false,
                initiationMethod = NavigationInitiation.JS_OPEN
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            blockedRedirectPairs = emptyMap(),
            allowedRedirectDomains = emptyList(),
            blockedRedirectDomains = emptyList(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = enabled
        )
        val pageDecision = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "t1",
                sourceUrl = "https://news.example.org/article",
                destinationUrl = "https://unknown-host.test/landing-offer",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = false,
                isServerRedirect = false,
                initiationMethod = NavigationInitiation.JS_OPEN
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            blockedRedirectPairs = emptyMap(),
            allowedRedirectDomains = emptyList(),
            blockedRedirectDomains = emptyList(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = enabled
        )
        // Confirm the unrequested HTML redirect isn't auto-allowed just because /clip.mp4 was checked first
        assertFalse(
            mp4Decision.triggeredSignals.contains("cdn_download_destination") &&
                pageDecision.triggeredSignals.contains("cdn_download_destination")
        )
    }
}
