package com.example

import com.example.browser.AdBlockEngine
import com.example.browser.BlockVerdict
import com.example.browser.DetectedMediaItem
import com.example.browser.MediaCategory
import com.example.browser.MediaExtractorEngine
import com.example.browser.NavigationInitiation
import com.example.browser.NavigationVerdict
import com.example.browser.RedirectAction
import com.example.browser.RedirectCategory
import com.example.browser.RedirectNavigationContext
import com.example.browser.RedirectProtectionEngine
import com.example.browser.ResourceType
import com.example.browser.SearchSuggestionService
import com.example.data.preferences.DEFAULT_FILTER_LISTS
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.SettingsRepository
import com.example.download.DownloadEngine
import com.example.download.HlsMuxer
import com.example.ui.TabNavigationLogic
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
            BlockVerdict.BLOCK_AD,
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
        assertTrue(adBlock.totalRuleCount > 350)
        assertTrue(adBlock.isPopupOrAdNavigation("https://c1.popads.net/pop.js"))
        assertTrue(adBlock.isPopupOrAdNavigation("https://pl2451234.profitabledisplaynetwork.com/abc123def4567890/invoke.js"))
        assertTrue(adBlock.isPopupOrAdNavigation("https://random-cdn.example/apu.php?zoneid=991"))
        assertFalse(adBlock.isPopupOrAdNavigation("https://www.google.com/search?q=android"))
        assertTrue(adBlock.isSearchEngineHost("https://www.google.com.pk/search?q=udm"))
        assertTrue(adBlock.isSearchEngineHost("https://search.brave.com/search?q=udm"))
        assertTrue(adBlock.isSearchClickRedirect("https://www.bing.com/ck/a?u=a1aHR0cHM6Ly9leGFtcGxlLmNvbQ"))
        assertTrue(adBlock.isSearchClickRedirect("https://duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com"))
        assertFalse(adBlock.isSearchClickRedirect("https://www.google.com/aclk?sa=l&ai=123"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("createDummyWindow"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("lockWindowOpen"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("HTMLAnchorElement.prototype.click"))
        assertFalse(AdBlockEngine.EARLY_SHIELD_JS.contains("preventDefault"))
        assertTrue(AdBlockEngine.QUICK_FIXES_JS.contains("isAdBlockActive"))
    }

    @Test
    fun filterLists_allElevenBuiltInListsWorkAndToggleIndependently() {
        val engine = AdBlockEngine()
        assertEquals(11, DEFAULT_FILTER_LISTS.size)
        AdBlockEngine.ALL_LIST_IDS.forEach { listId ->
            assertTrue("Expected positive rule count for $listId", engine.ruleCountFor(listId) > 0)
        }

        // EasyList toggle
        val noEasylist = AdBlockEngine.ALL_LIST_IDS - AdBlockEngine.LIST_EASYLIST
        assertEquals(
            BlockVerdict.ALLOW,
            engine.evaluateRequest("https://aax.amazon-adsystem.com/banner.js", "example.com", true, false, emptyList(), noEasylist)
        )
        assertEquals(
            BlockVerdict.BLOCK_AD,
            engine.evaluateRequest("https://aax.amazon-adsystem.com/banner.js", "example.com", true, false, emptyList(), setOf(AdBlockEngine.LIST_EASYLIST))
        )

        // uBlock Origin filters toggle
        assertEquals(
            BlockVerdict.ALLOW,
            engine.evaluateRequest("https://popcash.net/script.js", "example.com", true, false, emptyList(), emptySet())
        )
        assertEquals(
            BlockVerdict.BLOCK_AD,
            engine.evaluateRequest("https://popcash.net/script.js", "example.com", true, false, emptyList(), setOf(AdBlockEngine.LIST_UBLOCK_FILTERS))
        )

        // EasyPrivacy toggle
        assertEquals(
            BlockVerdict.BLOCK_TRACKER,
            engine.evaluateRequest("https://static.hotjar.com/c/hotjar.js", "example.com", true, false, emptyList(), setOf(AdBlockEngine.LIST_EASYPRIVACY))
        )
        assertEquals(
            BlockVerdict.ALLOW,
            engine.evaluateRequest("https://static.hotjar.com/c/hotjar.js", "example.com", true, false, emptyList(), emptySet())
        )

        // uBlock Origin privacy + URL tracking param stripping
        assertEquals(
            BlockVerdict.BLOCK_TRACKER,
            engine.evaluateRequest("https://connect.facebook.net/en_US/fbevents.js", "example.com", true, false, emptyList(), setOf(AdBlockEngine.LIST_UBLOCK_PRIVACY))
        )
        val dirtyUrl = "https://news.example.com/article?id=42&utm_source=x&fbclid=abc123&gclid=xyz#top"
        assertEquals(
            "https://news.example.com/article?id=42#top",
            engine.stripTrackingParams(dirtyUrl, setOf(AdBlockEngine.LIST_UBLOCK_PRIVACY))
        )
        assertEquals(
            dirtyUrl,
            engine.stripTrackingParams(dirtyUrl, emptySet())
        )

        // uBlock Origin badware toggle
        assertEquals(
            BlockVerdict.BLOCK_AD,
            engine.evaluateRequest("https://coinhive.com/lib/miner.js", "example.com", true, false, emptyList(), setOf(AdBlockEngine.LIST_UBLOCK_BADWARE))
        )
        assertEquals(
            BlockVerdict.ALLOW,
            engine.evaluateRequest("https://coinhive.com/lib/miner.js", "example.com", true, false, emptyList(), emptySet())
        )

        // uBlock Origin unbreak & quick fixes let essential domains through
        assertEquals(
            BlockVerdict.ALLOW,
            engine.evaluateRequest("https://fonts.googleapis.com/css2?family=Inter", "example.com", true, false, emptyList(), AdBlockEngine.ALL_LIST_IDS)
        )
        assertEquals(
            BlockVerdict.ALLOW,
            engine.evaluateRequest("https://www.reddit.com/r/android", "example.com", true, false, emptyList(), AdBlockEngine.ALL_LIST_IDS)
        )

        // HaGeZi Pro trackers and telemetry toggle
        assertEquals(
            BlockVerdict.BLOCK_TRACKER,
            engine.evaluateRequest("https://app-measurement.com/analytics", "example.com", true, false, emptyList(), setOf(AdBlockEngine.LIST_HAGEZI_PRO))
        )
        assertEquals(
            BlockVerdict.ALLOW,
            engine.evaluateRequest("https://app-measurement.com/analytics", "example.com", true, false, emptyList(), emptySet())
        )

        // Expanded lists: AdGuard Mobile, Peter Lowe, uBlock Annoyances
        assertEquals(
            BlockVerdict.BLOCK_AD,
            engine.evaluateRequest("https://ads.applovin.com/sdk.js", "example.com", true, false, emptyList(), setOf(AdBlockEngine.LIST_ADGUARD_MOBILE))
        )
        assertEquals(
            BlockVerdict.BLOCK_AD,
            engine.evaluateRequest("https://stats.g.doubleclick.net/r/collect", "example.com", true, false, emptyList(), setOf(AdBlockEngine.LIST_PETER_LOWE))
        )
        assertTrue(engine.cosmeticCssFor("example.com", setOf(AdBlockEngine.LIST_UBLOCK_ANNOYANCES)).contains("newsletter"))
    }

    @Test
    fun filterEngine_evaluatesNavigationCosmeticCssAndResourceTypesPurelyByFilters() {
        val engine = AdBlockEngine()

        // Pure filter-driven navigation: allows normal cross-site link clicks & photo links
        assertEquals(
            NavigationVerdict.ALLOW,
            engine.evaluateNavigation(
                targetUrl = "https://cdn.example-mirror.org/watch/123",
                pageUrl = "https://movies-site.example/post",
                isNewWindow = false,
                hasGesture = false,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ASK_ME
            )
        )

        // Blocks badware/ad-gate link even on direct click
        assertEquals(
            NavigationVerdict.BLOCK,
            engine.evaluateNavigation(
                targetUrl = "https://adf.ly/12345",
                pageUrl = "https://movies-site.example/post",
                isNewWindow = false,
                hasGesture = true,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ASK_ME
            )
        )

        // Blocks ad popups even when triggered inside a user click gesture
        assertEquals(
            NavigationVerdict.BLOCK,
            engine.evaluateNavigation(
                targetUrl = "https://c1.popads.net/popunder?zoneid=99",
                pageUrl = "https://movies-site.example/post",
                isNewWindow = true,
                hasGesture = true,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ASK_ME
            )
        )

        // Unsolicited non-ad script popup asks under ASK_ME, blocks under ALWAYS_BLOCK, allows under ALWAYS_ALLOW
        assertEquals(
            NavigationVerdict.ASK,
            engine.evaluateNavigation(
                targetUrl = "https://unknown-site.org/window",
                pageUrl = "https://movies-site.example/post",
                isNewWindow = true,
                hasGesture = false,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ASK_ME
            )
        )
        assertEquals(
            NavigationVerdict.BLOCK,
            engine.evaluateNavigation(
                targetUrl = "https://unknown-site.org/window",
                pageUrl = "https://movies-site.example/post",
                isNewWindow = true,
                hasGesture = false,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ALWAYS_BLOCK
            )
        )

        // Cosmetic CSS built dynamically from active filter lists
        val easyCss = engine.cosmeticCssFor("example.com", setOf(AdBlockEngine.LIST_EASYLIST))
        assertTrue(easyCss.contains(".adsbygoogle"))
        val uboCss = engine.cosmeticCssFor("example.com", setOf(AdBlockEngine.LIST_UBLOCK_FILTERS))
        assertTrue(uboCss.contains("popup-overlay"))
        assertEquals("", engine.cosmeticCssFor("example.com", emptySet()))

        // Resource type inference
        assertEquals(
            ResourceType.SCRIPT,
            AdBlockEngine.inferResourceType("https://cdn.example/app.js", mapOf("Sec-Fetch-Dest" to "script"), false)
        )
        assertEquals(
            ResourceType.SUBDOCUMENT,
            AdBlockEngine.inferResourceType("https://ad.example/frame.html", mapOf("Sec-Fetch-Dest" to "iframe"), false)
        )

        // Rotating-domain TDS & popunder regex rules + multi-type OR semantics
        assertEquals(
            NavigationVerdict.BLOCK,
            engine.evaluateNavigation(
                targetUrl = "https://a8f3k9.top/afu.php?zoneid=987654",
                pageUrl = "https://movies-site.example/watch",
                isNewWindow = true,
                hasGesture = true,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ASK_ME,
                enabledLists = setOf(AdBlockEngine.LIST_UBLOCK_FILTERS)
            )
        )
        assertEquals(
            BlockVerdict.BLOCK_AD,
            engine.evaluateRequest(
                requestUrl = "https://cdn123.xyz/400/9876543",
                pageHost = "movies-site.example",
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                enabledLists = setOf(AdBlockEngine.LIST_UBLOCK_FILTERS),
                isMainFrame = false,
                resourceType = ResourceType.SCRIPT
            )
        )
        assertEquals(
            NavigationVerdict.BLOCK,
            engine.evaluateNavigation(
                targetUrl = "https://cdn123.xyz/400/9876543",
                pageUrl = "https://movies-site.example/watch",
                isNewWindow = false,
                hasGesture = true,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ALWAYS_ALLOW,
                enabledLists = setOf(AdBlockEngine.LIST_UBLOCK_FILTERS)
            )
        )

        // Early scriptlets (aeld, nowoif, elementsFromPoint, inline trap, dispatchEvent, push-SW blocker)
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("EventTarget.prototype.addEventListener"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("isHijackPopupUrl"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("onTapClassified"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("elementsFromPoint"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("trapInlineEventProp"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("EventTarget.prototype.dispatchEvent"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("serviceWorker"))

        // Intelligent threat scoring catches unknown DGA / TDS / multi-ad-param popunders without false positives
        val dgaThreat = engine.assessThreat(
            targetUrl = "https://x8k2m9q4p1.top/c?zoneid=9911&subid=445&ymid=abc",
            pageUrl = "https://movies-site.example/watch"
        )
        assertTrue(dgaThreat.isHighRisk)
        assertEquals(
            NavigationVerdict.BLOCK,
            engine.evaluateNavigation(
                targetUrl = "https://x8k2m9q4p1.top/c?zoneid=9911&subid=445&ymid=abc",
                pageUrl = "https://movies-site.example/watch",
                isNewWindow = true,
                hasGesture = true,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ASK_ME,
                enabledLists = setOf(AdBlockEngine.LIST_UBLOCK_FILTERS)
            )
        )
        val cleanThreat = engine.assessThreat(
            targetUrl = "https://en.wikipedia.org/wiki/Kotlin_(programming_language)",
            pageUrl = "https://movies-site.example/watch"
        )
        assertFalse(cleanThreat.isHighRisk)

        // Tracker redirect unwrapper extracts clean target destination directly
        assertEquals(
            "https://clean-media.org/watch",
            engine.unwrapRedirectTarget(
                "https://out.tracker.xyz/go?zoneid=123&url=https%3A%2F%2Fclean-media.org%2Fwatch%3Futm_source%3Dref"
            )
        )
        assertEquals(
            null,
            engine.unwrapRedirectTarget("https://www.google.com/url?url=https%3A%2F%2Fclean-media.org")
        )

        // Rapid multi-hop redirect chain detection catches 3 rapid hops in < 2.5s without real user tap
        val t0 = 1_000_000L
        assertFalse(engine.recordAndCheckRapidRedirectChain("tab1", "https://site.com/home", "https://hop1.net/r", hasExplicitLinkTap = false, nowMs = t0))
        assertFalse(engine.recordAndCheckRapidRedirectChain("tab1", "https://hop1.net/r", "https://hop2.org/c", hasExplicitLinkTap = false, nowMs = t0 + 300L))
        assertTrue(engine.recordAndCheckRapidRedirectChain("tab1", "https://hop2.org/c", "https://hop3.io/offer", hasExplicitLinkTap = false, nowMs = t0 + 600L))
        assertFalse(engine.recordAndCheckRapidRedirectChain("tab1", "https://hop3.io/offer", "https://chosen.org/video", hasExplicitLinkTap = true, nowMs = t0 + 900L))
    }

    @Test
    fun browserProtectionEngine_modesSubFramesCompatibilityAndOfflineCacheWork() {
        val tempCache = Files.createTempDirectory("udm_filter_cache_test").toFile()
        try {
            val engine = AdBlockEngine(cacheDirOverride = tempCache)

            // 1. Sub-frame ad & malicious iframe blocking vs legitimate embeds
            assertEquals(
                BlockVerdict.BLOCK_AD,
                engine.evaluateRequest(
                    requestUrl = "https://googleads.g.doubleclick.net/pagead/ads",
                    pageHost = "news-portal.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    isMainFrame = false,
                    resourceType = ResourceType.SUBDOCUMENT,
                    protectionMode = ProtectionMode.STANDARD
                )
            )

            // 2. CAPTCHA & Payment gateways remain allowed even in STRICT mode
            val compatUrls = listOf(
                "https://www.recaptcha.net/recaptcha/api2/anchor?k=123",
                "https://newassets.hcaptcha.com/captcha/v1/challenge",
                "https://challenges.cloudflare.com/turnstile/v0/api.js",
                "https://checkout.stripe.com/c/pay/cs_test_123",
                "https://www.paypal.com/checkoutnow?token=abc",
                "https://checkout.razorpay.com/v1/checkout.js",
                "https://accounts.google.com/o/oauth2/v2/auth?client_id=xyz",
                "https://login.microsoftonline.com/common/oauth2/authorize"
            )
            compatUrls.forEach { url ->
                assertEquals(
                    "Subdocument/request should be allowed for $url",
                    BlockVerdict.ALLOW,
                    engine.evaluateRequest(
                        requestUrl = url,
                        pageHost = "shop.example.org",
                        adBlockingEnabled = true,
                        siteDisabled = false,
                        allowedSites = emptyList(),
                        isMainFrame = false,
                        resourceType = ResourceType.SUBDOCUMENT,
                        protectionMode = ProtectionMode.STRICT
                    )
                )
                assertEquals(
                    "Navigation should be allowed for $url",
                    NavigationVerdict.ALLOW,
                    engine.evaluateNavigation(
                        targetUrl = url,
                        pageUrl = "https://shop.example.org/cart",
                        isNewWindow = true,
                        hasGesture = true,
                        adBlockingEnabled = true,
                        siteDisabled = false,
                        allowedSites = emptyList(),
                        popupPolicy = PopupPolicy.ALWAYS_BLOCK,
                        protectionMode = ProtectionMode.STRICT
                    )
                )
            }

            // 3. Video, audio, subtitles, and normal file downloads remain allowed
            listOf(
                "https://cdn.stream.org/video/1080p/master.m3u8?token=123",
                "https://cdn.stream.org/subtitles/en.vtt",
                "https://cdn.stream.org/audio/track.m4a",
                "https://downloads.vendor.org/files/app-release.apk"
            ).forEach { mediaOrDownload ->
                assertEquals(
                    BlockVerdict.ALLOW,
                    engine.evaluateRequest(
                        requestUrl = mediaOrDownload,
                        pageHost = "downloads.vendor.org",
                        adBlockingEnabled = true,
                        siteDisabled = false,
                        allowedSites = emptyList(),
                        isMainFrame = false,
                        resourceType = ResourceType.OTHER,
                        protectionMode = ProtectionMode.STRICT
                    )
                )
            }

            // 4. Fake download redirect button / aggressive ad param trap blocked in STRICT & STANDARD
            assertEquals(
                NavigationVerdict.BLOCK,
                engine.evaluateNavigation(
                    targetUrl = "https://q9z4k2m1p7.top/afu.php?zoneid=40123",
                    pageUrl = "https://files-host.org/download",
                    isNewWindow = true,
                    hasGesture = true,
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    popupPolicy = PopupPolicy.ASK_ME,
                    protectionMode = ProtectionMode.STANDARD
                )
            )

            // Medium-score suspicious redirect (score ~45) passes Standard without false positive, caught by Strict
            val mediumSuspicious = "https://z7m2k9p4q1.top/promo"
            assertEquals(
                NavigationVerdict.ALLOW,
                engine.evaluateNavigation(
                    targetUrl = mediumSuspicious,
                    pageUrl = "https://site.org/post",
                    isNewWindow = false,
                    hasGesture = false,
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    popupPolicy = PopupPolicy.ASK_ME,
                    protectionMode = ProtectionMode.STANDARD
                )
            )
            assertEquals(
                NavigationVerdict.BLOCK,
                engine.evaluateNavigation(
                    targetUrl = mediumSuspicious,
                    pageUrl = "https://site.org/post",
                    isNewWindow = false,
                    hasGesture = false,
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    popupPolicy = PopupPolicy.ASK_ME,
                    protectionMode = ProtectionMode.STRICT
                )
            )

            // 5. Unsolicited tabs under Strict vs Standard ASK_ME vs Disabled
            assertEquals(
                NavigationVerdict.BLOCK,
                engine.evaluateNavigation(
                    targetUrl = "https://random-new-tab.org/landing",
                    pageUrl = "https://site.org/post",
                    isNewWindow = true,
                    hasGesture = false,
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    popupPolicy = PopupPolicy.ASK_ME,
                    protectionMode = ProtectionMode.STRICT
                )
            )
            assertEquals(
                NavigationVerdict.ALLOW,
                engine.evaluateNavigation(
                    targetUrl = "https://c1.popads.net/pop.js",
                    pageUrl = "https://site.org/post",
                    isNewWindow = true,
                    hasGesture = false,
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    popupPolicy = PopupPolicy.ALWAYS_BLOCK,
                    protectionMode = ProtectionMode.DISABLED
                )
            )
            assertEquals("", engine.cosmeticCssFor("site.org", AdBlockEngine.ALL_LIST_IDS, ProtectionMode.DISABLED))

            // 6. Verdict LRU cache populates & caches repeated checks cleanly
            assertTrue(engine.verdictCacheSize() > 0)
            engine.clearVerdictCache()
            assertEquals(0, engine.verdictCacheSize())

            // 7. Offline filter cache persistence & reload
            assertTrue(engine.saveRulesToOfflineCache(AdBlockEngine.LIST_EASYLIST, "||cached-offline-ad.example^"))
            val reloaded = AdBlockEngine(cacheDirOverride = tempCache)
            assertEquals(
                BlockVerdict.BLOCK_AD,
                reloaded.evaluateRequest(
                    requestUrl = "https://sub.cached-offline-ad.example/banner.js",
                    pageHost = "news.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList()
                )
            )
            assertTrue(reloaded.filterUpdateState.value.lastUpdatedMs > 0L)
        } finally {
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun secondStageAudit_redirectChainsCosmeticsParsingCacheResilienceAndConcurrency() {
        val tempCache = Files.createTempDirectory("udm_audit_test").toFile()
        try {
            val engine = AdBlockEngine(cacheDirOverride = tempCache)

            // 1. Two-hop server/threat rapid redirect chain vs clean redirect + multi-part eTLD+1
            val t = 2_000_000L
            assertFalse(
                engine.recordAndCheckRapidRedirectChain(
                    tabId = "tabA",
                    fromUrl = "https://site.co.uk/article",
                    toUrl = "https://hop1.com.pk/step1",
                    hasExplicitLinkTap = false,
                    nowMs = t,
                    isServerRedirect = true,
                    threatScore = 0
                )
            )
            assertTrue(
                engine.recordAndCheckRapidRedirectChain(
                    tabId = "tabA",
                    fromUrl = "https://hop1.com.pk/step1",
                    toUrl = "https://hop2.xyz/offer",
                    hasExplicitLinkTap = false,
                    nowMs = t + 400L,
                    isServerRedirect = true,
                    threatScore = 0
                )
            )
            assertFalse(
                engine.recordAndCheckRapidRedirectChain(
                    tabId = "tabB",
                    fromUrl = "https://site.co.uk/article",
                    toUrl = "https://partner1.org/info",
                    hasExplicitLinkTap = false,
                    nowMs = t,
                    isServerRedirect = false,
                    threatScore = 0
                )
            )
            assertFalse(
                engine.recordAndCheckRapidRedirectChain(
                    tabId = "tabB",
                    fromUrl = "https://partner1.org/info",
                    toUrl = "https://partner2.org/details",
                    hasExplicitLinkTap = false,
                    nowMs = t + 400L,
                    isServerRedirect = false,
                    threatScore = 0
                )
            )
            assertEquals("news.co.uk", engine.extractBaseDomain("sub.news.co.uk"))
            assertEquals("daraz.com.pk", engine.extractBaseDomain("shop.daraz.com.pk"))

            // 2-3. Legitimate subframes (Vimeo / YouTube) vs ad subframes
            assertEquals(
                BlockVerdict.ALLOW,
                engine.evaluateRequest(
                    requestUrl = "https://player.vimeo.com/video/123456",
                    pageHost = "tutorial.example.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    isMainFrame = false,
                    resourceType = ResourceType.SUBDOCUMENT,
                    protectionMode = ProtectionMode.STRICT
                )
            )
            assertEquals(
                BlockVerdict.BLOCK_AD,
                engine.evaluateRequest(
                    requestUrl = "https://ads.exoclick.com/iframe.php?id=99",
                    pageHost = "tutorial.example.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    isMainFrame = false,
                    resourceType = ResourceType.SUBDOCUMENT,
                    protectionMode = ProtectionMode.STANDARD
                )
            )

            // 4-5. EARLY_SHIELD_JS includes form.submit guard, iframe DOM guard, eTLD+1 & compat bypass
            assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("HTMLFormElement.prototype.submit"))
            assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("node.tagName === 'IFRAME'"))
            assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("isSameBaseDomain"))
            assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("co\\.uk"))
            assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("accounts\\.google\\."))

            // 6. Network-level filtering covers IMAGE and XHR in addition to SCRIPT and SUBDOCUMENT
            assertEquals(
                BlockVerdict.BLOCK_TRACKER,
                engine.evaluateRequest(
                    requestUrl = "https://www.google-analytics.com/pixel.gif",
                    pageHost = "shop.example.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    isMainFrame = false,
                    resourceType = ResourceType.IMAGE
                )
            )
            assertEquals(
                BlockVerdict.BLOCK_TRACKER,
                engine.evaluateRequest(
                    requestUrl = "https://www.google-analytics.com/g/collect?v=2",
                    pageHost = "shop.example.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    isMainFrame = false,
                    resourceType = ResourceType.XHR
                )
            )

            // 7. Filter parsing: trailing regex '$', #@#, ~domain##selector, and unsupported rule skipping
            val customRules = """
                ! Comment line
                /\/custom\/unit_end\.js${'$'}/i${'$'}script,third-party
                trusted-blog.com#@#.ad-banner
                ~news-exempt.org##.promo-strip
                trusted-blog.com##.custom-popup-card
                example.com##+js(set, foo, bar)
                example.com#?#.ad:has-text(Sponsored)
                example.com#${'$'}#body { overflow: auto }
            """.trimIndent()
            assertTrue(engine.saveRulesToOfflineCache(AdBlockEngine.LIST_EASYLIST, customRules))

            assertEquals(
                BlockVerdict.BLOCK_AD,
                engine.evaluateRequest(
                    requestUrl = "https://cdn.other.net/custom/unit_end.js",
                    pageHost = "trusted-blog.com",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = setOf(AdBlockEngine.LIST_EASYLIST),
                    isMainFrame = false,
                    resourceType = ResourceType.SCRIPT
                )
            )
            assertEquals(
                BlockVerdict.ALLOW,
                engine.evaluateRequest(
                    requestUrl = "https://cdn.other.net/custom/unit_end.js?v=2",
                    pageHost = "trusted-blog.com",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = setOf(AdBlockEngine.LIST_EASYLIST),
                    isMainFrame = false,
                    resourceType = ResourceType.SCRIPT
                )
            )

            val trustedCss = engine.cosmeticCssFor("trusted-blog.com", setOf(AdBlockEngine.LIST_EASYLIST))
            assertTrue(trustedCss.contains(".custom-popup-card"))
            assertFalse(trustedCss.contains(".ad-banner"))

            val newsCss = engine.cosmeticCssFor("news-exempt.org", setOf(AdBlockEngine.LIST_EASYLIST))
            assertFalse(newsCss.contains(".promo-strip"))
            val otherCss = engine.cosmeticCssFor("other-site.org", setOf(AdBlockEngine.LIST_EASYLIST))
            assertTrue(otherCss.contains(".promo-strip"))

            // 8. Corrupt disk cache auto-cleanup on reload + concurrent snapshot reads/updates
            val corruptFile = File(tempCache, "${AdBlockEngine.LIST_EASYLIST}.txt")
            corruptFile.writeText("<<<corrupt-binary-garbage>>>\n! not a rule")
            val recovered = AdBlockEngine(cacheDirOverride = tempCache)
            assertFalse(corruptFile.exists())
            assertEquals(
                BlockVerdict.BLOCK_AD,
                recovered.evaluateRequest(
                    requestUrl = "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
                    pageHost = "example.com",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList()
                )
            )

            val pool = Executors.newFixedThreadPool(4)
            val err = AtomicReference<Throwable?>(null)
            val latch = CountDownLatch(4)
            repeat(3) { workerIdx ->
                pool.submit {
                    try {
                        repeat(150) { i ->
                            recovered.evaluateRequest(
                                requestUrl = "https://cdn$workerIdx.example.com/res_$i.js",
                                pageHost = "site$workerIdx.org",
                                adBlockingEnabled = true,
                                siteDisabled = false,
                                allowedSites = emptyList()
                            )
                            recovered.cosmeticCssFor("site$workerIdx.org", AdBlockEngine.ALL_LIST_IDS)
                        }
                    } catch (t: Throwable) {
                        err.compareAndSet(null, t)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            pool.submit {
                try {
                    recovered.saveRulesToOfflineCache(AdBlockEngine.LIST_EASYLIST, "||concurrent-ad.example^")
                } catch (t: Throwable) {
                    err.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            pool.shutdown()
            assertNull(err.get())

            // 9. Bounded LRU verdict cache & collision-free keying
            recovered.clearVerdictCache()
            for (i in 0 until 4250) {
                recovered.evaluateRequest(
                    requestUrl = "https://cdn.example.com/asset_$i.png",
                    pageHost = "example.com",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    isMainFrame = false,
                    resourceType = ResourceType.IMAGE
                )
            }
            assertTrue(recovered.verdictCacheSize() <= 4096)
            assertEquals(
                BlockVerdict.ALLOW,
                recovered.evaluateRequest("https://cdn.example.com/a/1.js", "example.com", true, false, emptyList())
            )
            assertEquals(
                BlockVerdict.BLOCK_AD,
                recovered.evaluateRequest("https://cdn.example.com/pagead/1.js", "example.com", true, false, emptyList())
            )

            // 10. Protection modes & site allowlist consistency across layers
            assertEquals(
                BlockVerdict.ALLOW,
                recovered.evaluateRequest(
                    requestUrl = "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
                    pageHost = "allowlisted.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = listOf("allowlisted.org"),
                    protectionMode = ProtectionMode.STRICT
                )
            )
            assertEquals(
                NavigationVerdict.ALLOW,
                recovered.evaluateNavigation(
                    targetUrl = "https://adf.ly/999",
                    pageUrl = "https://allowlisted.org/page",
                    isNewWindow = true,
                    hasGesture = false,
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = listOf("allowlisted.org"),
                    popupPolicy = PopupPolicy.ALWAYS_BLOCK,
                    protectionMode = ProtectionMode.STRICT
                )
            )
        } finally {
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun searchSuggestionService_and_hlsMuxResult_respectEngineAndAudioOnly() {
        val suggestions = SearchSuggestionService { OkHttpClient() }
        assertTrue(suggestions.endpointForEngine("android browser", "Google")!!.contains("suggestqueries.google.com"))
        assertTrue(suggestions.endpointForEngine("android browser", "DuckDuckGo")!!.contains("duckduckgo.com/ac"))
        assertTrue(suggestions.endpointForEngine("android browser", "Brave")!!.contains("search.brave.com/api/suggest"))
        assertTrue(suggestions.endpointForEngine("android browser", "Bing")!!.contains("api.bing.com/osjson.aspx"))
        assertNull(suggestions.endpointForEngine("android browser", "Custom"))
        assertNull(suggestions.endpointForEngine("https://example.com", "Google"))

        val audioMux = HlsMuxer.MuxResult(File("track.m4a"), isMp4Container = true, isAudioOnly = true)
        assertTrue(audioMux.isMp4Container)
        assertTrue(audioMux.isAudioOnly)
    }

    @Test
    fun browserAndSearchNavigation_preservesSearchClicksPopupsAndRedirects() {
        val engine = AdBlockEngine()

        // 1. Search click unwrapping is strictly path-scoped
        assertNull(engine.unwrapSearchClickUrl("https://www.google.com/search?q=https://example.com"))
        assertNull(engine.unwrapSearchClickUrl("https://www.google.com/aclk?sa=l&adurl=https://ads.example"))
        assertEquals(
            "https://kotlinlang.org/docs",
            engine.unwrapSearchClickUrl("https://www.google.com/url?q=https%3A%2F%2Fkotlinlang.org%2Fdocs&sa=U")
        )
        assertEquals(
            "https://developer.android.com/guide",
            engine.unwrapSearchClickUrl("https://duckduckgo.com/l/?uddg=https%3A%2F%2Fdeveloper.android.com%2Fguide")
        )
        assertEquals(
            "https://example.org/page",
            engine.unwrapSearchClickUrl("https://www.bing.com/ck/a?!&&p=1&u=a1aHR0cHM6Ly9leGFtcGxlLm9yZy9wYWdl&ntb=1")
        )

        // 2. $popup rules block unsolicited popups without breaking user same-tab document clicks
        assertEquals(
            NavigationVerdict.ALLOW,
            engine.evaluateNavigation(
                targetUrl = "https://cutt.ly/project-docs",
                pageUrl = "https://news.example.org/post",
                isNewWindow = false,
                hasGesture = true,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ALWAYS_BLOCK,
                protectionMode = ProtectionMode.STANDARD
            )
        )
        assertEquals(
            NavigationVerdict.BLOCK,
            engine.evaluateNavigation(
                targetUrl = "https://cutt.ly/project-docs",
                pageUrl = "https://news.example.org/post",
                isNewWindow = true,
                hasGesture = false,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ALWAYS_BLOCK,
                protectionMode = ProtectionMode.STANDARD
            )
        )
        assertEquals(
            NavigationVerdict.BLOCK,
            engine.evaluateNavigation(
                targetUrl = "https://adf.ly/12345",
                pageUrl = "https://news.example.org/post",
                isNewWindow = false,
                hasGesture = true,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                popupPolicy = PopupPolicy.ALWAYS_BLOCK,
                protectionMode = ProtectionMode.STANDARD
            )
        )

        // 3. Explicit user tap permits a clean 1-hop server redirect while still blocking un-tapped & 3-hop chains
        assertFalse(
            engine.recordAndCheckRapidRedirectChain(
                tabId = "tab-search",
                fromUrl = "https://www.google.com/search?q=docs",
                toUrl = "https://short.example.com/go",
                hasExplicitLinkTap = true,
                nowMs = 1_000L
            )
        )
        assertFalse(
            engine.recordAndCheckRapidRedirectChain(
                tabId = "tab-search",
                fromUrl = "https://short.example.com/go",
                toUrl = "https://docs.example.org/welcome",
                hasExplicitLinkTap = false,
                nowMs = 1_350L,
                isServerRedirect = true,
                threatScore = 0
            )
        )
        // Third distinct domain hop in the same 2.5s window still triggers rapid-chain block
        assertTrue(
            engine.recordAndCheckRapidRedirectChain(
                tabId = "tab-search",
                fromUrl = "https://docs.example.org/welcome",
                toUrl = "https://bounce.tracker.net/hit",
                hasExplicitLinkTap = false,
                nowMs = 1_700L,
                isServerRedirect = true,
                threatScore = 0
            )
        )
        // Un-tapped 2-hop server redirect within 1.5s still triggers block
        assertFalse(
            engine.recordAndCheckRapidRedirectChain(
                tabId = "tab-untapped",
                fromUrl = "https://site.org/article",
                toUrl = "https://hop1.example.net/out",
                hasExplicitLinkTap = false,
                nowMs = 10_000L,
                isServerRedirect = true,
                threatScore = 0
            )
        )
        assertTrue(
            engine.recordAndCheckRapidRedirectChain(
                tabId = "tab-untapped",
                fromUrl = "https://hop1.example.net/out",
                toUrl = "https://hop2.example.org/landing",
                hasExplicitLinkTap = false,
                nowMs = 10_300L,
                isServerRedirect = true,
                threatScore = 0
            )
        )

        // 4. EARLY_SHIELD_JS preserves Shadow DOM / framework search clicks & active-gesture anchor clicks
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("composedPath"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("[role=\"link\"]"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("isUnsolicitedCrossSite = !activeGesture"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("onJsNavigationAttempt"))
        assertFalse(AdBlockEngine.EARLY_SHIELD_JS.contains("var popListenerSigRe = /(window\\\\.open|_blank"))
    }

    @Test
    fun redirectProtectionEngine_coversAll15IntelligentRedirectScenarios() {
        val adBlock = AdBlockEngine()
        val engine = RedirectProtectionEngine(adBlock)
        val allLists = AdBlockEngine.ALL_LIST_IDS

        fun eval(
            tabId: String = "tab1",
            sourceUrl: String = "https://movies-site.example/post",
            destinationUrl: String,
            isMainFrame: Boolean = true,
            isNewWindow: Boolean = false,
            hasUserGesture: Boolean = true,
            isServerRedirect: Boolean = false,
            initiationMethod: NavigationInitiation = NavigationInitiation.LINK_CLICK,
            intendedTargetUrl: String? = null,
            tapType: String = "link",
            inSearchGrace: Boolean = false,
            redirectMode: RedirectProtectionMode = RedirectProtectionMode.STANDARD,
            adMode: ProtectionMode = ProtectionMode.STANDARD,
            popupPolicy: PopupPolicy = PopupPolicy.ASK_ME,
            allowedPairs: Map<String, Set<String>> = emptyMap(),
            timestampMs: Long = 100_000L
        ) = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = tabId,
                sourceUrl = sourceUrl,
                destinationUrl = destinationUrl,
                isMainFrame = isMainFrame,
                isNewWindow = isNewWindow,
                hasUserGesture = hasUserGesture,
                isServerRedirect = isServerRedirect,
                initiationMethod = initiationMethod,
                intendedTargetUrl = intendedTargetUrl,
                tapType = tapType,
                inSearchGrace = inSearchGrace,
                timestampMs = timestampMs
            ),
            redirectMode = redirectMode,
            adProtectionMode = adMode,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = allowedPairs,
            popupPolicy = popupPolicy,
            enabledLists = allLists
        )

        // 1. Normal same-domain navigation -> ALLOW without interruption
        val sameSite = eval(
            sourceUrl = "https://en.wikipedia.org/wiki/Android",
            destinationUrl = "https://en.wikipedia.org/wiki/Kotlin"
        )
        assertEquals(RedirectAction.ALLOW, sameSite.action)
        assertEquals(RedirectCategory.TRUSTED_NORMAL, sameSite.category)

        // 2. Legitimate external cross-domain link clicked by user -> ALLOW without popup
        val cleanExternal = eval(
            sourceUrl = "https://news-blog.example/article",
            destinationUrl = "https://developer.android.com/compose",
            intendedTargetUrl = "https://developer.android.com/compose",
            hasUserGesture = true,
            tapType = "link"
        )
        assertEquals(RedirectAction.ALLOW, cleanExternal.action)

        // 3. Suspicious JavaScript location redirect without gesture + mismatch -> CONFIRM
        engine.recordJsNavigationHint("tab-js", "https://offer-portal.net/promo", "assign", hasGesture = false, nowMs = 1_000L)
        val consumedInit = engine.consumeRecentJsInitiation("tab-js", "https://offer-portal.net/promo", nowMs = 1_200L)
        assertEquals(NavigationInitiation.JS_LOCATION, consumedInit)
        val jsRedirect = eval(
            tabId = "tab-js",
            destinationUrl = "https://offer-portal.net/promo",
            hasUserGesture = false,
            initiationMethod = NavigationInitiation.JS_LOCATION,
            tapType = "passive"
        )
        assertEquals(RedirectAction.CONFIRM, jsRedirect.action)
        assertEquals(RedirectCategory.SUSPICIOUS_REDIRECT, jsRedirect.category)

        // 4. Automatic meta-refresh / auto HTTP redirect to promotional off-site destination -> CONFIRM
        val autoMeta = eval(
            tabId = "tab-meta",
            destinationUrl = "https://mystery-deals.org/claim?step=1",
            hasUserGesture = false,
            initiationMethod = NavigationInitiation.META_REFRESH,
            tapType = ""
        )
        assertEquals(RedirectAction.CONFIRM, autoMeta.action)

        // 5. Advertising redirect -> CONFIRM (and high-risk TDS / confirmed badware -> BLOCK)
        val adRedirect = eval(
            tabId = "tab-ad",
            destinationUrl = "https://outbrain.com/sponsored/story",
            hasUserGesture = true,
            initiationMethod = NavigationInitiation.LINK_CLICK,
            tapType = "link"
        )
        assertEquals(RedirectAction.CONFIRM, adRedirect.action)

        val highRiskAdTds = eval(
            tabId = "tab-tds",
            destinationUrl = "https://c1.popads.net/pop?zoneid=42",
            hasUserGesture = true,
            initiationMethod = NavigationInitiation.LINK_CLICK,
            tapType = "link"
        )
        assertEquals(RedirectAction.BLOCK, highRiskAdTds.action)

        val badware = eval(
            tabId = "tab-bad",
            destinationUrl = "https://coinhive.com/miner",
            hasUserGesture = true,
            initiationMethod = NavigationInitiation.LINK_CLICK
        )
        assertEquals(RedirectAction.BLOCK, badware.action)
        assertEquals(RedirectCategory.HIGHLY_SUSPICIOUS, badware.category)

        // 6. Multi-hop rapid redirect chain (different unrelated domains inside 1.5s) -> CONFIRM / BLOCK
        val baseT = 200_000L
        assertEquals(
            RedirectAction.ALLOW,
            eval(
                tabId = "tab-chain",
                sourceUrl = "https://site.org/post",
                destinationUrl = "https://hop1.example.net/out",
                hasUserGesture = false,
                isServerRedirect = true,
                initiationMethod = NavigationInitiation.HTTP_REDIRECT,
                tapType = "",
                timestampMs = baseT
            ).action
        )
        val hop2 = eval(
            tabId = "tab-chain",
            sourceUrl = "https://hop1.example.net/out",
            destinationUrl = "https://hop2.example.org/landing",
            hasUserGesture = false,
            isServerRedirect = true,
            initiationMethod = NavigationInitiation.HTTP_REDIRECT,
            tapType = "",
            timestampMs = baseT + 300L
        )
        assertTrue(hop2.action == RedirectAction.CONFIRM || hop2.action == RedirectAction.BLOCK)

        // 7. Download button hijack redirect -> Download button opening promotional HTML page -> CONFIRM
        val dlHijack = eval(
            tabId = "tab-dl-hijack",
            sourceUrl = "https://files-hub.example/page",
            destinationUrl = "https://promo-gateway.net/bonus",
            hasUserGesture = true,
            initiationMethod = NavigationInitiation.DOWNLOAD_BUTTON,
            tapType = "download",
            intendedTargetUrl = "https://files-hub.example/dl/archive.zip"
        )
        assertEquals(RedirectAction.CONFIRM, dlHijack.action)
        assertTrue(dlHijack.triggeredSignals.contains("download_button_hijack"))

        // 8. Legitimate download button & CDN redirect -> ALLOW silently
        val dlLegit = eval(
            tabId = "tab-dl-legit",
            sourceUrl = "https://files-hub.example/page",
            destinationUrl = "https://objects.githubusercontent.com/org/repo/releases/app-v2.zip",
            hasUserGesture = true,
            initiationMethod = NavigationInitiation.DOWNLOAD_BUTTON,
            tapType = "download"
        )
        assertEquals(RedirectAction.ALLOW, dlLegit.action)
        assertEquals(RedirectCategory.TRUSTED_NORMAL, dlLegit.category)

        // 9. Google / OAuth / SSO authentication redirect -> ALLOW
        val oauth = eval(
            tabId = "tab-oauth",
            sourceUrl = "https://app.example.org/login",
            destinationUrl = "https://accounts.google.com/o/oauth2/v2/auth?client_id=123",
            isNewWindow = true,
            hasUserGesture = true,
            initiationMethod = NavigationInitiation.JS_OPEN
        )
        assertEquals(RedirectAction.ALLOW, oauth.action)

        // 10. Payment gateway redirect -> ALLOW even across domains
        val payment = eval(
            tabId = "tab-pay",
            sourceUrl = "https://shop.example.org/cart",
            destinationUrl = "https://checkout.stripe.com/c/pay/cs_live_123",
            hasUserGesture = true,
            initiationMethod = NavigationInitiation.FORM_SUBMIT
        )
        assertEquals(RedirectAction.ALLOW, payment.action)

        // 11. Unexpected popup / new-tab navigation -> CONFIRM under ASK_ME, BLOCK under ALWAYS_BLOCK for ad/un-gestured
        val unexpectedPopup = eval(
            tabId = "tab-popup-1",
            destinationUrl = "https://unknown-offer.org/win",
            isNewWindow = true,
            hasUserGesture = false,
            initiationMethod = NavigationInitiation.JS_OPEN,
            tapType = "passive",
            popupPolicy = PopupPolicy.ASK_ME
        )
        assertEquals(RedirectAction.CONFIRM, unexpectedPopup.action)
        val blockedPopup = eval(
            tabId = "tab-popup-2",
            destinationUrl = "https://unknown-offer.org/win",
            isNewWindow = true,
            hasUserGesture = false,
            initiationMethod = NavigationInitiation.JS_OPEN,
            tapType = "passive",
            popupPolicy = PopupPolicy.ALWAYS_BLOCK
        )
        assertEquals(RedirectAction.BLOCK, blockedPopup.action)

        // 12. Block action + 5s per-tab cooldown
        engine.recordBlockedCooldown("tab1", "https://spam-target.net/ad", nowMs = 50_000L, durationMs = 5_000L)
        assertTrue(engine.isWithinBlockCooldown("tab1", "https://sub.spam-target.net/other", nowMs = 52_000L))
        assertFalse(engine.isWithinBlockCooldown("tab1", "https://sub.spam-target.net/other", nowMs = 56_000L))

        // 13. Allow once -> consumes single-use token only once
        engine.issueOneTimeApproval("tab1", "https://external-once.org/path", nowMs = 60_000L)
        assertTrue(engine.consumeOneTimeApproval("tab1", "https://external-once.org/path/", nowMs = 60_500L))
        assertFalse(engine.consumeOneTimeApproval("tab1", "https://external-once.org/path/", nowMs = 60_600L))

        // 14. Always allow persistence pair allows repeated un-gestured JS redirects between those domains
        val pairs = mapOf("movies-site.example" to setOf("partner-cdn.org"))
        assertTrue(engine.isPairAlwaysAllowed("https://movies-site.example/watch", "https://dl.partner-cdn.org/video", pairs))
        val alwaysAllowedDecision = eval(
            sourceUrl = "https://movies-site.example/watch",
            destinationUrl = "https://dl.partner-cdn.org/landing",
            hasUserGesture = false,
            initiationMethod = NavigationInitiation.JS_LOCATION,
            allowedPairs = pairs
        )
        assertEquals(RedirectAction.ALLOW, alwaysAllowedDecision.action)

        // 15. Multi-tab state isolation, tab cleanup, and DISABLED vs STRICT mode consistency
        engine.recordBlockedCooldown("tab-a", "https://blocked-a.net/1", nowMs = 70_000L)
        assertFalse(engine.isWithinBlockCooldown("tab-b", "https://blocked-a.net/1", nowMs = 70_500L))
        engine.clearTabState("tab-a")
        assertFalse(engine.isWithinBlockCooldown("tab-a", "https://blocked-a.net/1", nowMs = 70_500L))

        // DISABLED mode skips confirmation for normal non-badware redirects while STILL blocking confirmed badware
        val disabledSuspicious = eval(
            destinationUrl = "https://mystery-deals.org/claim",
            hasUserGesture = false,
            initiationMethod = NavigationInitiation.META_REFRESH,
            redirectMode = RedirectProtectionMode.DISABLED
        )
        assertEquals(RedirectAction.ALLOW, disabledSuspicious.action)
        val disabledBadware = eval(
            destinationUrl = "https://coinhive.com/miner",
            redirectMode = RedirectProtectionMode.DISABLED
        )
        assertEquals(RedirectAction.BLOCK, disabledBadware.action)

        // STRICT mode catches medium-risk un-gestured cross-domain JS redirect that STANDARD might allow
        val strictCheck = eval(
            tabId = "tab-strict",
            destinationUrl = "https://random-partner.org/landing",
            hasUserGesture = false,
            initiationMethod = NavigationInitiation.JS_LOCATION,
            tapType = "",
            redirectMode = RedirectProtectionMode.STRICT
        )
        assertEquals(RedirectAction.CONFIRM, strictCheck.action)
    }

    @Test
    fun googleGotoSearchRedirects_andSearchGraceAllowLegitDestinationsWithoutDroppingBadwareGuard() {
        val adBlock = AdBlockEngine()
        val engine = RedirectProtectionEngine(adBlock)
        val allLists = AdBlockEngine.ALL_LIST_IDS

        // Google Mobile /goto?url=... search redirect detection & safe unwrapping
        val opaqueGotoUrl = "https://www.google.com/goto?url=CAESTwHElkXXdi_7IWhcOXEHt3ePh--abc123"
        assertTrue(adBlock.isSearchClickRedirect(opaqueGotoUrl))
        assertNull(adBlock.unwrapSearchClickUrl(opaqueGotoUrl))

        val plaintextGotoUrl = "https://www.google.com/goto?url=https%3A%2F%2Fexample.org%2Fpage%3Futm_source%3Dgoogle"
        assertTrue(adBlock.isSearchClickRedirect(plaintextGotoUrl))
        val unwrappedGoto = adBlock.unwrapSearchClickUrl(plaintextGotoUrl)
        assertEquals("https://example.org/page?utm_source=google", unwrappedGoto)
        assertEquals("https://example.org/page", adBlock.stripTrackingParams(unwrappedGoto!!))

        // Search click transition allows normal external destinations (and /goto) under search grace
        val gotoDecision = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-search-goto",
                sourceUrl = "https://www.google.com/search?q=android",
                destinationUrl = opaqueGotoUrl,
                isMainFrame = true,
                isNewWindow = false,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.LINK_CLICK,
                inSearchGrace = true
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.ALLOW, gotoDecision.action)

        val externalResultDecision = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-search-goto",
                sourceUrl = opaqueGotoUrl,
                destinationUrl = "https://docs.example.org/guide",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = false,
                isServerRedirect = true,
                initiationMethod = NavigationInitiation.HTTP_REDIRECT,
                inSearchGrace = true
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.ALLOW, externalResultDecision.action)

        // Confirmed badware & high-risk TDS still block even inside search transition grace
        val badwareDuringSearch = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-search-goto",
                sourceUrl = opaqueGotoUrl,
                destinationUrl = "https://coinhive.com/miner",
                isMainFrame = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.LINK_CLICK,
                inSearchGrace = true
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.BLOCK, badwareDuringSearch.action)

        val highRiskTdsDuringSearch = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-search-goto",
                sourceUrl = opaqueGotoUrl,
                destinationUrl = "https://c1.popads.net/pop?zoneid=99",
                isMainFrame = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.LINK_CLICK,
                inSearchGrace = true
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.BLOCK, highRiskTdsDuringSearch.action)

        val adFilterDuringSearch = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-search-goto",
                sourceUrl = opaqueGotoUrl,
                destinationUrl = "https://c1.popads.net/pop.js?zoneid=99",
                isMainFrame = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.LINK_CLICK,
                inSearchGrace = true
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertTrue(adFilterDuringSearch.action == RedirectAction.CONFIRM || adFilterDuringSearch.action == RedirectAction.BLOCK)
    }

    @Test
    fun filterParser_handlesRealWorldModifiersGoogleAssetsCacheVersionAndPerformance() {
        val tempCache = Files.createTempDirectory("udm_realworld_filter_test").toFile()
        try {
            val engine = AdBlockEngine(cacheDirOverride = tempCache)

            // 1. Legacy unversioned disk cache without cacheVersion=2 is auto-purged on boot
            File(tempCache, "${AdBlockEngine.LIST_EASYLIST}.txt").writeText("||google.com^")
            File(tempCache, "sync_meta.txt").writeText("lastUpdatedMs=123456789\nupdatedLists=1\n")
            val upgraded = AdBlockEngine(cacheDirOverride = tempCache)
            assertFalse(File(tempCache, "${AdBlockEngine.LIST_EASYLIST}.txt").exists())
            assertEquals(
                BlockVerdict.ALLOW,
                upgraded.evaluateRequest("https://www.google.com/search?q=udm", "google.com", true, false, emptyList())
            )

            // 2. Real-world uBlock / EasyList / AdGuard modifiers never poison normal browsing
            val realWorldRules = """
                *${'$'}removeparam=fbclid
                ||google.com^${'$'}removeparam=ei
                ||tracked.example^${'$'}removeparam=ei
                ||safe-badfilter.example^${'$'}badfilter
                ||safe-csp.example^${'$'}script-src 'self',csp=default-src 'self'
                ||safe-redirect.example^${'$'}script,redirect=noopjs
                ||host-non-doc.example^${'$'}~document
                @@||generichide-site.example^${'$'}generichide
                generichide-site.example##.custom-site-ad
                example.com##div:style(opacity: 0)
                example.com##.box:upward(2)
                ##div
            """.trimIndent()
            assertTrue(upgraded.saveRulesToOfflineCache(AdBlockEngine.LIST_UBLOCK_PRIVACY, "*${'$'}removeparam=fbclid\n||google.com^${'$'}removeparam=ei\n||tracked.example^${'$'}removeparam=ei"))
            assertTrue(upgraded.saveRulesToOfflineCache(AdBlockEngine.LIST_EASYLIST, realWorldRules))

            // `*$removeparam=fbclid` must NOT compile `.*` to block subresources, and domain-scoped $removeparam stays scoped
            assertEquals(
                BlockVerdict.ALLOW,
                upgraded.evaluateRequest("https://cdn.normal-site.org/app.js", "normal-site.org", true, false, emptyList())
            )
            assertEquals(
                BlockVerdict.ALLOW,
                upgraded.evaluateRequest("https://www.google.com/search?q=android&ei=abc123", "google.com", true, false, emptyList())
            )
            assertEquals(
                "https://news.example.org/post?id=5&ei=999",
                upgraded.stripTrackingParams("https://news.example.org/post?id=5&fbclid=xyz&ei=999")
            )
            assertEquals(
                "https://tracked.example/post?id=5",
                upgraded.stripTrackingParams("https://tracked.example/post?id=5&fbclid=xyz&ei=999")
            )

            // $badfilter / $csp= / $redirect= must not fall back to domain blocking
            assertEquals(
                BlockVerdict.ALLOW,
                upgraded.evaluateRequest("https://safe-badfilter.example/lib.js", "news.org", true, false, emptyList(), isMainFrame = false, resourceType = ResourceType.SCRIPT)
            )
            assertEquals(
                BlockVerdict.ALLOW,
                upgraded.evaluateRequest("https://safe-csp.example/page.html", "news.org", true, false, emptyList(), isMainFrame = true, resourceType = ResourceType.DOCUMENT)
            )
            assertEquals(
                BlockVerdict.ALLOW,
                upgraded.evaluateRequest("https://safe-redirect.example/sdk.js", "news.org", true, false, emptyList(), isMainFrame = false, resourceType = ResourceType.SCRIPT)
            )

            // $~document allows main document while still blocking third-party subresources
            assertEquals(
                BlockVerdict.ALLOW,
                upgraded.evaluateRequest("https://host-non-doc.example/article", "host-non-doc.example", true, false, emptyList(), isMainFrame = true, resourceType = ResourceType.DOCUMENT)
            )
            assertEquals(
                BlockVerdict.BLOCK_AD,
                upgraded.evaluateRequest("https://host-non-doc.example/ad.js", "news.org", true, false, emptyList(), isMainFrame = false, resourceType = ResourceType.SCRIPT)
            )

            // @@||site^$generichide disables generic cosmetics (keeping site-specific ones) WITHOUT disabling network blocking
            val ghCss = upgraded.cosmeticCssFor("generichide-site.example", setOf(AdBlockEngine.LIST_EASYLIST))
            assertTrue(ghCss.contains(".custom-site-ad"))
            assertFalse(ghCss.contains(".adsbygoogle"))
            assertEquals(
                BlockVerdict.BLOCK_AD,
                upgraded.evaluateRequest("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "generichide-site.example", true, false, emptyList())
            )

            // Bare `div` selector & extended procedural CSS rejected safely
            val cleanCss = upgraded.cosmeticCssFor("other-example.org", setOf(AdBlockEngine.LIST_EASYLIST))
            assertFalse(cleanCss.contains(":style("))
            assertFalse(cleanCss.contains(":upward("))
            assertFalse(cleanCss.startsWith("div {") || cleanCss.contains(", div,") || cleanCss.contains(", div {"))

            // 3. Google Search static/thumbnail assets allowed while IMA/adservice remain blocked
            assertEquals(
                BlockVerdict.ALLOW,
                upgraded.evaluateRequest("https://encrypted-tbn0.gstatic.com/images?q=tbn:ANd9GcTest", "www.google.com", true, false, emptyList(), isMainFrame = false, resourceType = ResourceType.IMAGE)
            )
            assertEquals(
                BlockVerdict.BLOCK_AD,
                upgraded.evaluateRequest("https://imasdk.googleapis.com/js/sdkloader/ima3.js", "video-site.org", true, false, emptyList(), isMainFrame = false, resourceType = ResourceType.SCRIPT)
            )

            // 4. COSMETIC_ADBLOCK_JS must not use broad substring selectors matching "download-wrapper"/"head-container"
            assertFalse(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("[class*=\"ad-wrapper\"]"))
            assertFalse(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("[class*=\"ad-container\"]"))
            assertFalse(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("[class*=\"ad-banner\"]"))
            assertFalse(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("[class*=\"ad-slot\"]"))

            // 5. Filtering throughput benchmark with 4,000 mixed cached rules
            val bigList = buildString {
                for (i in 0 until 2000) append("||adhost-$i.example^\n")
                for (i in 0 until 2000) append("||cdn$i.example.org/promo_unit_banner/*${'$'}script,third-party\n")
            }
            assertTrue(upgraded.saveRulesToOfflineCache(AdBlockEngine.LIST_EASYLIST, bigList))
            upgraded.clearVerdictCache()
            val startNs = System.nanoTime()
            for (i in 0 until 300) {
                upgraded.evaluateRequest("https://assets.example.net/chunk_$i.js", "example.com", true, false, emptyList(), isMainFrame = false, resourceType = ResourceType.SCRIPT)
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("Expected fast subresource evaluation (< 2000ms), got ${elapsedMs}ms", elapsedMs < 2_000L)
        } finally {
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun earlyShieldAndRedirectEngine_catchScriptPopupsAndInlineAdScriptsWithoutBreakingLegitLinks() {
        val adBlock = AdBlockEngine()
        val engine = RedirectProtectionEngine(adBlock)
        val allLists = AdBlockEngine.ALL_LIST_IDS

        // 1. Unknown cross-domain JS_OPEN triggered from a non-link interactive tap (e.g., player/button)
        // must NOT silently ALLOW (must CONFIRM under ASK_ME, BLOCK under ALWAYS_BLOCK)
        val buttonPopupAsk = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-btn-pop",
                sourceUrl = "https://movies-site.example/watch",
                destinationUrl = "https://unknown-promo.org/win",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN,
                intendedTargetUrl = null,
                tapType = "interactive"
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.CONFIRM, buttonPopupAsk.action)

        val buttonPopupBlock = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-btn-pop-2",
                sourceUrl = "https://movies-site.example/watch",
                destinationUrl = "https://cdn1.promo-offer.org/landing",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN,
                intendedTargetUrl = null,
                tapType = "interactive"
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ALWAYS_BLOCK,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.BLOCK, buttonPopupBlock.action)

        // 2. Real clicked cross-domain <a href> opening in new tab still ALLOWs seamlessly
        val realLinkPopup = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-real-link-pop",
                sourceUrl = "https://movies-site.example/watch",
                destinationUrl = "https://docs.trusted-mirror.org/article",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN,
                intendedTargetUrl = "https://docs.trusted-mirror.org/article",
                tapType = "link"
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.ALLOW, realLinkPopup.action)

        // 3. New in-page ad script / popunder URL rules & EARLY_SHIELD_JS document-start guards
        assertTrue(adBlock.isPopupOrAdNavigation("https://unknown.example/adsterra.js"))
        assertTrue(adBlock.isPopupOrAdNavigation("https://deloton.com/apu.php?zoneid=123"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("isShieldActiveForUrl"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("inlineAdScriptRe"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("isDisconnectedHijack"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("isTargetBlankHijack"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("__udmOrigHref"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("lockWindowOpen(node.contentWindow)"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("document.documentElement || document"))
        assertFalse(AdBlockEngine.EARLY_SHIELD_JS.contains("var popListenerSigRe = /(window\\\\.open|_blank"))

        // 4. Search transition grace must NOT waive popups after user has already landed on destination site
        val popupDuringSearchGraceOnSite = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-grace-pop",
                sourceUrl = "https://movies-site.example/watch",
                destinationUrl = "https://unknown-offer.org/win",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN,
                intendedTargetUrl = null,
                tapType = "interactive",
                inSearchGrace = true
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.CONFIRM, popupDuringSearchGraceOnSite.action)

        // 5. Same-URL duplicate popunders & same-site /go/ JS_OPEN redirector popups are caught
        val duplicatePopunder = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-dup-pop",
                sourceUrl = "https://movies-site.example/watch",
                destinationUrl = "https://movies-site.example/watch",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.BLOCK, duplicatePopunder.action)

        val sameSiteRedirectorPop = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-samesite-pop",
                sourceUrl = "https://movies-site.example/watch",
                destinationUrl = "https://movies-site.example/go/9981",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN,
                intendedTargetUrl = null,
                tapType = "interactive"
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.CONFIRM, sameSiteRedirectorPop.action)
    }

    @Test
    fun upgradePack_persistentRedirectRulesFloatingOfferSweepAndExpandedMediaFormatsWork() {
        val adBlock = AdBlockEngine()
        val engine = RedirectProtectionEngine(adBlock)
        val allLists = AdBlockEngine.ALL_LIST_IDS

        // 1. Floating promo/offer card cosmetic sweeper is present in COSMETIC_ADBLOCK_JS
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("sweepFloatingOfferCards"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("special offer for you"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("best deal"))

        // 2. Persistent blockedRedirectPairs / blockedRedirectDomains silently block repeat clicks without CONFIRM
        val blockedByPair = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-rule-1",
                sourceUrl = "https://movies-site.example/watch",
                destinationUrl = "https://promo-partner.org/landing",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists,
            blockedRedirectPairs = mapOf("movies-site.example" to setOf("promo-partner.org"))
        )
        assertEquals(RedirectAction.BLOCK, blockedByPair.action)

        val blockedByWildcardDomain = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-rule-2",
                sourceUrl = "https://another-site.example/home",
                destinationUrl = "https://sub.always-block.org/offer",
                isMainFrame = true,
                isNewWindow = false,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.LINK_CLICK
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists,
            blockedRedirectDomains = listOf("always-block.org")
        )
        assertEquals(RedirectAction.BLOCK, blockedByWildcardDomain.action)

        // 3. Persistent allowedRedirectPairs (including wildcard '*') & allowedRedirectDomains bypass CONFIRM silently
        val allowedByDomain = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-rule-3",
                sourceUrl = "https://movies-site.example/watch",
                destinationUrl = "https://trusted-mirror.org/stream",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN,
                tapType = "interactive"
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists,
            allowedRedirectDomains = listOf("trusted-mirror.org")
        )
        assertEquals(RedirectAction.ALLOW, allowedByDomain.action)

        val allowedByWildcardPair = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-rule-4",
                sourceUrl = "https://blog.example/post",
                destinationUrl = "https://cloud-cdn.net/dl",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN,
                tapType = "interactive"
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = mapOf("*" to setOf("cloud-cdn.net")),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = allLists
        )
        assertEquals(RedirectAction.ALLOW, allowedByWildcardPair.action)

        // 4. Expanded video formats and query-parameter filenames in DownloadEngine & MediaExtractorEngine
        assertEquals(
            "Episode_04.mkv",
            DownloadEngine.inferFileName(
                "https://storage.example/dl?token=xyz&response-content-disposition=attachment%3B%20filename%3D%22Episode_04.mkv%22",
                isHls = false
            )
        )
        assertEquals("FeatureFilm.mp4", DownloadEngine.inferFileName("https://cdn.example/get?filename=FeatureFilm.mp4", isHls = false))
        assertEquals("Video", DownloadEngine.resolveCategoryForFile("clip.wmv"))
        assertEquals("Video", DownloadEngine.resolveCategoryForFile("stream.m2ts"))
        assertEquals("Video", DownloadEngine.resolveCategoryForFile("sample.ogv"))
        assertEquals("Video", DownloadEngine.resolveCategoryForFile("legacy.mpeg"))
        assertEquals("video/x-ms-wmv", DownloadEngine.guessMimeType("clip.wmv"))
        assertEquals("video/mp2t", DownloadEngine.guessMimeType("stream.m2ts"))
        assertEquals("video/ogg", DownloadEngine.guessMimeType("sample.ogv"))
        assertEquals("video/mpeg", DownloadEngine.guessMimeType("legacy.mpeg"))
        assertTrue(MediaExtractorEngine.MEDIA_SNIFFER_JS.contains("m2ts"))
        assertTrue(MediaExtractorEngine.MEDIA_SNIFFER_JS.contains("wmv"))
        assertTrue(MediaExtractorEngine.MEDIA_SNIFFER_JS.contains("ogv"))
        assertTrue(MediaExtractorEngine.MEDIA_SNIFFER_JS.contains("onDomMediaSnapshot"))

        // 5. Current-page media isolation: navigating clears old page videos, hash changes do not, stale probes are dropped
        val scopedExtractor = MediaExtractorEngine { OkHttpClient() }
        scopedExtractor.onPageNavigated("tabA", "https://stream.example/watch/ep1")
        scopedExtractor.onDomMediaDetected(
            tabId = "tabA",
            url = "https://cdn.example/ep1_720p.mp4",
            pageUrl = "https://stream.example/watch/ep1",
            mimeHint = "video/mp4",
            titleHint = "Episode 1",
            headers = emptyMap(),
            fromFetchOrXhr = false
        )
        assertEquals(1, scopedExtractor.getMediaForTab("tabA").size)

        // Same page with #player hash preserves detected video
        scopedExtractor.onPageNavigated("tabA", "https://stream.example/watch/ep1#player")
        assertEquals(1, scopedExtractor.getMediaForTab("tabA").size)

        // Navigating to a new page clears old video and ignores late callback from previous URL
        scopedExtractor.onPageNavigated("tabA", "https://stream.example/watch/ep2")
        assertTrue(scopedExtractor.getMediaForTab("tabA").isEmpty())
        scopedExtractor.inspectNetworkRequest(
            tabId = "tabA",
            url = "https://cdn.example/ep1_1080p.mp4",
            pageUrl = "https://stream.example/watch/ep1",
            headers = emptyMap()
        )
        assertTrue(scopedExtractor.getMediaForTab("tabA").isEmpty())

        // Inline DOM video swap keeps only currently present/playing DOM stream
        scopedExtractor.onDomMediaSnapshot(
            tabId = "tabA",
            pageUrl = "https://stream.example/watch/ep2",
            activeUrls = listOf("https://cdn.example/ep2_old.mp4"),
            playingUrl = "https://cdn.example/ep2_old.mp4",
            titleHint = "Ep 2",
            headers = emptyMap()
        )
        assertEquals(listOf("https://cdn.example/ep2_old.mp4"), scopedExtractor.getMediaForTab("tabA").map { it.url })
        scopedExtractor.onDomMediaSnapshot(
            tabId = "tabA",
            pageUrl = "https://stream.example/watch/ep2",
            activeUrls = listOf("https://cdn.example/ep2_new.mp4"),
            playingUrl = "https://cdn.example/ep2_new.mp4",
            titleHint = "Ep 2",
            headers = emptyMap()
        )
        assertEquals(listOf("https://cdn.example/ep2_new.mp4"), scopedExtractor.getMediaForTab("tabA").map { it.url })

        // 6. Floating VPN / Shadow DOM promo shield assertions
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("attachShadow"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("use vpn"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("__udmShadowHosts"))

        // 7. Smart video filename resolution: keep real filenames, resolve generic/random ones from title / page URL + quality
        assertFalse(MediaExtractorEngine.isGenericOrRandomFileName("Avengers-Doomsday.2026.720p.mkv"))
        assertFalse(MediaExtractorEngine.isGenericOrRandomFileName("Episode_04.mp4"))
        assertTrue(MediaExtractorEngine.isGenericOrRandomFileName("index.m3u8"))
        assertTrue(MediaExtractorEngine.isGenericOrRandomFileName("master.m3u8"))
        assertTrue(MediaExtractorEngine.isGenericOrRandomFileName("playlist.m3u8"))
        assertTrue(MediaExtractorEngine.isGenericOrRandomFileName("stream1a.mp4"))
        assertTrue(MediaExtractorEngine.isGenericOrRandomFileName("a9f3e2c1b0.mp4"))

        assertEquals(
            "Avengers-Doomsday.2026.720p.mkv",
            MediaExtractorEngine.resolveSmartMediaFileName(
                mediaUrl = "https://cdn.example/files/Avengers-Doomsday.2026.720p.mkv",
                pageUrl = "https://movies.example/watch/something-else",
                titleHint = "Other Title",
                format = "MKV"
            )
        )
        assertEquals(
            "Avengers Doomsday 2026_1080p.mp4",
            MediaExtractorEngine.resolveSmartMediaFileName(
                mediaUrl = "https://edge12.example/hls/stream1a/index.m3u8",
                pageUrl = "https://movies.example/watch/avengers-doomsday-2026",
                titleHint = "Avengers Doomsday 2026 - Watch Online",
                format = "HLS",
                quality = "1080p"
            )
        )
        assertEquals(
            "Stranger Things S05e01_720p.mp4",
            MediaExtractorEngine.resolveSmartMediaFileName(
                mediaUrl = "https://cdn9.example/v/a9f3e2c1b0.mp4",
                pageUrl = "https://series.example/watch/stranger-things-s05e01",
                titleHint = "Watch",
                format = "MP4",
                quality = "720p"
            )
        )

        // 8. Embedded player & stream chunk/key safelisting even under STRICT mode
        assertEquals(
            BlockVerdict.ALLOW,
            adBlock.evaluateRequest(
                requestUrl = "https://s8k2m1.top/embed/avengers-1",
                pageHost = "movies.example",
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                isMainFrame = false,
                resourceType = ResourceType.SUBDOCUMENT,
                protectionMode = ProtectionMode.STRICT
            )
        )
        assertEquals(
            BlockVerdict.ALLOW,
            adBlock.evaluateRequest(
                requestUrl = "https://v9a2c.sbs/hls/master.key",
                pageHost = "s8k2m1.top",
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                isMainFrame = false,
                resourceType = ResourceType.XHR,
                protectionMode = ProtectionMode.STRICT
            )
        )
        assertEquals(
            BlockVerdict.ALLOW,
            adBlock.evaluateRequest(
                requestUrl = "https://cdn9.xyz/videoplayback?id=42",
                pageHost = "movies.example",
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                isMainFrame = false,
                resourceType = ResourceType.MEDIA,
                protectionMode = ProtectionMode.STRICT
            )
        )

        // 9. Stronger synthetic link, overlay & popunder domain shields
        assertTrue(adBlock.isPopupOrAdNavigation("https://sub.popmyads.com/pop"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("isCrossSiteSyntheticHijack"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("touchstart"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("unlock hd"))
    }

    @Test
    fun activeVideoReplacementAndHeaderSanitizationWork() {
        val rawHeaders = mapOf(
            "Range" to "bytes=0-1024",
            "Accept-Encoding" to "gzip, deflate",
            "If-None-Match" to "\"abc123\"",
            "Host" to "cdn.example",
            "Sec-Fetch-Site" to "cross-site",
            "Referer" to "https://watch.example/movie",
            "Cookie" to "sid=xyz",
            "User-Agent" to "Mozilla/5.0"
        )
        val cleaned = MediaExtractorEngine.sanitizeReplayHeaders(rawHeaders)
        assertFalse(cleaned.containsKey("Range"))
        assertFalse(cleaned.containsKey("Accept-Encoding"))
        assertFalse(cleaned.containsKey("If-None-Match"))
        assertFalse(cleaned.containsKey("Host"))
        assertFalse(cleaned.containsKey("Sec-Fetch-Site"))
        assertEquals("https://watch.example/movie", cleaned["Referer"])
        assertEquals("sid=xyz", cleaned["Cookie"])
        assertEquals("Mozilla/5.0", cleaned["User-Agent"])

        val extractor = MediaExtractorEngine { OkHttpClient() }
        extractor.onPageNavigated("tab1", "https://watch.example/series")

        // Playing Video A (HLS) with top-frame title
        extractor.onDomMediaDetected(
            tabId = "tab1",
            url = "https://cdn.example/videoA/master.m3u8",
            pageUrl = "https://watch.example/series",
            mimeHint = "application/x-mpegURL",
            titleHint = "Great Episode One",
            headers = rawHeaders,
            isPlaying = true,
            isTopFrame = true
        )
        val afterA = extractor.getMediaForTab("tab1")
        assertEquals(1, afterA.size)
        assertFalse(afterA.first().headers.containsKey("Range"))
        assertTrue(afterA.first().name.contains("Great Episode One"))

        // Playing Video B (HLS) replaces Video A completely; iframe generic title does not overwrite top-frame title
        extractor.onDomMediaDetected(
            tabId = "tab1",
            url = "https://cdn.example/videoB/720p/index.m3u8",
            pageUrl = "https://watch.example/series",
            mimeHint = "application/x-mpegURL",
            titleHint = "Embed Player",
            headers = emptyMap(),
            isPlaying = true,
            isTopFrame = false
        )
        // Adding another quality variant of Video B keeps both variants of Video B
        extractor.onDomMediaDetected(
            tabId = "tab1",
            url = "https://cdn.example/videoB/1080p/index.m3u8",
            pageUrl = "https://watch.example/series",
            mimeHint = "application/x-mpegURL",
            titleHint = "",
            headers = emptyMap(),
            isPlaying = true,
            isTopFrame = false
        )
        val afterB = extractor.getMediaForTab("tab1")
        assertEquals(2, afterB.size)
        assertTrue(afterB.all { it.url.contains("videoB") })
        assertTrue(afterB.none { it.url.contains("videoA") })
        assertTrue(afterB.all { it.name.contains("Great Episode One") })
    }

    @Test
    fun serverIframeSwitchAndMirrorApiAllowlistWork() {
        val extractor = MediaExtractorEngine { OkHttpClient() }
        val page = "https://movies.example/watch/film-1"
        extractor.onPageNavigated("t1", page)

        // Initial Server 1 iframe mounted and its HLS stream detected via fetch (isPlaying = false)
        extractor.onActiveIframesChanged("t1", page, listOf("https://server1.host/embed/abc"))
        extractor.onDomMediaDetected(
            tabId = "t1",
            url = "https://cdn1.host/film/master.m3u8",
            pageUrl = page,
            mimeHint = "application/x-mpegURL",
            titleHint = "Film One",
            headers = emptyMap(),
            fromFetchOrXhr = true,
            isPlaying = false,
            isTopFrame = false,
            frameUrl = "https://server1.host/embed/abc"
        )
        assertEquals(1, extractor.getMediaForTab("t1").size)

        // User clicks Server 2 button -> parent swaps iframe src to server2.host
        extractor.onActiveIframesChanged("t1", page, listOf("https://server2.host/embed/xyz"))
        assertTrue("Server 1 video must disappear when Server 2 iframe replaces it", extractor.getMediaForTab("t1").isEmpty())

        // Server 2 detects HLS stream and fires blob: playback event -> active frame owns the list
        extractor.onDomMediaDetected(
            tabId = "t1",
            url = "https://cdn2.host/film/index.m3u8",
            pageUrl = page,
            mimeHint = "application/x-mpegURL",
            titleHint = "Player",
            headers = emptyMap(),
            fromFetchOrXhr = true,
            isPlaying = false,
            isTopFrame = false,
            frameUrl = "https://server2.host/embed/xyz"
        )
        // Simulate a stray preloaded stream from Server 3
        extractor.onDomMediaDetected(
            tabId = "t1",
            url = "https://cdn3.host/film/index.m3u8",
            pageUrl = page,
            mimeHint = "application/x-mpegURL",
            titleHint = "Player",
            headers = emptyMap(),
            fromFetchOrXhr = true,
            isPlaying = false,
            isTopFrame = false,
            frameUrl = "https://server3.host/embed/old"
        )
        // Server 2 starts playing (even via blob: URL) -> Server 3 disappears immediately
        extractor.onFramePlaybackActive("t1", page, "https://server2.host/embed/xyz", "Film One")
        val remaining = extractor.getMediaForTab("t1")
        assertEquals(1, remaining.size)
        assertTrue(remaining.first().url.contains("cdn2.host"))

        // Origin derivation helper
        val enriched = com.example.ui.browser.BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
            mapOf("Range" to "bytes=0-1", "Referer" to "https://server2.host/embed/xyz"),
            fallbackReferer = "https://server2.host/embed/xyz"
        )
        assertEquals("https://server2.host", enriched["Origin"])
        assertFalse(enriched.containsKey("Range"))

        // AdBlockEngine must allow mirror video API/XHR on random .sbs/.xyz host in STRICT mode
        val adBlock = AdBlockEngine()
        assertEquals(
            BlockVerdict.ALLOW,
            adBlock.evaluateRequest(
                requestUrl = "https://v9a2c8k.sbs/api/sources/12345",
                pageHost = "movies.example",
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                isMainFrame = false,
                resourceType = ResourceType.XHR,
                protectionMode = ProtectionMode.STRICT
            )
        )
        assertEquals(
            BlockVerdict.ALLOW,
            adBlock.evaluateRequest(
                requestUrl = "https://v9a2c8k.sbs/token/abc123",
                pageHost = "movies.example",
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                isMainFrame = false,
                resourceType = ResourceType.XHR,
                protectionMode = ProtectionMode.STRICT
            )
        )
    }

    @Test
    fun optimizationAndModularizationChecks_cachesAndMediaUrlHelper() {
        // AdBlockEngine.trimCaches() clears cached verdicts and CSS safely under memory pressure
        val adBlock = AdBlockEngine()
        assertEquals(
            BlockVerdict.BLOCK_AD,
            adBlock.evaluateRequest("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "example.com", true, false, emptyList())
        )
        assertTrue(adBlock.verdictCacheSize() > 0)
        assertTrue(adBlock.cosmeticCssFor("example.com", AdBlockEngine.ALL_LIST_IDS).isNotEmpty())
        adBlock.trimCaches()
        assertEquals(0, adBlock.verdictCacheSize())
        assertEquals(
            BlockVerdict.BLOCK_AD,
            adBlock.evaluateRequest("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "example.com", true, false, emptyList())
        )

        // Media URL extension detection (HashSet O(1) lookup)
        assertTrue(com.example.ui.browser.isMediaOrStreamUrlForCookies("https://cdn.example.com/movie.m3u8?token=1"))
        assertTrue(com.example.ui.browser.isMediaOrStreamUrlForCookies("https://cdn.example.com/clip.MP4#t=5"))
        assertFalse(com.example.ui.browser.isMediaOrStreamUrlForCookies("https://example.com/article.html"))

        // Transfer file-type icon resolution (Video, Audio, Image, Document, Archive, App, Fallback)
        val videoItem = com.example.data.local.DownloadEntity(
            id = "v1", url = "https://cdn.example/stream.m3u8", fileName = "movie_1080p.mp4", saveFolder = "Download/UDM", isHls = true
        )
        assertEquals("Video", com.example.ui.transfers.resolveTransferFileCategory(videoItem))
        assertTrue(com.example.ui.transfers.fileCategoryIcon("Video").name.endsWith("Movie"))
        val mimeVideoFallback = com.example.data.local.DownloadEntity(
            id = "v2", url = "https://cdn.example/videoplayback", fileName = "videoplayback", saveFolder = "Download/UDM", mimeType = "video/mp4"
        )
        assertEquals("Video", com.example.ui.transfers.resolveTransferFileCategory(mimeVideoFallback))

        val audioOverride = videoItem.copy(id = "a1", outputContainer = "mp3")
        assertEquals("Audio", com.example.ui.transfers.resolveTransferFileCategory(audioOverride))
        assertTrue(com.example.ui.transfers.fileCategoryIcon("Audio").name.endsWith("MusicNote"))
        assertTrue(com.example.ui.transfers.fileCategoryIcon("Compressed").name.endsWith("FolderZip"))
    }
}



