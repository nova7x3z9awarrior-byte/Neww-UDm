package com.example.browser

import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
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
}
