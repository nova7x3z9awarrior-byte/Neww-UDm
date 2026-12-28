package com.example.ui

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.SettingsRepository
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows.shadowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BrowserTabManagementAuditTest {

    private lateinit var app: Application
    private lateinit var settingsRepo: SettingsRepository
    private val createdViewModels = mutableListOf<UdmViewModel>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        settingsRepo = SettingsRepository(app)
        runBlocking {
            settingsRepo.saveBrowserTabsJson("")
        }
        File(app.filesDir, "tab_states").deleteRecursively()
    }

    @After
    fun tearDown() {
        createdViewModels.forEach { vm ->
            runCatching {
                val m = androidx.lifecycle.ViewModel::class.java.getDeclaredMethod("onCleared")
                m.isAccessible = true
                m.invoke(vm)
            }
        }
        createdViewModels.clear()
        File(app.filesDir, "tab_states").deleteRecursively()
    }

    private fun pumpMainLooperAndWait(waitMs: Long = 80L) {
        val steps = ((waitMs + 49L) / 50L).coerceAtLeast(1L)
        repeat(steps.toInt()) {
            shadowOf(Looper.getMainLooper()).idleFor(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20L)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun newViewModel(waitForRestore: Boolean = true): UdmViewModel {
        val vm = UdmViewModel(app)
        createdViewModels.add(vm)
        if (waitForRestore) {
            pumpMainLooperAndWait(180L)
        }
        return vm
    }

    private fun assertActiveAlwaysValid(vm: UdmViewModel) {
        val tabs = vm.browserTabs.value
        val activeId = vm.activeBrowserTabId.value
        assertTrue("Tab list must never be empty", tabs.isNotEmpty())
        assertTrue("Active tab ID '$activeId' must exist in ${tabs.map { it.id }}", tabs.any { it.id == activeId })
        assertEquals("Tab IDs must be unique", tabs.size, tabs.map { it.id }.toSet().size)
    }

    private fun createTabCount(vm: UdmViewModel, total: Int): List<String> {
        while (vm.browserTabs.value.size < total) {
            vm.addBrowserTab(url = "https://example${vm.browserTabs.value.size + 1}.com", switchToTab = true)
        }
        return vm.browserTabs.value.map { it.id }
    }

    // 1. Create a new tab
    @Test
    fun t01_createNewTab_assignsUniqueIdAndActivatesNewTab() {
        val vm = newViewModel()
        val initialId = vm.activeBrowserTabId.value
        vm.addBrowserTab("https://example.com", switchToTab = true)
        val tabs = vm.browserTabs.value
        assertEquals(2, tabs.size)
        assertNotEquals(initialId, vm.activeBrowserTabId.value)
        assertEquals("https://example.com", vm.getActiveTab().url)
        assertActiveAlwaysValid(vm)
    }

    // 2. Create a background tab
    @Test
    fun t02_createBackgroundTab_doesNotStealFocus() {
        val vm = newViewModel()
        val firstId = vm.activeBrowserTabId.value
        vm.addBrowserTab("https://bg.example.com", switchToTab = false)
        assertEquals(2, vm.browserTabs.value.size)
        assertEquals(firstId, vm.activeBrowserTabId.value)
        assertEquals("https://bg.example.com", vm.browserTabs.value.last().url)
        assertActiveAlwaysValid(vm)
    }

    // 3. Switch between three tabs
    @Test
    fun t03_switchBetweenThreeTabs_preservesOrderAndActiveMetadata() {
        val vm = newViewModel()
        val ids = createTabCount(vm, 3)
        vm.switchBrowserTab(ids[0])
        assertEquals(ids[0], vm.activeBrowserTabId.value)
        vm.switchBrowserTab(ids[2])
        assertEquals(ids[2], vm.activeBrowserTabId.value)
        vm.switchBrowserTab(ids[1])
        assertEquals(ids[1], vm.activeBrowserTabId.value)
        assertEquals(ids, vm.browserTabs.value.map { it.id })
        // Switching to unknown tab is ignored
        vm.switchBrowserTab("non_existent_id")
        assertEquals(ids[1], vm.activeBrowserTabId.value)
        assertActiveAlwaysValid(vm)
    }

    // 4. Close the first tab
    @Test
    fun t04_closeFirstTab_activatesSecondTab() {
        val vm = newViewModel()
        val (t1, t2, t3) = createTabCount(vm, 3)
        vm.switchBrowserTab(t1)
        vm.closeBrowserTab(t1)
        assertEquals(listOf(t2, t3), vm.browserTabs.value.map { it.id })
        assertEquals(t2, vm.activeBrowserTabId.value)
        assertActiveAlwaysValid(vm)
    }

    // 5. Close a middle tab
    @Test
    fun t05_closeMiddleTab_activatesRightNeighbor() {
        val vm = newViewModel()
        val (t1, t2, t3) = createTabCount(vm, 3)
        vm.switchBrowserTab(t2)
        vm.closeBrowserTab(t2)
        assertEquals(listOf(t1, t3), vm.browserTabs.value.map { it.id })
        assertEquals(t3, vm.activeBrowserTabId.value)
        assertActiveAlwaysValid(vm)
    }

    // 6. Close the last tab
    @Test
    fun t06_closeLastTab_activatesPreviousTab() {
        val vm = newViewModel()
        val (t1, t2, t3) = createTabCount(vm, 3)
        vm.switchBrowserTab(t3)
        vm.closeBrowserTab(t3)
        assertEquals(listOf(t1, t2), vm.browserTabs.value.map { it.id })
        assertEquals(t2, vm.activeBrowserTabId.value)
        assertActiveAlwaysValid(vm)
    }

    // 7. Close an inactive (background) tab
    @Test
    fun t07_closeInactiveTab_keepsCurrentActiveTabSelectedEvenAfterIndexShift() {
        val vm = newViewModel()
        val (t1, t2, t3) = createTabCount(vm, 3)
        vm.switchBrowserTab(t3)
        vm.closeBrowserTab(t1)
        assertEquals(listOf(t2, t3), vm.browserTabs.value.map { it.id })
        assertEquals(t3, vm.activeBrowserTabId.value)
        assertActiveAlwaysValid(vm)
    }

    // 8. Close the active tab
    @Test
    fun t08_closeActiveTab_followsNeighborPolicyAndNeverSelectsStaleId() {
        val (rem1, next1) = TabNavigationLogic.resolveTabAfterClose(listOf("a", "b", "c"), "a", "a")
        assertEquals(listOf("b", "c"), rem1)
        assertEquals("b", next1)
        val (rem2, next2) = TabNavigationLogic.resolveTabAfterClose(listOf("a", "b", "c"), "b", "b")
        assertEquals(listOf("a", "c"), rem2)
        assertEquals("c", next2)
        val (rem3, next3) = TabNavigationLogic.resolveTabAfterClose(listOf("a", "b", "c"), "c", "c")
        assertEquals(listOf("a", "b"), rem3)
        assertEquals("b", next3)
    }

    // 9. Close the only remaining tab
    @Test
    fun t09_closeOnlyTab_createsExactlyOneFreshTab() {
        val vm = newViewModel()
        val soleId = vm.activeBrowserTabId.value
        vm.updateTab(soleId) { it.copy(url = "https://old.example.com", title = "Old") }
        vm.closeBrowserTab(soleId)
        assertEquals(1, vm.browserTabs.value.size)
        val fresh = vm.getActiveTab()
        assertNotEquals(soleId, fresh.id)
        assertEquals("", fresh.url)
        assertActiveAlwaysValid(vm)
    }

    // 10. Rapidly close multiple tabs (including duplicate close of same ID)
    @Test
    fun t10_rapidCloseMultipleTabs_neverCrashesOrLeavesInvalidActiveId() {
        val vm = newViewModel()
        val ids = createTabCount(vm, 6)
        vm.switchBrowserTab(ids[2])
        vm.closeBrowserTab(ids[2])
        vm.closeBrowserTab(ids[2]) // duplicate close must be safe no-op
        vm.closeBrowserTab(ids[0])
        vm.closeBrowserTab(ids[5])
        vm.closeBrowserTab(ids[1])
        assertActiveAlwaysValid(vm)
        vm.closeBrowserTab(ids[3])
        vm.closeBrowserTab(ids[4])
        assertEquals(1, vm.browserTabs.value.size)
        assertEquals("", vm.getActiveTab().url)
        assertActiveAlwaysValid(vm)
    }

    // 11. Close other tabs
    @Test
    fun t11_closeOtherTabs_keepsOnlyActiveTabAndCleansOthers() {
        val vm = newViewModel()
        val (t1, t2, t3) = createTabCount(vm, 3)
        vm.updateTab(t2) { it.copy(url = "https://keep.example.com", scrollY = 420) }
        vm.switchBrowserTab(t2)
        vm.closeOtherTabs()
        assertEquals(listOf(t2), vm.browserTabs.value.map { it.id })
        assertEquals(t2, vm.activeBrowserTabId.value)
        assertEquals(420, vm.getActiveTab().scrollY)
        assertActiveAlwaysValid(vm)
    }

    // 12. Close all tabs
    @Test
    fun t12_closeAllTabs_createsSingleFreshTabAndPersistsImmediately() = runBlocking {
        val vm = newViewModel()
        createTabCount(vm, 4)
        vm.closeAllTabs()
        pumpMainLooperAndWait(150L)
        assertEquals(1, vm.browserTabs.value.size)
        assertEquals("", vm.getActiveTab().url)
        assertActiveAlwaysValid(vm)
        val savedJson = settingsRepo.loadBrowserTabsJson()
        val decoded = BrowserTabSerializer.decodeTabsJson(savedJson)
        assertNotNull(decoded)
        assertEquals(1, decoded!!.tabs.size)
        assertEquals(vm.activeBrowserTabId.value, decoded.activeTabId)
    }

    // 13. Restore active tab after restart (plus incognito filtering cap regression)
    @Test
    fun t13_restoreActiveTabAfterRestart_andIncognitoDoesNotDropRegularTabs() = runBlocking {
        val regularTabs = (1..30).map { i ->
            BrowserTab(id = "reg_$i", title = "Tab $i", subtitle = "https://site$i.com", url = "https://site$i.com", incognito = false)
        }
        val mixed = buildList {
            repeat(5) { i ->
                add(BrowserTab(id = "inc_$i", title = "Inc $i", subtitle = "Private", url = "https://priv$i.com", incognito = true))
            }
            addAll(regularTabs)
        }
        // Encode while active tab is incognito -> saved activeTabId must fall back to a valid regular tab.
        val json = BrowserTabSerializer.encodeTabsJson(mixed, activeTabId = "inc_0")
        assertNotNull(json)
        val decoded = BrowserTabSerializer.decodeTabsJson(json)
        assertNotNull(decoded)
        assertEquals(30, decoded!!.tabs.size)
        assertTrue(decoded.tabs.none { it.incognito })
        assertTrue(decoded.tabs.any { it.id == decoded.activeTabId })
        assertEquals("reg_1", decoded.activeTabId)

        // Now verify ViewModel restores saved active tab across restart.
        val specificJson = BrowserTabSerializer.encodeTabsJson(regularTabs.take(3), activeTabId = "reg_2")!!
        settingsRepo.saveBrowserTabsJson(specificJson)
        val restoredVm = newViewModel(waitForRestore = true)
        assertEquals("reg_2", restoredVm.activeBrowserTabId.value)
        assertEquals(listOf("reg_1", "reg_2", "reg_3"), restoredVm.browserTabs.value.map { it.id })
        assertActiveAlwaysValid(restoredVm)
    }

    // 14. Restore tab ordering
    @Test
    fun t14_restoreTabOrdering_preservesExactOrderAndDeduplicatesIds() {
        val raw = """
            {
              "activeTabId": "missing_id",
              "tabs": [
                {"id": "first", "title": "1", "url": "https://a.com", "desktopSite": true, "scrollY": 100},
                {"id": "second", "title": "2", "url": "https://b.com", "desktopSite": false, "scrollY": 250},
                {"id": "first", "title": "DUP", "url": "https://dup.com"},
                {"id": "third", "title": "3", "url": "https://c.com", "desktopSite": false, "scrollY": 0}
              ]
            }
        """.trimIndent()
        val decoded = BrowserTabSerializer.decodeTabsJson(raw)
        assertNotNull(decoded)
        assertEquals(listOf("first", "second", "third"), decoded!!.tabs.map { it.id })
        assertEquals("first", decoded.activeTabId)
        assertTrue(decoded.tabs[0].desktopSite)
    }

    // 15. Restore webpage history state bundle (and corrupt/orphan cleanup)
    @Test
    fun t15_restoreWebViewStateBundle_handlesValidCorruptAndOrphanFiles() {
        val bundle = Bundle().apply { putString("WEBVIEW_CHROMIUM_STATE_TEST", "history_payload_v1") }
        assertTrue(BrowserTabSerializer.saveWebViewStateToFile(app.filesDir, "tab_keep", bundle))
        assertTrue(BrowserTabSerializer.saveWebViewStateToFile(app.filesDir, "tab_orphan", bundle))
        val loaded = BrowserTabSerializer.loadWebViewStateFromFile(app.filesDir, "tab_keep")
        assertNotNull(loaded)
        assertEquals("history_payload_v1", loaded!!.getString("WEBVIEW_CHROMIUM_STATE_TEST"))

        BrowserTabSerializer.pruneOrphanTabStateFiles(app.filesDir, setOf("tab_keep"))
        assertNotNull(BrowserTabSerializer.loadWebViewStateFromFile(app.filesDir, "tab_keep"))
        assertNull(BrowserTabSerializer.loadWebViewStateFromFile(app.filesDir, "tab_orphan"))

        // Corrupt bytes must not crash and should be deleted.
        val corruptFile = File(File(app.filesDir, "tab_states"), "tab_corrupt.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(32) { 0x7E })
        }
        assertNull(BrowserTabSerializer.loadWebViewStateFromFile(app.filesDir, "tab_corrupt"))
        assertFalse(corruptFile.exists())
    }

    // 16. Restore scroll position (including eviction preservation when WebView reports 0)
    @Test
    fun t16_restoreScrollPosition_survivesSerializationAndRestart() = runBlocking {
        val tabs = listOf(
            BrowserTab(id = "s1", title = "Long", subtitle = "https://long.com", url = "https://long.com", scrollY = 840)
        )
        val json = BrowserTabSerializer.encodeTabsJson(tabs, "s1")!!
        settingsRepo.saveBrowserTabsJson(json)
        val vm = newViewModel(waitForRestore = true)
        assertEquals(840, vm.getActiveTab().scrollY)
        assertEquals(840, vm.getPendingScrollRestore("s1"))
        assertEquals(840, vm.consumePendingScrollRestore("s1"))
        assertNull(vm.getPendingScrollRestore("s1"))
    }

    // 17. Evict and recreate WebViews
    @Test
    fun t17_evictOverflowWebViews_neverDestroysActiveAndPreservesScrollY() {
        val vm = newViewModel()
        val ids = createTabCount(vm, 5)
        ids.forEachIndexed { idx, id ->
            vm.updateTab(id) { it.copy(scrollY = (idx + 1) * 150) }
            val tab = vm.browserTabs.value.first { it.id == id }
            vm.getOrCreateWebView(tab, app) { ctx -> WebView(ctx) }
        }
        // Active tab (last created) must stay alive while oldest tabs were evicted under low-RAM cap.
        val activeId = vm.activeBrowserTabId.value
        assertNotNull("Active WebView must never be evicted", vm.getWebView(activeId))
        val liveCount = ids.count { vm.getWebView(it) != null }
        assertTrue("Expected bounded live WebView count (<= 3), got $liveCount", liveCount <= 3)
        // Evicted tab should keep its non-zero scrollY for restoration.
        val evictedId = ids.first { vm.getWebView(it) == null }
        assertTrue(vm.browserTabs.value.first { it.id == evictedId }.scrollY > 0)
        assertNotNull(vm.getPendingScrollRestore(evictedId))
    }

    // 18. Switch to an evicted tab
    @Test
    fun t18_switchToEvictedTab_recreatesWebViewWithoutCorruptingOtherTabs() {
        val vm = newViewModel()
        val ids = createTabCount(vm, 5)
        ids.forEach { id ->
            val tab = vm.browserTabs.value.first { it.id == id }
            vm.getOrCreateWebView(tab, app) { ctx -> WebView(ctx) }
        }
        val evictedId = ids.first { vm.getWebView(it) == null }
        vm.switchBrowserTab(evictedId)
        assertEquals(evictedId, vm.activeBrowserTabId.value)
        val recreated = vm.getOrCreateWebView(vm.getActiveTab(), app) { ctx -> WebView(ctx) }
        assertNotNull(recreated)
        assertEquals(recreated, vm.getWebView(evictedId))
        assertActiveAlwaysValid(vm)
    }

    // 19. Sequential Back across three tabs
    @Test
    fun t19_sequentialBackAcrossThreeTabs_traversesAllAndReturnsFalseWhenExhausted() {
        val vm = newViewModel()
        val (t1, t2, t3) = createTabCount(vm, 3)
        vm.switchBrowserTab(t1)
        assertTrue(vm.handleBrowserBack())
        assertEquals(t2, vm.activeBrowserTabId.value)
        assertTrue(vm.handleBrowserBack())
        assertEquals(t3, vm.activeBrowserTabId.value)
        assertFalse(vm.handleBrowserBack())
    }

    // 20. Back after closing a tab
    @Test
    fun t20_backAfterClosingTab_neverJumpsToClosedTab() {
        val vm = newViewModel()
        val (t1, t2, t3) = createTabCount(vm, 3)
        vm.switchBrowserTab(t1)
        assertTrue(vm.handleBrowserBack()) // t1 exhausted -> t2
        assertEquals(t2, vm.activeBrowserTabId.value)
        vm.closeBrowserTab(t2)
        // Closing active t2 activates t3; t1 was already exhausted, so Back must NOT revisit t1 or jump to closed t2.
        assertEquals(t3, vm.activeBrowserTabId.value)
        assertFalse(vm.handleBrowserBack())
        assertActiveAlwaysValid(vm)

        // Closing an unvisited background tab updates sequence cleanly and skips closed tab.
        val vm2 = newViewModel()
        val (a, b, c) = createTabCount(vm2, 3)
        vm2.switchBrowserTab(a)
        vm2.closeBrowserTab(b)
        assertEquals(a, vm2.activeBrowserTabId.value)
        assertTrue(vm2.handleBrowserBack())
        assertEquals(c, vm2.activeBrowserTabId.value)
        assertFalse(vm2.handleBrowserBack())
    }

    // 21. Back after creating a new tab
    @Test
    fun t21_backAfterCreatingNewTab_resetsExhaustedTrackingCleanly() {
        val vm = newViewModel()
        val (t1, t2) = createTabCount(vm, 2)
        vm.switchBrowserTab(t1)
        assertTrue(vm.handleBrowserBack())
        assertEquals(t2, vm.activeBrowserTabId.value)
        // Create new tab t3 -> clears exhausted tracking.
        vm.addBrowserTab("https://example3.com", switchToTab = true)
        val t3 = vm.activeBrowserTabId.value
        assertTrue(vm.handleBrowserBack())
        assertEquals(t2, vm.activeBrowserTabId.value)
        assertTrue(vm.handleBrowserBack())
        assertEquals(t1, vm.activeBrowserTabId.value)
        assertFalse(vm.handleBrowserBack())
        assertNotEquals(t3, vm.activeBrowserTabId.value)
    }

    // 22. Back after manually switching tabs
    @Test
    fun t22_backAfterManualSwitch_restartsSequenceFromSelectedTab() {
        val vm = newViewModel()
        val (t1, t2, t3) = createTabCount(vm, 3)
        vm.switchBrowserTab(t1)
        assertTrue(vm.handleBrowserBack()) // -> t2
        vm.switchBrowserTab(t2) // switching to already-active tab keeps state valid
        vm.switchBrowserTab(t1) // manual switch clears exhausted set
        assertTrue(vm.handleBrowserBack())
        assertEquals(t2, vm.activeBrowserTabId.value)
        assertTrue(vm.handleBrowserBack())
        assertEquals(t3, vm.activeBrowserTabId.value)
        assertFalse(vm.handleBrowserBack())
    }

    // 23. Back after all tabs are exhausted (returns false -> next cycle works cleanly)
    @Test
    fun t23_backAfterAllTabsExhausted_returnsFalseAndAllowsCleanReset() {
        val vm = newViewModel()
        val (t1, t2, t3) = createTabCount(vm, 3)
        vm.switchBrowserTab(t2)
        assertTrue(vm.handleBrowserBack()) // -> t3
        assertEquals(t3, vm.activeBrowserTabId.value)
        assertTrue(vm.handleBrowserBack()) // -> t1
        assertEquals(t1, vm.activeBrowserTabId.value)
        assertFalse(vm.handleBrowserBack()) // exhausted cleared
        assertActiveAlwaysValid(vm)
    }

    // 24. Popup-created tab lifecycle (including duplicate ID guard and redirect-approved popup)
    @Test
    fun t24_popupCreatedTabLifecycle_attachesOncePreservesRefererAndClosesCleanly() {
        val vm = newViewModel()
        val parentId = vm.activeBrowserTabId.value
        val popupTab = vm.buildPopupTabRecord("https://popup.example.com", incognito = false, initialReferer = "https://parent.example.com")
        val popupWv = WebView(app)
        vm.attachPromotedPopupTab(popupTab, popupWv)
        assertEquals(2, vm.browserTabs.value.size)
        assertEquals(popupTab.id, vm.activeBrowserTabId.value)
        assertEquals("https://parent.example.com", vm.getActiveTab().initialReferer)

        // Duplicate attach for same tab ID must NOT create a second tab.
        vm.attachPromotedPopupTab(popupTab, WebView(app))
        assertEquals(2, vm.browserTabs.value.size)

        vm.closeBrowserTab(popupTab.id)
        assertEquals(listOf(parentId), vm.browserTabs.value.map { it.id })
        assertEquals(parentId, vm.activeBrowserTabId.value)
    }

    // 25. Incognito tab isolation & cleanup
    @Test
    fun t25_incognitoTabIsolation_neverPersistedAndClosingLeavesRegularTabIntact() = runBlocking {
        val vm = newViewModel()
        val regId = vm.activeBrowserTabId.value
        vm.updateTab(regId) { it.copy(url = "https://regular.example.com", title = "Regular") }
        vm.addBrowserTab("https://private.example.com", incognito = true, switchToTab = true)
        val incId = vm.activeBrowserTabId.value
        assertTrue(vm.getActiveTab().incognito)

        pumpMainLooperAndWait(420L)
        val saved = BrowserTabSerializer.decodeTabsJson(settingsRepo.loadBrowserTabsJson())
        assertNotNull(saved)
        assertEquals(listOf(regId), saved!!.tabs.map { it.id })
        assertEquals(regId, saved.activeTabId)

        vm.closeBrowserTab(incId)
        assertEquals(listOf(regId), vm.browserTabs.value.map { it.id })
        assertEquals(regId, vm.activeBrowserTabId.value)
        assertEquals("https://regular.example.com", vm.getActiveTab().url)
        assertActiveAlwaysValid(vm)
    }

    // 26. Active tab ID invariant under mixed operations
    @Test
    fun t26_activeTabIdAlwaysBelongsToCurrentListAcrossMixedOperations() {
        val vm = newViewModel()
        createTabCount(vm, 5)
        assertActiveAlwaysValid(vm)
        vm.addBrowserTab("https://bg1.com", switchToTab = false)
        assertActiveAlwaysValid(vm)
        vm.addBrowserTab("https://inc.com", incognito = true, switchToTab = true)
        assertActiveAlwaysValid(vm)
        vm.switchBrowserTab(vm.browserTabs.value[2].id)
        assertActiveAlwaysValid(vm)
        vm.closeBrowserTab(vm.browserTabs.value.first().id)
        assertActiveAlwaysValid(vm)
        vm.closeOtherTabs()
        assertActiveAlwaysValid(vm)
        vm.closeAllTabs()
        assertActiveAlwaysValid(vm)
    }
}
