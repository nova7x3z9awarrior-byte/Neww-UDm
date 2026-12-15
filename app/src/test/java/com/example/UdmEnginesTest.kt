package com.example

import com.example.browser.AdBlockEngine
import com.example.browser.BlockVerdict
import com.example.browser.DetectedMediaItem
import com.example.browser.MediaCategory
import com.example.browser.MediaExtractorEngine
import com.example.data.preferences.SettingsRepository
import com.example.download.DownloadEngine
import com.example.ui.TabNavigationLogic
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UdmEnginesTest {

    @Test
    fun adBlockEngine_blocksAdsTrackersPopupsAndRespectsAllowlist() {
        val engine = AdBlockEngine()

        assertEquals(
            BlockVerdict.BLOCK_AD,
            engine.evaluateRequest("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "example.com", true, false, emptyList())
        )
        assertEquals(
            BlockVerdict.BLOCK_TRACKER,
            engine.evaluateRequest("https://www.google-analytics.com/analytics.js", "example.com", true, false, emptyList())
        )
        assertEquals(
            BlockVerdict.BLOCK_POPUP,
            engine.evaluateRequest("https://c1.popads.net/pop.js", "example.com", true, false, emptyList())
        )
        assertEquals(
            BlockVerdict.ALLOW,
            engine.evaluateRequest("https://cdn.example.com/movie-1080p.mp4", "example.com", true, false, emptyList())
        )
        // Allowed site bypass
        assertEquals(
            BlockVerdict.ALLOW,
            engine.evaluateRequest("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "trusted.com", true, false, listOf("trusted.com"))
        )
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("udm-collapsed-ad"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("collapseEmptyParents"))
    }

    @Test
    fun adBlockEngine_detectsCrossDomainRedirect() {
        val engine = AdBlockEngine()
        assertFalse(engine.isCrossDomainRedirect("https://sub1.example.com/watch", "https://cdn.example.com/player"))
        assertTrue(engine.isCrossDomainRedirect("https://example.com/watch", "https://spam-redirect.net/offer"))
    }

    @Test
    fun mediaExtractor_capturesStreamsIgnoresSegmentsAndSortsLargestBestFirst() {
        val extractor = MediaExtractorEngine { OkHttpClient() }
        extractor.inspectNetworkRequest(
            tabId = "tab1",
            url = "https://cdn.example.com/stream/master.m3u8",
            pageUrl = "https://example.com/video",
            headers = mapOf("Referer" to "https://example.com/video")
        )
        // Segment should be suppressed when HLS manifest is already present
        extractor.inspectNetworkRequest(
            tabId = "tab1",
            url = "https://cdn.example.com/stream/seg-001.ts",
            pageUrl = "https://example.com/video",
            headers = emptyMap()
        )
        val items = extractor.getMediaForTab("tab1")
        assertEquals(1, items.size)
        assertEquals(MediaCategory.VIDEO, items.first().category)
        assertTrue(items.first().isHls)

        val unsorted = listOf(
            DetectedMediaItem("1", "clip_360p.mp4", "https://a/360", "", MediaCategory.VIDEO, "MP4", "360p", sizeBytes = 12_000_000L),
            DetectedMediaItem("2", "movie_1080p.mp4", "https://a/1080", "", MediaCategory.VIDEO, "MP4", "1080p", sizeBytes = 1_500_000_000L),
            DetectedMediaItem("3", "movie_720p.mp4", "https://a/720", "", MediaCategory.VIDEO, "MP4", "720p", sizeBytes = 450_000_000L)
        )
        val sorted = MediaExtractorEngine.sortDetectedMedia(unsorted)
        assertEquals(listOf("2", "3", "1"), sorted.map { it.id })

        val hlsUnsorted = listOf(
            DetectedMediaItem("a", "v_480p.mp4", "https://a/480.m3u8", "", MediaCategory.VIDEO, "HLS", "480p", bandwidth = 900_000L, isHls = true),
            DetectedMediaItem("b", "v_1080p.mp4", "https://a/1080.m3u8", "", MediaCategory.VIDEO, "HLS", "1080p", bandwidth = 4_500_000L, isHls = true),
            DetectedMediaItem("c", "v_720p.mp4", "https://a/720.m3u8", "", MediaCategory.VIDEO, "HLS", "720p", bandwidth = 2_200_000L, isHls = true)
        )
        assertEquals(listOf("b", "c", "a"), MediaExtractorEngine.sortDetectedMedia(hlsUnsorted).map { it.id })
    }

    @Test
    fun tabNavigationLogic_closesAndStepsSequentiallyWithoutLoops() {
        val tenTabs = (1..10).map { "t$it" }

        // Close Tab 10 (last) -> Activate Tab 9
        val (after10, activeAfter10) = TabNavigationLogic.resolveTabAfterClose(tenTabs, "t10", "t10")
        assertEquals(9, after10.size)
        assertEquals("t9", activeAfter10)

        // Close Tab 3 (middle) -> Activate Tab 4
        val (after3, activeAfter3) = TabNavigationLogic.resolveTabAfterClose(tenTabs, "t3", "t3")
        assertEquals(9, after3.size)
        assertEquals("t4", activeAfter3)

        // Close Tab 1 (first) -> Activate Tab 2
        val (after1, activeAfter1) = TabNavigationLogic.resolveTabAfterClose(tenTabs, "t1", "t1")
        assertEquals(9, after1.size)
        assertEquals("t2", activeAfter1)

        // Close sole tab -> returns empty + null
        val (afterSole, activeAfterSole) = TabNavigationLogic.resolveTabAfterClose(listOf("t1"), "t1", "t1")
        assertTrue(afterSole.isEmpty())
        assertNull(activeAfterSole)

        // Sequential Back Navigation: Tab 4 exhausted -> Tab 5 -> Tab 3 -> Tab 2 -> Tab 1 -> null (no loop)
        val fiveTabs = listOf("t1", "t2", "t3", "t4", "t5")
        val exhausted = mutableSetOf("t4")
        val step1 = TabNavigationLogic.resolveNextTabOnBack(fiveTabs, "t4", exhausted)
        assertEquals("t5", step1)

        exhausted.add("t5")
        val step2 = TabNavigationLogic.resolveNextTabOnBack(fiveTabs, "t5", exhausted)
        assertEquals("t3", step2)

        exhausted.add("t3")
        val step3 = TabNavigationLogic.resolveNextTabOnBack(fiveTabs, "t3", exhausted)
        assertEquals("t2", step3)

        exhausted.add("t2")
        val step4 = TabNavigationLogic.resolveNextTabOnBack(fiveTabs, "t2", exhausted)
        assertEquals("t1", step4)

        exhausted.add("t1")
        val step5 = TabNavigationLogic.resolveNextTabOnBack(fiveTabs, "t1", exhausted)
        assertNull(step5)
    }

    @Test
    fun settingsAndDownloadHelpers_parseCorrectly() {
        assertEquals(1024L * 1024L, SettingsRepository.parseSizeBytes("1 MB"))
        assertEquals(512L * 1024L, SettingsRepository.parseSizeBytes("512 KB"))
        assertEquals(0L, SettingsRepository.parseSpeedLimitBytes("Unlimited"))
        assertEquals(5L * 1024L * 1024L, SettingsRepository.parseSpeedLimitBytes("5 MB/s"))
        assertEquals("movie.mp4", DownloadEngine.inferFileName("https://cdn.example.com/hls/movie.m3u8?token=abc", true))
        assertEquals("Video", DownloadEngine.resolveCategoryForFile("clip.mp4"))
        assertEquals("Audio", DownloadEngine.resolveCategoryForFile("track.mp3"))
        assertEquals("Images", DownloadEngine.resolveCategoryForFile("photo.png"))
        assertEquals("Documents", DownloadEngine.resolveCategoryForFile("doc.pdf"))
        assertEquals("Compressed", DownloadEngine.resolveCategoryForFile("archive.zip"))
        assertEquals("Apps", DownloadEngine.resolveCategoryForFile("installer.apk"))
        assertEquals("Others", DownloadEngine.resolveCategoryForFile("data.bin"))
        assertEquals("Download/UDM/Video", DownloadEngine.resolveCategorizedFolder("Download/UDM", "movie.mkv"))
        assertEquals("Download/UDM/Audio", DownloadEngine.resolveCategorizedFolder("Download/UDM", "song.m4a"))
        assertEquals("My Movie 1080p.mp4", DownloadEngine.cleanSmartFileName("My%20Movie+1080p.mp4"))

        val adBlock = AdBlockEngine()
        assertTrue(adBlock.totalRuleCount > 150)
        assertTrue(adBlock.isPopupOrAdNavigation("https://c1.popads.net/pop.js"))
        assertFalse(adBlock.isPopupOrAdNavigation("https://www.google.com/search?q=android"))
    }
}
