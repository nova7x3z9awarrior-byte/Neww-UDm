package com.example.browser

import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.SiteProtectionConfig
import com.example.data.preferences.UdmSettings
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WebsiteCompatibilityTest {

    private data class MockEl(
        val tag: String,
        val id: String = "",
        val classes: String = "",
        val attrs: Map<String, String> = emptyMap()
    )

    private val attrRegex = Regex("""^(?:([a-z]+))?\[(class|id|src)(\^=|\*=|=)"([^"]+)"\]$""", RegexOption.IGNORE_CASE)

    private fun cssRuleMatchesElement(selector: String, el: MockEl): Boolean {
        val sel = selector.trim()
        if (sel.startsWith(".")) {
            val cls = sel.substring(1).lowercase()
            return el.classes.lowercase().split(Regex("\\s+")).contains(cls)
        }
        if (sel.startsWith("#")) {
            return el.id.equals(sel.substring(1), ignoreCase = true)
        }
        if (sel == "a[ping]") {
            return el.tag.equals("a", ignoreCase = true) && el.attrs.containsKey("ping")
        }
        if (sel == "[data-zone]") return el.attrs.containsKey("data-zone")
        if (sel == "ins[data-zone]") return el.tag.equals("ins", ignoreCase = true) && el.attrs.containsKey("data-zone")
        if (sel == "[data-ad-slot]") return el.attrs.containsKey("data-ad-slot")

        val m = attrRegex.matchEntire(sel) ?: return false
        val tagFilter = m.groupValues[1]
        if (tagFilter.isNotEmpty() && !el.tag.equals(tagFilter, ignoreCase = true)) return false
        val attrName = m.groupValues[2].lowercase()
        val op = m.groupValues[3]
        val expected = m.groupValues[4].lowercase()
        val actual = when (attrName) {
            "class" -> el.classes.lowercase()
            "id" -> el.id.lowercase()
            "src" -> el.attrs["src"].orEmpty().lowercase()
            else -> ""
        }
        return when (op) {
            "^=" -> actual.startsWith(expected)
            "*=" -> actual.contains(expected)
            "=" -> actual == expected
            else -> false
        }
    }

    private fun extractSelectors(css: String): List<String> {
        val blockIdx = css.indexOf('{')
        if (blockIdx <= 0) return emptyList()
        return css.substring(0, blockIdx).split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    @Test
    fun fixtureLoadsAndContainsInteractiveGenerateLinkElements() {
        val html = javaClass.classLoader?.getResourceAsStream("website_compat_fixture.html")
            ?.bufferedReader()
            ?.use { it.readText() }
        assertNotNull("Expected website_compat_fixture.html in test resources", html)
        assertTrue(html!!.contains("Generate Link"))
        assertTrue(html.contains("download-container"))
        assertTrue(html.contains("/api/generate-link"))
        assertTrue(html.contains("window.open('', '_blank')"))
    }

    @Test
    fun cosmeticRulesDoNotHideLegitimateInteractiveContainersButStillHideAds() {
        val engine = AdBlockEngine()
        val css = engine.cosmeticCssFor("example-portal.org", AdBlockEngine.ALL_LIST_IDS, ProtectionMode.STANDARD)
        val selectors = extractSelectors(css)
        assertTrue("Expected compiled cosmetic selectors", selectors.isNotEmpty())

        // Forbidden dangerous selectors must never be emitted
        assertFalse(selectors.any { it.equals("a[ping]", ignoreCase = true) })
        assertFalse(selectors.any { it.equals("[data-zone]", ignoreCase = true) })
        assertFalse(selectors.any { it.equals(".pum-overlay", ignoreCase = true) })
        assertFalse(selectors.any { it.equals(".popup-maker", ignoreCase = true) })
        assertFalse(selectors.any { it.contains("[class*=\"ad-container\"]", ignoreCase = true) })
        assertFalse(selectors.any { it.contains("[class*=\"ad-wrapper\"]", ignoreCase = true) })
        assertFalse(selectors.any { it.contains("[class*=\"ad-banner\"]", ignoreCase = true) })
        assertFalse(selectors.any { it.contains("[class*=\"ad-slot\"]", ignoreCase = true) })
        assertFalse(selectors.any { it.contains("[id*=\"ad-container\"]", ignoreCase = true) })
        assertFalse(selectors.any { it.contains("[id*=\"exo-\"]", ignoreCase = true) })
        assertFalse(selectors.any { it.equals("iframe[src*=\"pop\"]", ignoreCase = true) })

        val legitimateElements = listOf(
            MockEl("div", id = "download-container", classes = "download-container download-wrapper"),
            MockEl("div", classes = "download-banner"),
            MockEl("div", classes = "download-slot", attrs = mapOf("data-zone" to "generator")),
            MockEl("div", classes = "upload-container"),
            MockEl("div", classes = "load-wrapper"),
            MockEl("div", classes = "read-container"),
            MockEl("div", classes = "download-overlay pum-overlay popup-maker"),
            MockEl("div", id = "nexo-btn", classes = "mobile-add-btn"),
            MockEl("div", id = "flexo-box", classes = "lead-wrapper"),
            MockEl("div", id = "async-result-slot", classes = "download-unit"),
            MockEl("a", id = "ping-download-link", attrs = mapOf("href" to "https://files.example-site.org/item.zip", "ping" to "/analytics/ping")),
            MockEl("iframe", attrs = mapOf("src" to "https://example-portal.org/popular-widget"))
        )

        for (el in legitimateElements) {
            val matching = selectors.filter { cssRuleMatchesElement(it, el) }
            assertTrue(
                "Legitimate element $el must NOT be hidden by cosmetic CSS, matched: $matching",
                matching.isEmpty()
            )
        }

        val realAdElements = listOf(
            MockEl("ins", classes = "adsbygoogle"),
            MockEl("div", id = "div-gpt-ad-12345"),
            MockEl("div", attrs = mapOf("data-ad-slot" to "99887766")),
            MockEl("div", classes = "ad-banner"),
            MockEl("div", classes = "card ad-container"),
            MockEl("div", id = "ad-container-top"),
            MockEl("div", classes = "taboola-widget"),
            MockEl("div", classes = "popunder"),
            MockEl("ins", attrs = mapOf("data-zone" to "77123"))
        )

        for (ad in realAdElements) {
            assertTrue(
                "Real ad element $ad MUST still be hidden by cosmetic CSS",
                selectors.any { cssRuleMatchesElement(it, ad) }
            )
        }
    }

    @Test
    fun ruleLoaderSanitizesRemoteUnsafeSelectorsAndInvalidatesStaleCache() {
        assertTrue(AdBlockRuleLoader.CACHE_FORMAT_VERSION >= 4)
        assertEquals(
            listOf("[class^=\"ad-container\"]", "[class*=\" ad-container\"]"),
            AdBlockRuleLoader.sanitizeCosmeticSelectors("[class*=\"ad-container\"]", hasDomainScope = false)
        )
        assertEquals(
            listOf("[id^=\"ad-container\"]"),
            AdBlockRuleLoader.sanitizeCosmeticSelectors("[id*=\"ad-container\"]", hasDomainScope = false)
        )
        assertEquals(
            listOf(".exo-ad", "[id^=\"exo-ad-\"]", "#exo-ad"),
            AdBlockRuleLoader.sanitizeCosmeticSelectors("[id*=\"exo-\"]", hasDomainScope = false)
        )
        assertTrue(AdBlockRuleLoader.sanitizeCosmeticSelectors("a[ping]", hasDomainScope = false).isEmpty())
        assertTrue(AdBlockRuleLoader.sanitizeCosmeticSelectors("[data-zone]", hasDomainScope = false).isEmpty())
        assertTrue(AdBlockRuleLoader.sanitizeCosmeticSelectors(".pum-overlay", hasDomainScope = false).isEmpty())
        assertTrue(AdBlockRuleLoader.sanitizeCosmeticSelectors(".popup-maker", hasDomainScope = false).isEmpty())
        assertTrue(AdBlockRuleLoader.sanitizeCosmeticSelectors("[class*=\"ad-\"]", hasDomainScope = false).isEmpty())
        // Exact IAB dimension rules stay intact
        assertEquals(
            listOf("[class*=\"ad-300x250\"]"),
            AdBlockRuleLoader.sanitizeCosmeticSelectors("[class*=\"ad-300x250\"]", hasDomainScope = false)
        )

        val tempCache = Files.createTempDirectory("udm_compat_cache").toFile()
        try {
            File(tempCache, "${AdBlockEngine.LIST_EASYLIST}.txt").writeText("##[class*=\"ad-container\"]\n##a[ping]\n")
            File(tempCache, "sync_meta.txt").writeText("cacheVersion=3\nlastUpdatedMs=1000\nupdatedLists=1\n")
            val buckets = AdBlockRuleLoader.buildFreshBuckets(context = null, cacheDir = tempCache, includeDiskCache = true)
            assertFalse("Stale v3 cache should be deleted", File(tempCache, "${AdBlockEngine.LIST_EASYLIST}.txt").exists())
            assertFalse(buckets.getValue(AdBlockEngine.LIST_EASYLIST).cosmeticSelectors.contains("a[ping]"))
            assertFalse(buckets.getValue(AdBlockEngine.LIST_EASYLIST).cosmeticSelectors.contains("[class*=\"ad-container\"]"))
        } finally {
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun requestFilteringAllowsLegitimateFirstPartyAndApiRequestsWhileBlockingAds() {
        val engine = AdBlockEngine()
        val pageHost = "example-portal.org"

        val allowedRequests = listOf(
            "https://example-portal.org/js/popup.js" to ResourceType.SCRIPT,
            "https://example-portal.org/js/inpage.js" to ResourceType.SCRIPT,
            "https://example-portal.org/js/interstitial.js" to ResourceType.SCRIPT,
            "https://example-portal.org/js/vignette.js" to ResourceType.SCRIPT,
            "https://example-portal.org/js/invoke.js" to ResourceType.SCRIPT,
            "https://example-portal.org/js/pop.js" to ResourceType.SCRIPT,
            "https://example-portal.org/track.php?step=1" to ResourceType.XHR,
            "https://example-portal.org/api/generate-link" to ResourceType.XHR,
            "https://cdn.example-assets.org/assets/link-gen.js" to ResourceType.SCRIPT,
            "https://cdn.example-assets.org/400/icon-set.js" to ResourceType.SCRIPT
        )
        for ((url, type) in allowedRequests) {
            assertEquals(
                "Expected ALLOW for $url ($type)",
                BlockVerdict.ALLOW,
                engine.evaluateRequest(
                    requestUrl = url,
                    pageHost = pageHost,
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = AdBlockEngine.ALL_LIST_IDS,
                    isMainFrame = false,
                    resourceType = type,
                    protectionMode = ProtectionMode.STANDARD
                )
            )
        }

        val blockedRequests = listOf(
            "https://googleads.g.doubleclick.net/pagead/ads" to ResourceType.SUBDOCUMENT,
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js" to ResourceType.SCRIPT,
            "https://c1.popads.net/pop.js" to ResourceType.SCRIPT,
            "https://pl2451234.profitabledisplaynetwork.com/abc123def4567890/invoke.js" to ResourceType.SCRIPT,
            "https://random-ad-cdn.example/apu.php?zoneid=991" to ResourceType.SCRIPT,
            "https://cdn123.xyz/400/9876543" to ResourceType.SCRIPT
        )
        for ((url, type) in blockedRequests) {
            assertEquals(
                "Expected BLOCK_AD for $url ($type)",
                BlockVerdict.BLOCK_AD,
                engine.evaluateRequest(
                    requestUrl = url,
                    pageHost = pageHost,
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = AdBlockEngine.ALL_LIST_IDS,
                    isMainFrame = false,
                    resourceType = type,
                    protectionMode = ProtectionMode.STANDARD
                )
            )
        }
    }

    @Test
    fun perSiteCompatibilityOverridesRemainScopedToTargetHost() {
        val siteRules = mapOf(
            "example-portal.org" to SiteProtectionConfig(
                adBlocking = true,
                trackerBlocking = true,
                cosmeticFiltering = false,
                popupBlocking = false,
                redirectBlocking = true,
                thirdPartyCookies = true
            )
        )
        val testSettings = UdmSettings(
            protectionMode = ProtectionMode.STANDARD,
            adBlocking = true,
            blockPopups = true,
            popupPolicy = PopupPolicy.ASK_ME,
            allowedSites = emptyList(),
            siteProtections = siteRules
        )
        val affected = BrowserProtectionPolicy.resolveEffective(
            host = "https://www.example-portal.org/jobs/download",
            settings = testSettings
        )
        val otherSite = BrowserProtectionPolicy.resolveEffective(
            host = "https://other-site.org/post",
            settings = testSettings
        )
        assertFalse(affected.cosmeticFiltering)
        assertFalse(affected.popupBlocking)
        assertTrue(affected.thirdPartyCookies)
        assertTrue(affected.adBlocking)

        assertTrue(otherSite.cosmeticFiltering)
        assertTrue(otherSite.popupBlocking)
        assertFalse(otherSite.thirdPartyCookies)
        assertTrue(otherSite.adBlocking)
    }

    @Test
    fun injectedScriptsExecuteCleanlyAndPreserveInteractiveFlowsInNodeVm() {
        assertFalse(AdBlockEngine.EARLY_SHIELD_JS.contains("preventDefault"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("delegationSigRe"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("isBlobOrData"))
        assertTrue(AdBlockEngine.EARLY_SHIELD_JS.contains("generate\\s*link"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("[role=\"button\"]"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("button, [role=\"button\"]"))

        val nodeAvailable = runCatching {
            ProcessBuilder("node", "-v").start().waitFor() == 0
        }.getOrDefault(false)
        if (!nodeAvailable) return

        val earlyFile = Files.createTempFile("udm_early_shield_", ".js").toFile()
        val cosmeticFile = Files.createTempFile("udm_cosmetic_", ".js").toFile()
        val runnerFile = Files.createTempFile("udm_vm_runner_", ".js").toFile()
        try {
            earlyFile.writeText(AdBlockEngine.EARLY_SHIELD_JS)
            cosmeticFile.writeText(AdBlockEngine.COSMETIC_ADBLOCK_JS)
            runnerFile.writeText(
                """
                const fs = require('fs');
                const vm = require('vm');
                const assert = require('assert');

                const earlySrc = fs.readFileSync(process.argv[2], 'utf8');
                const cosmeticSrc = fs.readFileSync(process.argv[3], 'utf8');

                const registeredListeners = [];
                const popupCalls = [];
                const anchorClickCalls = [];

                function EventTarget() {}
                EventTarget.prototype.addEventListener = function(type, fn, opts) {
                  registeredListeners.push({ target: this, type, fn });
                };
                EventTarget.prototype.dispatchEvent = function(evt) { return true; };
                function Document() {}
                Document.prototype = Object.create(EventTarget.prototype);
                function HTMLAnchorElement() {}
                HTMLAnchorElement.prototype = Object.create(EventTarget.prototype);
                HTMLAnchorElement.prototype.click = function() { anchorClickCalls.push(this.href || this.getAttribute('href')); };
                function HTMLFormElement() {}
                HTMLFormElement.prototype.submit = function() {};
                function MutationObserver() { this.observe = () => {}; this.disconnect = () => {}; }
                function Element() {}

                const doc = Object.create(Document.prototype);
                doc.hidden = false;
                doc.documentElement = { tagName: 'HTML', style: { setProperty() {} } };
                doc.body = { tagName: 'BODY', children: [] };
                doc.head = { appendChild() {} };
                doc.getElementById = () => null;
                doc.createElement = (tag) => ({ tagName: tag.toUpperCase(), style: { setProperty() {} }, classList: { add() {}, contains() { return false; } } });
                doc.querySelector = () => null;
                doc.querySelectorAll = () => [];

                const sandbox = {
                  console,
                  URL,
                  Date,
                  RegExp,
                  Object,
                  String,
                  Array,
                  Math,
                  Promise,
                  DOMException: Error,
                  setTimeout: () => 0,
                  clearTimeout: () => {},
                  getComputedStyle: () => ({ display: 'block', visibility: 'visible', position: 'static', opacity: '1', backgroundColor: '#fff', cursor: 'pointer' }),
                  navigator: { userActivation: { isActive: true }, serviceWorker: { register: () => Promise.resolve() } },
                  location: { href: 'https://example-portal.org/job/123', hostname: 'example-portal.org' },
                  EventTarget,
                  Document,
                  HTMLAnchorElement,
                  HTMLFormElement,
                  MutationObserver,
                  Element,
                  document: doc,
                  innerWidth: 400,
                  innerHeight: 800,
                  UDMBridge: {
                    isShieldActiveForUrl: () => true,
                    onPopupAttempt: (u, allowed) => popupCalls.push({ u, allowed }),
                    onTapClassified: () => {},
                    onJsNavigationAttempt: () => {}
                  },
                  open: () => null
                };
                sandbox.window = sandbox;
                vm.createContext(sandbox);

                // Execute scripts (proves zero JS syntax errors + runtime safety)
                vm.runInContext(earlySrc, sandbox);
                vm.runInContext(cosmeticSrc, sandbox);

                // 1. Delegated click listener with closest() + window.open() MUST NOT be dropped
                const beforeCount = registeredListeners.length;
                doc.addEventListener('click', function(e) {
                  var btn = e.target.closest('#generate-link-btn');
                  if (btn) window.open('https://mirror.example.org/file', '_blank');
                });
                assert.strictEqual(registeredListeners.length, beforeCount + 1, 'Delegated click listener must stay registered');

                // 2. Known popunder listener MUST be dropped
                doc.addEventListener('click', function() {
                  var popMagic = true;
                  window.open('https://c1.popads.net/pop', '_blank');
                });
                assert.strictEqual(registeredListeners.length, beforeCount + 1, 'Known popunder listener must be dropped');

                // 3. Simulate tapping a Generate Link button
                sandbox.__udmLastTap = { ts: Date.now(), tapType: 'download', href: '', host: '', isLink: false, isButton: true };

                // 3a. Direct window.open to non-ad mirror MUST be allowed
                sandbox.open('https://mirror.example.org/download/file', '_blank');
                assert.strictEqual(popupCalls[popupCalls.length - 1].allowed, true, 'Button-triggered mirror window.open must be allowed');

                // 3b. Async window.open('', '_blank') followed by w.location.href = target MUST forward allowed URL
                const countBeforeAsync = popupCalls.length;
                const asyncWin = sandbox.open('', '_blank');
                asyncWin.location.href = 'https://cdn.mirror.example.org/ready.zip';
                assert.strictEqual(popupCalls.length, countBeforeAsync + 1, 'Async blank window assignment must report target');
                assert.strictEqual(popupCalls[popupCalls.length - 1].allowed, true, 'Async blank window non-ad target must be allowed');

                // 3c. Ad popup MUST still be blocked even after button tap
                sandbox.open('https://c1.popads.net/popunder?zoneid=99', '_blank');
                assert.strictEqual(popupCalls[popupCalls.length - 1].allowed, false, 'Ad popup must remain blocked');

                // 3d. Programmatic blob: and download anchor clicks MUST succeed
                const blobAnchor = Object.create(HTMLAnchorElement.prototype);
                blobAnchor.href = 'blob:https://example-portal.org/abc-123';
                blobAnchor.target = '_blank';
                blobAnchor.isConnected = false;
                blobAnchor.hasAttribute = () => false;
                blobAnchor.getAttribute = () => blobAnchor.href;
                blobAnchor.click();
                assert.strictEqual(anchorClickCalls.length, 1, 'blob: anchor click must succeed');

                const dlAnchor = Object.create(HTMLAnchorElement.prototype);
                dlAnchor.href = 'https://files.mirror.example.org/doc.pdf';
                dlAnchor.target = '_blank';
                dlAnchor.isConnected = false;
                dlAnchor.hasAttribute = (k) => k === 'download';
                dlAnchor.getAttribute = () => dlAnchor.href;
                dlAnchor.click();
                assert.strictEqual(anchorClickCalls.length, 2, 'download attribute anchor click must succeed');

                console.log('NODE_VM_COMPAT_OK');
                """.trimIndent()
            )
            val proc = ProcessBuilder("node", runnerFile.absolutePath, earlyFile.absolutePath, cosmeticFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().use { it.readText() }
            val exit = proc.waitFor()
            assertEquals("Node VM compatibility runner failed:\n$output", 0, exit)
            assertTrue("Expected NODE_VM_COMPAT_OK marker, got:\n$output", output.contains("NODE_VM_COMPAT_OK"))
        } finally {
            earlyFile.delete()
            cosmeticFile.delete()
            runnerFile.delete()
        }
    }

    @Test
    fun remoteFilterListUpdatesDoNotBreakButtonsOrFirstPartyApisAndSupportBadfilter() {
        assertTrue(AdBlockRuleLoader.CACHE_FORMAT_VERSION >= 5)
        val adgSources = AdBlockRuleLoader.REMOTE_LIST_SOURCES.getValue(AdBlockEngine.LIST_ADGUARD_MOBILE)
        assertFalse(
            "adguard_mobile must not pull AdGuard Annoyances 14.txt",
            adgSources.any { it.contains("/14.txt") }
        )

        val tempCache = Files.createTempDirectory("udm_remote_update_test").toFile()
        try {
            val engine = AdBlockEngine(context = null, cacheDirOverride = tempCache)
            val remoteEasyList = """
                ! Simulated remote EasyList / Annoyances update rules
                ##[class*="download"]
                ##[class*="popup-container"]
                ##[id*="modal-box"]
                ##.downloadButton
                ##.btn-generate
                ##div[style*="z-index: 999"]
                ##div:has(> button.generate)
                ##button.red-action
                ##[onclick*="generate"]
                ##.adsbygoogle
                ##.ad-banner
                example-portal.org##.generate-link-wrap
                /api/generate$
                /short-link-gen
                /pagead/ads${'$'}third-party
                ||broken-cdn-rule.example^
                ||broken-cdn-rule.example^${'$'}badfilter
            """.trimIndent()
            assertTrue(engine.saveRulesToOfflineCache(AdBlockEngine.LIST_EASYLIST, remoteEasyList))

            val remoteAdg = """
                ##.share-buttons
                ##[class*="floating-bar"]
                ##.adsterra-box
                /assets/link-gen.js
                ||ads.mopub.com^
            """.trimIndent()
            assertTrue(engine.saveRulesToOfflineCache(AdBlockEngine.LIST_ADGUARD_MOBILE, remoteAdg))

            val css = engine.cosmeticCssFor("example-portal.org", AdBlockEngine.ALL_LIST_IDS, ProtectionMode.STANDARD)
            val selectors = extractSelectors(css)

            // Interactive & generic container rules from remote lists must be filtered out
            assertFalse(selectors.any { it.contains("download", ignoreCase = true) && !it.contains("download-app-banner") && !it.contains("app-download-bar") })
            assertFalse(selectors.any { it.equals("[class*=\"popup-container\"]", ignoreCase = true) })
            assertFalse(selectors.any { it.contains("modal-box", ignoreCase = true) })
            assertFalse(selectors.any { it.contains("btn-generate", ignoreCase = true) })
            assertFalse(selectors.any { it.contains("generate-link-wrap", ignoreCase = true) })
            assertFalse(selectors.any { it.equals("button.red-action", ignoreCase = true) })
            assertFalse(selectors.any { it.equals(".downloadButton", ignoreCase = true) })
            assertFalse(selectors.any { it.contains("[onclick", ignoreCase = true) })
            assertFalse(selectors.any { it.contains(":has(", ignoreCase = true) })
            assertFalse(selectors.any { it.equals(".share-buttons", ignoreCase = true) })
            assertFalse(selectors.any { it.contains("floating-bar", ignoreCase = true) })

            // Explicit ad selectors from remote update still work
            assertTrue(selectors.contains(".adsbygoogle"))
            assertTrue(selectors.contains(".ad-banner"))
            assertTrue(selectors.contains(".adsterra-box"))

            // Generic remote path rules without $third-party must not block first-party scripts or APIs
            assertEquals(
                BlockVerdict.ALLOW,
                engine.evaluateRequest(
                    requestUrl = "https://example-portal.org/api/generate-link",
                    pageHost = "example-portal.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = AdBlockEngine.ALL_LIST_IDS,
                    isMainFrame = false,
                    resourceType = ResourceType.XHR,
                    protectionMode = ProtectionMode.STANDARD
                )
            )
            assertEquals(
                BlockVerdict.ALLOW,
                engine.evaluateRequest(
                    requestUrl = "https://example-portal.org/assets/link-gen.js",
                    pageHost = "example-portal.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = AdBlockEngine.ALL_LIST_IDS,
                    isMainFrame = false,
                    resourceType = ResourceType.SCRIPT,
                    protectionMode = ProtectionMode.STANDARD
                )
            )

            // $badfilter must cancel the matching blocking rule
            assertEquals(
                BlockVerdict.ALLOW,
                engine.evaluateRequest(
                    requestUrl = "https://broken-cdn-rule.example/lib.js",
                    pageHost = "example-portal.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = AdBlockEngine.ALL_LIST_IDS,
                    isMainFrame = false,
                    resourceType = ResourceType.SCRIPT,
                    protectionMode = ProtectionMode.STANDARD
                )
            )

            // Major CDNs remain protected by unbreak list
            assertEquals(
                BlockVerdict.ALLOW,
                engine.evaluateRequest(
                    requestUrl = "https://cdnjs.cloudflare.com/ajax/libs/jquery/3.7.1/jquery.min.js",
                    pageHost = "example-portal.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = AdBlockEngine.ALL_LIST_IDS,
                    isMainFrame = false,
                    resourceType = ResourceType.SCRIPT,
                    protectionMode = ProtectionMode.STANDARD
                )
            )

            // Explicit third-party ad requests from remote update remain blocked
            assertEquals(
                BlockVerdict.BLOCK_AD,
                engine.evaluateRequest(
                    requestUrl = "https://ads.mopub.com/banner.js",
                    pageHost = "example-portal.org",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = AdBlockEngine.ALL_LIST_IDS,
                    isMainFrame = false,
                    resourceType = ResourceType.SCRIPT,
                    protectionMode = ProtectionMode.STANDARD
                )
            )
        } finally {
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun mainFrameSslErrorMatchesPendingNavigationUrlBeforePageStarted() {
        val engine = AdBlockEngine()
        assertTrue(
            com.example.ui.browser.isMainFrameSslError(
                errorUrl = "https://untrusted.example.org/login",
                candidateMainUrls = listOf(
                    "https://previous.example.org/",
                    "https://untrusted.example.org/login",
                    "",
                    ""
                ),
                extractHost = engine::extractHost
            )
        )
        assertFalse(
            com.example.ui.browser.isMainFrameSslError(
                errorUrl = "https://thirdparty-tracker.example/pixel.js",
                candidateMainUrls = listOf(
                    "https://trusted.example.org/",
                    "https://trusted.example.org/",
                    "",
                    ""
                ),
                extractHost = engine::extractHost
            )
        )
    }

    @Test
    fun safelinkQueryParamsAndWordPressEndpointsSurviveRemoteFilterUpdates() {
        assertTrue(AdBlockRuleLoader.CACHE_FORMAT_VERSION >= 6)
        val tempCache = Files.createTempDirectory("udm_safelink_rules_test").toFile()
        try {
            val engine = AdBlockEngine(context = null, cacheDirOverride = tempCache)
            val remotePrivacyRules = """
                *${'$'}removeparam=ref_url
                *${'$'}removeparam=token
                *${'$'}removeparam=id
                *${'$'}removeparam=wpsafelink
                *${'$'}removeparam=utm_source
                ||promo-tracker.example^${'$'}removeparam=ref_code
            """.trimIndent()
            val remoteCosmeticAndPathRules = """
                /wp-content/plugins/wp-safelink/safelink.js
                /wp-admin/admin-ajax.php
                ||thenaukriadda.com/wp-content/plugins/wp-safelink/
                thenaukriadda.com##.wpsafe-top
                thenaukriadda.com###robot-check
                thenaukriadda.com##.countdown
                thenaukriadda.com##body > div:first-child
                thenaukriadda.com##.site-ad-unit
            """.trimIndent()
            assertTrue(engine.saveRulesToOfflineCache(AdBlockEngine.LIST_UBLOCK_PRIVACY, remotePrivacyRules))
            assertTrue(engine.saveRulesToOfflineCache(AdBlockEngine.LIST_EASYLIST, remoteCosmeticAndPathRules))

            val safelinkUrl =
                "https://en.thenaukriadda.com/how-does-your-device-know/?wpsafelink=abc123&token=tok99&id=42&ref_url=https://site.example&ref_code=keepme&utm_source=promo"
            val cleaned = engine.stripTrackingParams(safelinkUrl)
            assertTrue("Expected wpsafelink param preserved: $cleaned", cleaned.contains("wpsafelink=abc123"))
            assertTrue("Expected token param preserved: $cleaned", cleaned.contains("token=tok99"))
            assertTrue("Expected id param preserved: $cleaned", cleaned.contains("id=42"))
            assertTrue("Expected ref_url param preserved: $cleaned", cleaned.contains("ref_url="))
            assertTrue("Expected domain-scoped ref_code param preserved on thenaukriadda.com: $cleaned", cleaned.contains("ref_code=keepme"))
            assertFalse("Expected utm_source stripped: $cleaned", cleaned.contains("utm_source="))

            assertEquals(
                "https://promo-tracker.example/offer?id=7",
                engine.stripTrackingParams("https://promo-tracker.example/offer?id=7&ref_code=stripme")
            )

            assertEquals(
                BlockVerdict.ALLOW,
                engine.evaluateRequest(
                    requestUrl = "https://en.thenaukriadda.com/wp-content/plugins/wp-safelink/safelink.js",
                    pageHost = "en.thenaukriadda.com",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = AdBlockEngine.ALL_LIST_IDS,
                    isMainFrame = false,
                    resourceType = ResourceType.SCRIPT,
                    protectionMode = ProtectionMode.STANDARD
                )
            )
            assertEquals(
                BlockVerdict.ALLOW,
                engine.evaluateRequest(
                    requestUrl = "https://en.thenaukriadda.com/wp-admin/admin-ajax.php",
                    pageHost = "en.thenaukriadda.com",
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = AdBlockEngine.ALL_LIST_IDS,
                    isMainFrame = false,
                    resourceType = ResourceType.XHR,
                    protectionMode = ProtectionMode.STANDARD
                )
            )

            val css = engine.cosmeticCssFor("en.thenaukriadda.com", AdBlockEngine.ALL_LIST_IDS, ProtectionMode.STANDARD)
            val selectors = extractSelectors(css)
            assertFalse(selectors.any { it.contains("wpsafe", ignoreCase = true) })
            assertFalse(selectors.any { it.contains("robot", ignoreCase = true) })
            assertFalse(selectors.any { it.contains("countdown", ignoreCase = true) })
            assertFalse(selectors.any { it.contains("first-child", ignoreCase = true) })
            assertTrue("Explicit domain ad selector still applied: $selectors", selectors.contains(".site-ad-unit"))
        } finally {
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun redirectEngineAllowsSafelinkPostFormAndSameSiteDownloadTaps() {
        val adBlock = AdBlockEngine()
        val redirectEngine = RedirectProtectionEngine(adBlock)
        val allLists = AdBlockEngine.ALL_LIST_IDS

        // 1. Same-URL POST form submission (WP Safelink step 1 -> step 2 on same article) must ALLOW
        val sameUrlPost = redirectEngine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-safelink-1",
                sourceUrl = "https://en.thenaukriadda.com/how-does-your-device-know/",
                destinationUrl = "https://en.thenaukriadda.com/how-does-your-device-know/",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = false,
                initiationMethod = NavigationInitiation.FORM_SUBMIT,
                intendedTargetUrl = null,
                tapType = "download"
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
        assertEquals(RedirectAction.ALLOW, sameUrlPost.action)

        // 2. Same-site POST form / download tap transitioning to sibling article must ALLOW
        val sameSiteGenerate = redirectEngine.evaluate(
            context = RedirectNavigationContext(
                tabId = "tab-safelink-2",
                sourceUrl = "https://en.thenaukriadda.com/how-does-your-device-know/",
                destinationUrl = "https://en.thenaukriadda.com/from-chips-to-cloud/",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.JS_OPEN,
                intendedTargetUrl = null,
                tapType = "download"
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
        assertEquals(RedirectAction.ALLOW, sameSiteGenerate.action)
    }

    @Test
    fun nodeVmSimulatesSafelinkRobotTapCountdownAndPostSubmitWithoutSuppressing() {
        val nodeAvailable = runCatching {
            ProcessBuilder("node", "-v").start().waitFor() == 0
        }.getOrDefault(false)
        if (!nodeAvailable) return

        val earlyFile = Files.createTempFile("udm_safelink_early_", ".js").toFile()
        val cosmeticFile = Files.createTempFile("udm_safelink_cosmetic_", ".js").toFile()
        val runnerFile = Files.createTempFile("udm_safelink_vm_", ".js").toFile()
        try {
            earlyFile.writeText(AdBlockEngine.EARLY_SHIELD_JS)
            cosmeticFile.writeText(AdBlockEngine.COSMETIC_ADBLOCK_JS)
            runnerFile.writeText(
                """
                const fs = require('fs');
                const vm = require('vm');
                const assert = require('assert');

                const earlySrc = fs.readFileSync(process.argv[2], 'utf8');
                const cosmeticSrc = fs.readFileSync(process.argv[3], 'utf8');

                let nowMs = 1000000;
                const MockDate = { now: () => nowMs };

                const formSubmits = [];
                const anchorClicks = [];
                const popupCalls = [];
                const listeners = {};

                function EventTarget() {}
                EventTarget.prototype.addEventListener = function(type, fn, opts) {
                  if (this === doc) {
                    listeners[type] = listeners[type] || [];
                    listeners[type].push(fn);
                  }
                };
                EventTarget.prototype.dispatchEvent = function(evt) { return true; };
                function Document() {}
                Document.prototype = Object.create(EventTarget.prototype);
                function HTMLAnchorElement() {}
                HTMLAnchorElement.prototype = Object.create(EventTarget.prototype);
                HTMLAnchorElement.prototype.click = function() { anchorClicks.push(this.href || this.getAttribute('href')); };
                function HTMLFormElement() {}
                HTMLFormElement.prototype.submit = function() { formSubmits.push(this.getAttribute('action') || ''); };
                function MutationObserver() { this.observe = () => {}; this.disconnect = () => {}; }
                function Element() {}

                const robotDiv = {
                  tagName: 'DIV',
                  id: 'wpsafe-human-btn',
                  className: 'wpsafe-verify-box',
                  innerText: "I'm Not a Robot",
                  textContent: "I'm Not a Robot",
                  innerHTML: "I'm Not a Robot",
                  style: { properties: {}, setProperty(k, v) { this.properties[k] = v; } },
                  classList: { add() {}, contains() { return false; } },
                  getAttribute(k) { return k === 'class' ? this.className : (k === 'id' ? this.id : ''); },
                  hasAttribute() { return false; },
                  closest() { return null; },
                  querySelector() { return null; },
                  querySelectorAll() { return []; },
                  getBoundingClientRect: () => ({ width: 200, height: 48 })
                };

                const doc = Object.create(Document.prototype);
                doc.hidden = false;
                doc.documentElement = { tagName: 'HTML', style: { setProperty() {} } };
                doc.body = { tagName: 'BODY', children: [robotDiv] };
                doc.head = { appendChild() {} };
                doc.getElementById = () => null;
                doc.createElement = (tag) => ({ tagName: tag.toUpperCase(), style: { setProperty() {} }, classList: { add() {}, contains() { return false; } } });
                doc.querySelector = () => null;
                doc.querySelectorAll = (sel) => (sel.indexOf('div') >= 0 ? [robotDiv] : []);
                doc.elementsFromPoint = () => [robotDiv];

                const sandbox = {
                  console,
                  URL,
                  Date: MockDate,
                  RegExp,
                  Object,
                  String,
                  Array,
                  Math,
                  Promise,
                  DOMException: Error,
                  setTimeout: () => 0,
                  clearTimeout: () => {},
                  getComputedStyle: () => ({ display: 'block', visibility: 'visible', position: 'static', opacity: '1', backgroundColor: '#fff', cursor: 'default' }),
                  navigator: { userActivation: { isActive: false }, serviceWorker: { register: () => Promise.resolve() } },
                  location: { href: 'https://en.thenaukriadda.com/how-does-your-device-know/', hostname: 'en.thenaukriadda.com' },
                  EventTarget,
                  Document,
                  HTMLAnchorElement,
                  HTMLFormElement,
                  MutationObserver,
                  Element,
                  document: doc,
                  innerWidth: 400,
                  innerHeight: 800,
                  UDMBridge: {
                    isShieldActiveForUrl: () => true,
                    onPopupAttempt: (u, allowed) => popupCalls.push({ u, allowed }),
                    onTapClassified: () => {},
                    onJsNavigationAttempt: () => {}
                  },
                  open: () => null
                };
                sandbox.window = sandbox;
                vm.createContext(sandbox);

                vm.runInContext(earlySrc, sandbox);
                vm.runInContext(cosmeticSrc, sandbox);

                // Cosmetic sweep must never hide the WP Safelink robot/verify node
                assert.strictEqual(robotDiv.style.properties['display'], undefined, 'WP Safelink button must remain visible');

                // Simulate user tapping "I'm Not a Robot"
                (listeners['click'] || []).forEach(fn => fn({ type: 'click', target: robotDiv, clientX: 100, clientY: 50 }));
                assert.strictEqual(sandbox.__udmLastTap.tapType, 'download', 'Robot button tap should be classified as download');
                assert.strictEqual(sandbox.__udmLastTap.isButton, true, 'Robot button tap should mark isButton=true');

                // Simulate 7-second countdown timer (beyond old 4.5s limit, within 30s connected limit)
                nowMs += 7000;

                // 1. Safelink POST form with target=_blank must submit normally
                const safelinkForm = Object.create(HTMLFormElement.prototype);
                safelinkForm.method = 'post';
                safelinkForm.target = '_blank';
                safelinkForm.getAttribute = (k) => (k === 'action' ? 'https://en.thenaukriadda.com/from-chips-to-cloud/' : (k === 'method' ? 'POST' : null));
                safelinkForm.submit();
                assert.strictEqual(formSubmits.length, 1, 'Safelink POST form must submit after countdown');

                // 2. Connected Generate link <a> click after 7s countdown must succeed
                const connectedAnchor = Object.create(HTMLAnchorElement.prototype);
                connectedAnchor.href = 'https://files.example-cdn.org/download-page';
                connectedAnchor.target = '_blank';
                connectedAnchor.isConnected = true;
                connectedAnchor.hasAttribute = () => false;
                connectedAnchor.getAttribute = () => connectedAnchor.href;
                connectedAnchor.click();
                assert.strictEqual(anchorClicks.length, 1, 'Connected Generate Link anchor click after 7s countdown must succeed');

                // 3. Disconnected off-DOM cross-site popunder after 7s must still be blocked
                const popunderAnchor = Object.create(HTMLAnchorElement.prototype);
                popunderAnchor.href = 'https://promo-popunder.example/landing';
                popunderAnchor.target = '_blank';
                popunderAnchor.isConnected = false;
                popunderAnchor.hasAttribute = () => false;
                popunderAnchor.getAttribute = () => popunderAnchor.href;
                popunderAnchor.click();
                assert.strictEqual(anchorClicks.length, 1, 'Disconnected off-DOM popunder after 7s must remain blocked');

                console.log('SAFELINK_VM_OK');
                """.trimIndent()
            )
            val proc = ProcessBuilder("node", runnerFile.absolutePath, earlyFile.absolutePath, cosmeticFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().use { it.readText() }
            val exit = proc.waitFor()
            assertEquals("Safelink Node VM runner failed:\n$output", 0, exit)
            assertTrue("Expected SAFELINK_VM_OK marker, got:\n$output", output.contains("SAFELINK_VM_OK"))
        } finally {
            earlyFile.delete()
            cosmeticFile.delete()
            runnerFile.delete()
        }
    }
}
