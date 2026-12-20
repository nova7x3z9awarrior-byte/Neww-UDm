package com.example

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.DEFAULT_FILTER_LISTS
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.download.DownloadEngine
import com.example.network.CloudflareDohDns
import com.example.security.VaultCrypto
import com.example.ui.UdmViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("UDM", appName)
  }

  @Test
  fun `vaultCrypto encrypts passwords with AES-GCM and hashes PINs with PBKDF2`() {
    val secret = "SuperSecret!2026"
    val encrypted = VaultCrypto.encryptPassword(secret)
    assertTrue(encrypted.startsWith("v1:gcm:"))
    assertNotEquals(secret, encrypted)
    assertEquals(secret, VaultCrypto.decryptPassword(encrypted))

    // Legacy Base64 migration fallback
    val legacyB64 = android.util.Base64.encodeToString(secret.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
    assertEquals(secret, VaultCrypto.decryptPassword(legacyB64))

    // PBKDF2 PIN hashing & legacy plaintext verification
    val hashedPin = VaultCrypto.hashPin("4829")
    assertTrue(VaultCrypto.isPinHash(hashedPin))
    assertTrue(VaultCrypto.verifyPin("4829", hashedPin))
    assertFalse(VaultCrypto.verifyPin("0000", hashedPin))
    assertTrue(VaultCrypto.verifyPin("1234", "1234"))
    assertFalse(VaultCrypto.verifyPin("9999", "1234"))
  }

  @Test
  fun `doh bypasses IP literals and downloadEngine guesses audio and ts MIME types`() {
    val doh = CloudflareDohDns { true }
    val addrs = doh.lookup("127.0.0.1")
    assertFalse(addrs.isEmpty())
    assertEquals("127.0.0.1", addrs.first().hostAddress)

    assertEquals("video/mp2ts", DownloadEngine.guessMimeType("segment.ts"))
    assertEquals("audio/aac", DownloadEngine.guessMimeType("track.aac"))
    assertEquals("audio/mpeg", DownloadEngine.guessMimeType("podcast.m4a"))
    assertEquals("video/mp4", DownloadEngine.guessMimeType("movie.mp4"))
  }

  @Test
  fun `redirectSettingsPersistAndViewModelActionsWorkEndToEnd`() = runBlocking {
    val app = ApplicationProvider.getApplicationContext<UdmApplication>()
    val vm = UdmViewModel(app)

    // 1. SettingsRepository persists RedirectProtectionMode & allowedRedirectPairs across JSON export/import
    app.settingsRepository.update {
      it.copy(
        redirectProtectionMode = RedirectProtectionMode.STRICT,
        allowedRedirectPairs = mapOf("news.example" to setOf("cdn-docs.org"))
      )
    }
    val exported = app.settingsRepository.exportJson()
    assertTrue(exported.contains("STRICT"))
    assertTrue(exported.contains("cdn-docs.org"))
    app.settingsRepository.update {
      it.copy(redirectProtectionMode = RedirectProtectionMode.DISABLED, allowedRedirectPairs = emptyMap())
    }
    assertTrue(app.settingsRepository.importJson(exported))
    val imported = app.settingsRepository.getCurrent()
    assertEquals(RedirectProtectionMode.STRICT, imported.redirectProtectionMode)
    assertTrue(imported.allowedRedirectPairs["news.example"]?.contains("cdn-docs.org") == true)

    // 2. ViewModel Allow (one-time) issues single-use token and keeps destination intact
    vm.requestRedirectPermission(
      tabId = "tab_initial",
      targetUrl = "https://once-target.example/landing?id=7",
      isPopup = false,
      sourceUrl = "https://origin.example/page",
      reason = "Suspicious automatic JavaScript redirect detected"
    )
    assertNotNull(vm.pendingRedirect.value)
    vm.allowRedirectOnce()
    assertNull(vm.pendingRedirect.value)
    assertTrue(
      vm.redirectProtectionEngine.consumeOneTimeApproval("tab_initial", "https://once-target.example/landing?id=7")
    )
    assertFalse(
      vm.redirectProtectionEngine.consumeOneTimeApproval("tab_initial", "https://once-target.example/landing?id=7")
    )
    assertFalse(vm.isRedirectAlreadyAllowed("https://origin.example/page", "https://once-target.example/landing?id=7"))

    // 3. ViewModel Always allow remembers pair synchronously + persists
    vm.requestRedirectPermission(
      tabId = "tab_initial",
      targetUrl = "https://trusted-partner.org/file",
      isPopup = false,
      sourceUrl = "https://origin.example/page"
    )
    vm.allowRedirectAlways()
    assertTrue(vm.isRedirectAlreadyAllowed("https://origin.example/page", "https://trusted-partner.org/other"))

    // 4. ViewModel Block records 5s cooldown and clears duplicate queued redirects without navigating
    vm.requestRedirectPermission(
      tabId = "tab_initial",
      targetUrl = "https://spam-promo.net/offer1",
      isPopup = true,
      sourceUrl = "https://origin.example/page"
    )
    vm.blockPendingRedirect()
    assertTrue(vm.redirectProtectionEngine.isWithinBlockCooldown("tab_initial", "https://spam-promo.net/offer2"))
    assertTrue(vm.shieldsStats.value.popupsBlocked >= 1)

    // 4b. Persistent blockedRedirectPairs + Add/Toggle/Update/Remove redirect rule CRUD
    assertTrue(vm.isRedirectAlreadyBlocked("https://origin.example/page", "https://spam-promo.net/other"))
    assertTrue(vm.addRedirectRule(sourceInput = "*", targetInput = "mirror-dl.org", allow = false))
    assertTrue(vm.isRedirectAlreadyBlocked("https://any.example/item", "https://mirror-dl.org/file"))
    vm.toggleRedirectRuleDisposition(sourceOrWildcard = "*", target = "mirror-dl.org", currentlyAllowed = false)
    assertFalse(vm.isRedirectAlreadyBlocked("https://any.example/item", "https://mirror-dl.org/file"))
    assertTrue(vm.isRedirectAlreadyAllowed("https://any.example/item", "https://mirror-dl.org/file"))
    assertTrue(
      vm.updateRedirectRule(
        oldSource = "*",
        oldTarget = "mirror-dl.org",
        oldAllowed = true,
        newSourceInput = "host-site.example",
        newTargetInput = "mirror-dl2.org",
        newAllowed = false
      )
    )
    assertTrue(vm.isRedirectAlreadyBlocked("https://host-site.example/x", "https://mirror-dl2.org/y"))
    vm.removeRedirectRule(sourceOrWildcard = "host-site.example", target = "mirror-dl2.org", allow = false)
    assertFalse(vm.isRedirectAlreadyBlocked("https://host-site.example/x", "https://mirror-dl2.org/y"))

    // 5. Reset to ad-blocking & redirect defaults restores Standard modes & all 11 built-in filter lists
    vm.setRedirectProtectionMode(RedirectProtectionMode.DISABLED)
    vm.setProtectionMode(ProtectionMode.STRICT)
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    withContext(Dispatchers.IO) { Thread.sleep(100L) }
    vm.resetAdBlockingDefaults()
    repeat(10) {
      Shadows.shadowOf(Looper.getMainLooper()).idle()
      if (app.settingsRepository.getCurrent().protectionMode == ProtectionMode.STANDARD &&
        app.settingsRepository.getCurrent().redirectProtectionMode == RedirectProtectionMode.STANDARD
      ) {
        return@repeat
      }
      withContext(Dispatchers.IO) { Thread.sleep(50L) }
    }
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    val defaults = app.settingsRepository.getCurrent()
    assertEquals(ProtectionMode.STANDARD, defaults.protectionMode)
    assertEquals(RedirectProtectionMode.STANDARD, defaults.redirectProtectionMode)
    assertEquals(PopupPolicy.ASK_ME, defaults.popupPolicy)
    assertEquals(DEFAULT_FILTER_LISTS.size, defaults.filterLists.count { it.enabled })
    assertTrue(defaults.allowedRedirectPairs.isEmpty())
    assertTrue(defaults.blockedRedirectPairs.isEmpty())
    assertTrue(defaults.allowedRedirectDomains.isEmpty())
    assertTrue(defaults.blockedRedirectDomains.isEmpty())
  }

  @Test
  fun `defaultSettingsAreBalancedStandardAndBackgroundTabKeepsActiveTab`() {
    val freshDefaults = com.example.data.preferences.UdmSettings()
    assertEquals(ProtectionMode.STANDARD, freshDefaults.protectionMode)
    assertEquals(RedirectProtectionMode.STANDARD, freshDefaults.redirectProtectionMode)
    assertEquals(PopupPolicy.ASK_ME, freshDefaults.popupPolicy)
    assertTrue(freshDefaults.adBlocking)
    assertTrue(freshDefaults.blockPopups)
    assertEquals(DEFAULT_FILTER_LISTS.size, freshDefaults.filterLists.size)
    assertTrue(freshDefaults.filterLists.all { it.enabled })

    val app = ApplicationProvider.getApplicationContext<UdmApplication>()
    val vm = UdmViewModel(app)
    val initialActiveId = vm.activeBrowserTabId.value
    val initialCount = vm.browserTabs.value.size

    // Open in background tab should append tab without switching active tab
    vm.addBrowserTab(url = "https://background.example.org/post", switchToTab = false)
    assertEquals(initialCount + 1, vm.browserTabs.value.size)
    assertEquals(initialActiveId, vm.activeBrowserTabId.value)
    assertEquals("https://background.example.org/post", vm.browserTabs.value.last().url)

    // Open in new tab (foreground) should switch active tab
    vm.addBrowserTab(url = "https://foreground.example.org/post", switchToTab = true)
    assertEquals(initialCount + 2, vm.browserTabs.value.size)
    assertEquals(vm.browserTabs.value.last().id, vm.activeBrowserTabId.value)
    assertEquals("https://foreground.example.org/post", vm.browserTabs.value.last().url)
  }

  @Test
  fun `openUrlInActiveOrNewTab triggers search url and marks user history grace`() {
    val app = ApplicationProvider.getApplicationContext<UdmApplication>()
    val vm = UdmViewModel(app)
    val tabId = vm.activeBrowserTabId.value

    assertFalse(vm.isWithinUserHistoryNav(tabId))
    vm.openUrlInActiveOrNewTab("kotlin android compose", newTab = false)

    val active = vm.browserTabs.value.first { it.id == tabId }
    assertTrue(active.url.startsWith("https://"))
    assertTrue(active.url.contains("kotlin"))
    assertTrue(vm.isWithinUserHistoryNav(tabId))
    assertFalse(vm.isWithinUserHistoryNav("other_unrelated_tab"))
    assertTrue(vm.redirectProtectionEngine.consumeOneTimeApproval(tabId, active.url))
  }

  @Test
  fun `curatedAssetRulesLoadOver4000AndPreserveSearchAndAuthCompat`() {
    val app = ApplicationProvider.getApplicationContext<UdmApplication>()
    assertTrue("Expected > 4000 adblock rules, got ${app.adBlockEngine.totalRuleCount}", app.adBlockEngine.totalRuleCount > 4000)
    assertFalse(app.adBlockEngine.isPopupOrAdNavigation("https://www.google.com/search?q=android"))
    assertEquals(
      com.example.browser.BlockVerdict.ALLOW,
      app.adBlockEngine.evaluateRequest("https://accounts.google.com/o/oauth2/v2/auth", "example.com", true, false, emptyList())
    )
  }

  @Test
  fun `browserTabSerializer roundTripsTabsAndHandlesMalformedJson`() {
    val tabs = listOf(
      com.example.ui.BrowserTab(id = "tab-1", url = "https://example.com/a", title = "A", desktopSite = false),
      com.example.ui.BrowserTab(id = "tab-2", url = "https://example.org/b", title = "B", desktopSite = true)
    )
    val encoded = com.example.ui.BrowserTabSerializer.encodeTabsJson(tabs, "tab-2")
    val decoded = com.example.ui.BrowserTabSerializer.decodeTabsJson(encoded)
    assertNotNull(decoded)
    assertEquals(2, decoded!!.tabs.size)
    assertEquals("tab-2", decoded.activeTabId)
    assertEquals("https://example.com/a", decoded.tabs[0].url)
    assertTrue(decoded.tabs[1].desktopSite)
    assertNull(com.example.ui.BrowserTabSerializer.decodeTabsJson("{not-json"))
  }
}


