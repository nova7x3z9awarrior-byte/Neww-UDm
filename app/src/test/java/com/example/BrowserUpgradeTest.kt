package com.example

import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.browser.AdBlockEngine
import com.example.browser.BlockVerdict
import com.example.browser.BrowserPageError
import com.example.browser.BrowserProtectionPolicy
import com.example.browser.ProtectionStatsTracker
import com.example.browser.ShieldBlockCategory
import com.example.browser.TempAllowGrant
import com.example.data.local.AppDatabase
import com.example.data.local.BookmarkEntity
import com.example.data.local.BookmarkFolderEntity
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.SiteProtectionConfig
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.BrowserTabSerializer
import com.example.ui.TabNavigationLogic
import com.example.ui.UdmViewModel
import com.example.ui.browser.isDownloadableHttpUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BrowserUpgradeTest {

    @Test
    fun `room migration 4 to 5 preserves existing bookmarks and supports folder CRUD`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_4_5_test_${System.currentTimeMillis()}.db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Create complete v4 schema and insert legacy bookmark row
        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `downloads` (`id` TEXT NOT NULL, `fileName` TEXT NOT NULL, `url` TEXT NOT NULL, `pageUrl` TEXT NOT NULL, `headersJson` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `isHls` INTEGER NOT NULL, `downloadedBytes` INTEGER NOT NULL, `totalBytes` INTEGER NOT NULL, `speedBytesPerSec` INTEGER NOT NULL, `status` TEXT NOT NULL, `localPath` TEXT NOT NULL, `contentUri` TEXT NOT NULL, `saveFolder` TEXT NOT NULL, `etag` TEXT NOT NULL, `lastModified` TEXT NOT NULL, `expectedChecksum` TEXT NOT NULL, `retryCount` INTEGER NOT NULL, `partsCount` INTEGER NOT NULL, `supportsRange` INTEGER NOT NULL, `wifiOnly` INTEGER NOT NULL, `autoRetryOverride` INTEGER NOT NULL, `hiddenFile` INTEGER NOT NULL, `useAdvanceMethod` INTEGER NOT NULL, `proxyHost` TEXT NOT NULL, `proxyPort` INTEGER NOT NULL, `errorMessage` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `queuePriority` INTEGER NOT NULL, `perItemSpeedLimitBytesPerSec` INTEGER NOT NULL, `outputContainer` TEXT NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `download_chunks` (`downloadId` TEXT NOT NULL, `chunkIndex` INTEGER NOT NULL, `startByte` INTEGER NOT NULL, `endByte` INTEGER NOT NULL, `currentByte` INTEGER NOT NULL, `completed` INTEGER NOT NULL, `retryCount` INTEGER NOT NULL, PRIMARY KEY(`downloadId`, `chunkIndex`), FOREIGN KEY(`downloadId`) REFERENCES `downloads`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_chunks_downloadId` ON `download_chunks` (`downloadId`)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `bookmarks` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `url` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `url` TEXT NOT NULL, `visitedAt` INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `saved_credentials` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `host` TEXT NOT NULL, `username` TEXT NOT NULL, `encryptedPassword` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL)")
                        db.execSQL("INSERT INTO `bookmarks` (`id`, `title`, `url`, `createdAt`) VALUES (1, 'Legacy Site', 'https://legacy.example.org', 1000)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }).build()
        )
        openHelper.writableDatabase.close()
        openHelper.close()

        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = roomDb.browserDao()
            val bookmarksAfterMigration = dao.observeBookmarks().first()
            assertEquals(1, bookmarksAfterMigration.size)
            assertEquals("Legacy Site", bookmarksAfterMigration[0].title)
            assertEquals(0L, bookmarksAfterMigration[0].folderId)

            val folderId = dao.insertBookmarkFolder(BookmarkFolderEntity(name = "Dev Docs"))
            dao.insertBookmark(BookmarkEntity(title = "Kotlin", url = "https://kotlinlang.org", folderId = folderId))
            assertNotNull(dao.getBookmarkByUrl("https://kotlinlang.org"))

            dao.renameBookmarkFolder(folderId, "Android Docs")
            assertEquals("Android Docs", dao.getBookmarkFolderByName("Android Docs")?.name)

            // Deleting folder moves bookmarks safely to Root (0L)
            dao.moveBookmarksToRoot(folderId)
            dao.deleteBookmarkFolderById(folderId)
            val kotlinBm = dao.getBookmarkByUrl("https://kotlinlang.org")
            assertNotNull(kotlinBm)
            assertEquals(0L, kotlinBm!!.folderId)
        } finally {
            roomDb.close()
            dbFile.delete()
        }
    }

    @Test
    fun `tabSerializer persists scrollY, caps count, sanitizes schemes, and recovers corrupt bundle files`() {
        val tempDir = Files.createTempDirectory("udm_tab_state_test").toFile()
        try {
            val rawTabs = (1..35).map { idx ->
                BrowserTab(
                    id = "t_$idx",
                    title = "Page $idx",
                    url = if (idx == 2) "javascript:alert(1)" else "https://example.org/$idx",
                    desktopSite = idx % 2 == 0,
                    scrollY = idx * 42
                )
            } + BrowserTab(id = "incog", url = "https://secret.example", incognito = true)

            val json = BrowserTabSerializer.encodeTabsJson(rawTabs, "t_25")
            assertNotNull(json)
            val decoded = BrowserTabSerializer.decodeTabsJson(json)
            assertNotNull(decoded)
            // Capped at 30 non-incognito tabs
            assertEquals(30, decoded!!.tabs.size)
            assertEquals("", decoded.tabs[1].url) // javascript: stripped
            assertEquals(42 * 25, decoded.tabs[24].scrollY)
            assertTrue(decoded.tabs[1].desktopSite)
            assertEquals("t_25", decoded.activeTabId)

            // WebView Bundle save/load & corruption fallback
            val bundle = Bundle().apply {
                putString("last_url", "https://example.org/deep")
                putInt("scroll", 950)
            }
            assertTrue(BrowserTabSerializer.saveWebViewStateToFile(tempDir, "t_1", bundle))
            val loaded = BrowserTabSerializer.loadWebViewStateFromFile(tempDir, "t_1")
            assertNotNull(loaded)
            assertEquals("https://example.org/deep", loaded!!.getString("last_url"))

            // Corrupt parcel file is cleaned up and returns null cleanly
            val stateFile = File(File(tempDir, "tab_states"), "t_corrupt.bin")
            stateFile.parentFile?.mkdirs()
            stateFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x7F, -0x01))
            assertNull(BrowserTabSerializer.loadWebViewStateFromFile(tempDir, "t_corrupt"))
            assertFalse(stateFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `protectionPolicy resolves per-site overrides, temp allow expiry, and list filtering accurately`() {
        val baseSettings = UdmSettings(
            protectionMode = ProtectionMode.STANDARD,
            adBlocking = true,
            blockPopups = true,
            popupPolicy = PopupPolicy.ASK_ME,
            redirectProtectionMode = RedirectProtectionMode.STANDARD,
            siteProtections = mapOf(
                "video.example" to SiteProtectionConfig(
                    adBlocking = true,
                    trackerBlocking = false,
                    cosmeticFiltering = false,
                    popupBlocking = true,
                    redirectBlocking = false,
                    thirdPartyCookies = true
                )
            )
        )

        val defaultSite = BrowserProtectionPolicy.resolveEffective("news.org", baseSettings)
        assertTrue(defaultSite.adBlocking)
        assertTrue(defaultSite.trackerBlocking)
        assertTrue(defaultSite.cosmeticFiltering)
        assertFalse(defaultSite.thirdPartyCookies)

        val customSite = BrowserProtectionPolicy.resolveEffective("sub.video.example", baseSettings)
        assertTrue(customSite.adBlocking)
        assertFalse(customSite.trackerBlocking)
        assertFalse(customSite.cosmeticFiltering)
        assertFalse(customSite.redirectBlocking)
        assertTrue(customSite.thirdPartyCookies)
        assertTrue(customSite.hasCustomSiteRule)

        val filteredLists = BrowserProtectionPolicy.filterEnabledListsForSite(AdBlockEngine.ALL_LIST_IDS, customSite)
        assertTrue(filteredLists.contains(AdBlockEngine.LIST_EASYLIST))
        assertFalse(filteredLists.contains(AdBlockEngine.LIST_EASYPRIVACY))
        assertFalse(filteredLists.contains(AdBlockEngine.LIST_HAGEZI_PRO))

        // Active temp allow overrides protections cleanly; expired grant restores them
        val now = 1_000_000L
        val activeGrant = TempAllowGrant(host = "video.example", grantedAtMs = now, expiresAtMs = now + 300_000L, tabId = "t1")
        val tempAllowed = BrowserProtectionPolicy.resolveEffective("video.example", baseSettings, tempAllow = activeGrant, nowMs = now + 10_000L)
        assertTrue(tempAllowed.isTemporarilyAllowed)
        assertFalse(tempAllowed.adBlocking)
        assertFalse(tempAllowed.popupBlocking)

        val expired = BrowserProtectionPolicy.resolveEffective("video.example", baseSettings, tempAllow = activeGrant, nowMs = now + 400_000L)
        assertFalse(expired.isTemporarilyAllowed)
        assertTrue(expired.adBlocking)
    }

    @Test
    fun `protectionStatsTracker separates categories and deduplicates short bursts`() {
        val tracker = ProtectionStatsTracker()
        assertTrue(tracker.record(ShieldBlockCategory.AD, "t1", "https://site.com/a", "https://ad.net/1.js?cb=1", nowMs = 1000L))
        // Same URL/category within 1200ms burst is deduplicated
        assertFalse(tracker.record(ShieldBlockCategory.AD, "t1", "https://site.com/a", "https://ad.net/1.js?cb=2", nowMs = 1500L))
        // Different category on same tab/site increments separately
        assertTrue(tracker.record(ShieldBlockCategory.TRACKER, "t1", "https://site.com/a", "https://trk.net/p.js", nowMs = 1500L))
        assertTrue(tracker.record(ShieldBlockCategory.POPUP, "t1", "https://site.com/a", "https://pop.net/w", nowMs = 1600L))
        assertTrue(tracker.record(ShieldBlockCategory.REDIRECT, "t1", "https://site.com/a", "https://rdr.net/go", nowMs = 1700L))

        val snap = tracker.snapshot.value
        assertEquals(1, snap.global.ads)
        assertEquals(1, snap.global.trackers)
        assertEquals(1, snap.global.popups)
        assertEquals(1, snap.global.redirects)
        assertEquals(4, snap.byTab["t1"]?.total)
        assertEquals(4, snap.bySite["site.com"]?.total)

        tracker.clearTab("t1")
        assertNull(tracker.snapshot.value.byTab["t1"])
        assertEquals(4, tracker.snapshot.value.global.total)
    }

    @Test
    fun `viewModel handles renderer crash recovery, per-site desktop persistence, and temp allow lifecycle`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<UdmApplication>()
        val vm = UdmViewModel(app)
        val tabId = vm.activeBrowserTabId.value

        vm.openUrlInActiveOrNewTab("https://docs.example.org/guide")
        assertEquals(false, vm.getActiveTab().desktopSite)

        // Toggle desktop mode persists per-site setting
        vm.toggleTabDesktopMode(tabId)
        repeat(20) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (vm.resolvedDesktopModeForUrl("https://docs.example.org/other")) return@repeat
            withContext(Dispatchers.IO) { Thread.sleep(50L) }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.getActiveTab().desktopSite)
        assertEquals(true, vm.resolvedDesktopModeForUrl("https://docs.example.org/other"))

        // Renderer crash produces error state instead of silent crash loop, and retry increments generation & clears error
        val genBefore = vm.rendererGeneration.value[tabId] ?: 0
        vm.onWebViewRendererCrashed(tabId, didCrash = true)
        assertTrue(vm.getActiveTab().pageError is BrowserPageError.RendererCrash)
        vm.retryCrashedTab(tabId)
        assertNull(vm.getActiveTab().pageError)
        assertEquals(genBefore + 1, vm.rendererGeneration.value[tabId])

        // Temp allow grant + anti-adblock notice lifecycle
        vm.onAntiAdblockDetected(tabId, "Adblock warning")
        assertEquals("Adblock warning", vm.getActiveTab().antiAdblockMessage)
        vm.grantTemporaryAllow(tabId, "https://docs.example.org/guide", durationMinutes = 5)
        assertTrue(vm.resolveSiteProtection(vm.getActiveTab()).isTemporarilyAllowed)
        assertNull(vm.getActiveTab().antiAdblockMessage)
        vm.revokeTemporaryAllow(tabId, reload = false)
        assertFalse(vm.resolveSiteProtection(vm.getActiveTab()).isTemporarilyAllowed)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `downloadableUrlFilter rejects blob data javascript and accepts http https`() {
        assertTrue(isDownloadableHttpUrl("https://cdn.example.com/video.mp4"))
        assertTrue(isDownloadableHttpUrl("http://cdn.example.com/image.png"))
        assertFalse(isDownloadableHttpUrl("blob:https://example.com/1234-5678"))
        assertFalse(isDownloadableHttpUrl("data:image/png;base64,iVBOR"))
        assertFalse(isDownloadableHttpUrl("javascript:void(0)"))
        assertFalse(isDownloadableHttpUrl("about:blank"))
        assertFalse(isDownloadableHttpUrl(null))
    }

    @Test
    fun `cosmeticScriptContainsVideoAuthProtectionsAndLongPressInspectorExists`() {
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("isProtectedUiElement"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("__udmSetTabActive"))
        assertTrue(AdBlockEngine.COSMETIC_ADBLOCK_JS.contains("visibilitychange"))
        assertTrue(AdBlockEngine.ANTI_ADBLOCK_DETECT_JS.contains("onAntiAdblockDetected"))
        val js = AdBlockEngine.buildLongPressInspectJs(120f, 240f)
        assertTrue(js.contains("elementsFromPoint"))
        assertTrue(js.contains("videoUrl"))
        assertEquals("t2", TabNavigationLogic.resolveNextTabOnBack(listOf("t1", "t2"), "t1", setOf("t1")))
    }
}
