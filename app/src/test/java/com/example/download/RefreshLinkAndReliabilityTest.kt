package com.example.download

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.browser.MediaMetadataResolver
import com.example.browser.MediaUrlUtils
import com.example.data.local.AppDatabase
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.SettingsRepository
import com.example.data.preferences.UdmSettings
import com.example.security.VaultCrypto
import com.example.ui.UdmRedirectRuleHelpers
import com.example.ui.UdmVaultController
import com.example.ui.browser.ALLOWED_EXTERNAL_SCHEMES
import com.example.ui.browser.BrowserLongPressTarget
import com.example.ui.browser.MAX_BRIDGE_URL_LENGTH
import com.example.ui.browser.PullToRefreshController
import com.example.ui.browser.SAFE_TAG_NAME_REGEX
import com.example.ui.normalizeSafeBookmarkUrl
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RefreshLinkAndReliabilityTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var engine: DownloadEngine
    private lateinit var tempDir: File
    private val servers = mutableListOf<HttpServer>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        setNetworkConnected(true)
        tempDir = File(context.cacheDir, "reliability_test_${System.nanoTime()}").apply { mkdirs() }
        File(context.filesDir, "udm_active").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settingsRepository = SettingsRepository(context)
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        engine = createEngine()
    }

    private fun setNetworkConnected(connected: Boolean) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork
        if (network != null) {
            val caps = ShadowNetworkCapabilities.newInstance()
            if (connected) {
                shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            }
            shadowOf(cm).setNetworkCapabilities(network, caps)
        }
    }

    private fun createEngine(): DownloadEngine = DownloadEngine(
        context = context,
        downloadDao = db.downloadDao(),
        settingsRepository = settingsRepository,
        clientProvider = { okHttpClient }
    )

    @After
    fun tearDown() {
        runCatching { engine.release() }
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
        db.close()
        tempDir.deleteRecursively()
        File(context.filesDir, "udm_active").deleteRecursively()
    }

    private fun startServer(configure: (HttpServer) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        configure(server)
        server.start()
        servers.add(server)
        return server
    }

    private suspend fun waitUntil(timeoutMs: Long = 10_000L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(50L)
        }
        assertTrue("Timed out waiting for condition", predicate())
    }

    private fun readSavedBytes(item: DownloadEntity): ByteArray {
        if (item.localPath.isNotBlank()) {
            val f = File(item.localPath)
            if (f.exists()) return f.readBytes()
        }
        if (item.contentUri.isNotBlank()) {
            val uri = android.net.Uri.parse(item.contentUri)
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes != null) return bytes
        }
        val fallback = File(item.saveFolder, item.fileName)
        if (fallback.exists()) return fallback.readBytes()
        throw AssertionError("Saved file missing for ${item.id}: localPath='${item.localPath}' contentUri='${item.contentUri}' saveFolder='${item.saveFolder}' fileName='${item.fileName}'")
    }

    // -----------------------------------------------------------------------
    // Request 15 Case 1: Resume failed download with original expired 403 URL
    // -----------------------------------------------------------------------
    @Test
    fun request15_case1_resumeExpired403_failsFastAndPreservesPartialData(): Unit = runBlocking {
        val headHits = AtomicInteger(0)
        val getHits = AtomicInteger(0)
        val server = startServer { s ->
            s.createContext("/expired.mp4") { ex ->
                if (ex.requestMethod.equals("HEAD", true)) headHits.incrementAndGet() else getHits.incrementAndGet()
                ex.sendResponseHeaders(403, -1)
                ex.close()
            }
        }
        val id = "r15_case1"
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        val partFile = File(activeDir, "$id.part")
        val partialBytes = ByteArray(48 * 1024) { (it % 127).toByte() }
        partFile.writeBytes(partialBytes)
        db.downloadDao().upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:${server.address.port}/expired.mp4",
                fileName = "expired.mp4",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/mp4",
                downloadedBytes = partialBytes.size.toLong(),
                totalBytes = 192L * 1024L,
                supportsRange = true,
                partsCount = 1,
                etag = "\"v1\"",
                status = DownloadStatus.ERROR,
                errorMessage = "Link expired (HTTP 403)"
            )
        )

        engine.resumeDownload(id)
        waitUntil { headHits.get() >= 1 && db.downloadDao().getById(id)?.status == DownloadStatus.ERROR }
        val row = db.downloadDao().getById(id)!!
        assertTrue("Expected 403 expired error message, got ${row.errorMessage}", row.errorMessage.contains("403"))
        assertEquals("Should attempt single GET Range fallback after HEAD 403", 1, getHits.get())
        assertEquals("Should only HEAD-probe once", 1, headHits.get())
        assertEquals(partialBytes.size.toLong(), partFile.length())
    }

    // -----------------------------------------------------------------------
    // Request 15 Case 2: Refresh expired URL & resume same download ID
    // -----------------------------------------------------------------------
    @Test
    fun request15_case2_refreshExpiredUrl_resumesSameIdToCompletion(): Unit = runBlocking {
        val payload = ByteArray(160 * 1024) { ((it * 17) + 3).toByte() }
        val server = startServer { s ->
            s.createContext("/fresh.mp4") { ex ->
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("ETag", "\"etag-same\"")
                ex.responseHeaders.add("Last-Modified", "Tue, 10 Feb 2026 08:00:00 GMT")
                if (ex.requestMethod.equals("HEAD", true)) {
                    ex.responseHeaders.add("Content-Length", payload.size.toString())
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                    return@createContext
                }
                val range = ex.requestHeaders.getFirst("Range").orEmpty()
                val start = range.removePrefix("bytes=").substringBefore("-").toIntOrNull() ?: 0
                val end = range.substringAfter("-", "").toIntOrNull() ?: (payload.size - 1)
                val slice = payload.copyOfRange(start, (end + 1).coerceAtMost(payload.size))
                ex.responseHeaders.add("Content-Range", "bytes $start-${start + slice.size - 1}/${payload.size}")
                ex.responseHeaders.add("Content-Length", slice.size.toString())
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            }
        }
        val id = "r15_case2"
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        File(activeDir, "$id.part").writeBytes(payload.copyOfRange(0, 64 * 1024))
        db.downloadDao().upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:${server.address.port}/old.mp4",
                fileName = "movie_part.mp4",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/mp4",
                downloadedBytes = 64L * 1024L,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 1,
                etag = "\"etag-same\"",
                lastModified = "Tue, 10 Feb 2026 08:00:00 GMT",
                status = DownloadStatus.ERROR,
                errorMessage = "Link expired (HTTP 403)"
            )
        )

        val result = engine.refreshUrlAndResumeResult(
            id = id,
            newUrl = "http://127.0.0.1:${server.address.port}/fresh.mp4",
            newHeaders = mapOf("Referer" to "https://example.com/watch"),
            isHlsHint = false,
            isDashHint = false
        )
        assertTrue(result is RefreshLinkResult.Accepted)
        waitUntil { db.downloadDao().getById(id)?.status == DownloadStatus.FINISHED }
        assertEquals(1, db.downloadDao().getAllOnce().size)
        assertArrayEquals(payload, readSavedBytes(db.downloadDao().getById(id)!!))
    }

    // -----------------------------------------------------------------------
    // Request 15 Case 3: Refresh 1.97 GB (2,115,271,065 bytes) metadata safely
    // -----------------------------------------------------------------------
    @Test
    fun request15_case3_refreshLarge197GbMetadata_longSafeNoDuplicate(): Unit = runBlocking {
        val largeSize = 2_115_271_065L
        val server = startServer { s ->
            s.createContext("/large.mkv") { ex ->
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("ETag", "\"large-v1\"")
                ex.responseHeaders.add("Content-Length", largeSize.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
        }
        val id = "r15_case3_large"
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        File(activeDir, "$id.part").writeBytes(ByteArray(32 * 1024))
        db.downloadDao().upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:${server.address.port}/expired.mkv",
                fileName = "archive_197gb.mkv",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/x-matroska",
                downloadedBytes = 32L * 1024L,
                totalBytes = largeSize,
                supportsRange = true,
                partsCount = 1,
                etag = "\"large-v1\"",
                status = DownloadStatus.ERROR,
                errorMessage = "Link expired (HTTP 403)"
            )
        )

        val result = engine.refreshUrlAndResumeResult(
            id = id,
            newUrl = "http://127.0.0.1:${server.address.port}/large.mkv",
            newHeaders = emptyMap(),
            isHlsHint = false,
            isDashHint = false
        )
        assertTrue("Expected Accepted for matching 1.97 GB metadata, got $result", result is RefreshLinkResult.Accepted)
        // Pause immediately so we don't attempt downloading 1.97 GB from empty body.
        engine.pauseDownloadAndWait(id, scheduleAfter = false)
        val rows = db.downloadDao().getAllOnce()
        assertEquals("Must not create duplicate entry on refresh", 1, rows.size)
        assertEquals(id, rows.first().id)
        assertEquals(largeSize, rows.first().totalBytes)
    }

    // -----------------------------------------------------------------------
    // Request 15 Cases 4 & 5 & 6: Duplicate check vs refresh target isolation
    // -----------------------------------------------------------------------
    @Test
    fun request15_case6_normalDownloadStillDetectsDuplicateConflict(): Unit = runBlocking {
        val existing = DownloadEntity(
            id = "dup_existing",
            url = "https://cdn.example.com/clip.mp4",
            fileName = "clip.mp4",
            saveFolder = tempDir.absolutePath,
            mimeType = "video/mp4",
            status = DownloadStatus.ERROR,
            errorMessage = "Link expired (HTTP 403)"
        )
        db.downloadDao().upsert(existing)
        val matches = db.downloadDao().findByFileNameAndHidden("clip.mp4", false)
        assertEquals(1, matches.size)
        assertEquals("dup_existing", matches.first().id)
    }

    // -----------------------------------------------------------------------
    // Request 15 Case 7: Different file with same filename (validator mismatch)
    // -----------------------------------------------------------------------
    @Test
    fun request15_case7_refreshSameNameDifferentContent_rejected(): Unit = runBlocking {
        val server = startServer { s ->
            s.createContext("/video.mp4") { ex ->
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("Content-Disposition", "attachment; filename=\"other_episode.mp4\"")
                ex.responseHeaders.add("ETag", "\"different-file\"")
                ex.responseHeaders.add("Content-Length", "102400")
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
        }
        val id = "r15_case7"
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        val partFile = File(activeDir, "$id.part").apply { writeBytes(ByteArray(16 * 1024)) }
        db.downloadDao().upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:${server.address.port}/old.mp4",
                fileName = "episode.mp4",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/mp4",
                downloadedBytes = 16L * 1024L,
                totalBytes = 102400L,
                supportsRange = true,
                etag = "\"orig-file\"",
                status = DownloadStatus.ERROR
            )
        )

        val result = engine.refreshUrlAndResumeResult(
            id = id,
            newUrl = "http://127.0.0.1:${server.address.port}/video.mp4",
            newHeaders = emptyMap(),
            isHlsHint = false,
            isDashHint = false
        )
        assertTrue("Expected ResourceMismatch, got $result", result is RefreshLinkResult.ResourceMismatch)
        assertEquals(16L * 1024L, partFile.length())
    }

    // -----------------------------------------------------------------------
    // Request 15 Case 8: Different file size
    // -----------------------------------------------------------------------
    @Test
    fun request15_case8_refreshDifferentSize_rejectedAndPreservesPartialData(): Unit = runBlocking {
        val server = startServer { s ->
            s.createContext("/resized.mp4") { ex ->
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("ETag", "\"same-etag\"")
                ex.responseHeaders.add("Content-Length", "200000")
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
        }
        val id = "r15_case8"
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        val partFile = File(activeDir, "$id.part").apply { writeBytes(ByteArray(24 * 1024)) }
        db.downloadDao().upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:${server.address.port}/old.mp4",
                fileName = "movie.mp4",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/mp4",
                downloadedBytes = 24L * 1024L,
                totalBytes = 100000L,
                supportsRange = true,
                etag = "\"same-etag\"",
                status = DownloadStatus.ERROR
            )
        )

        val result = engine.refreshUrlAndResumeResult(
            id = id,
            newUrl = "http://127.0.0.1:${server.address.port}/resized.mp4",
            newHeaders = emptyMap()
        )
        assertTrue(result is RefreshLinkResult.ResourceMismatch)
        assertEquals(24L * 1024L, partFile.length())
    }

    // -----------------------------------------------------------------------
    // Request 15 Case 9: Changed ETag
    // -----------------------------------------------------------------------
    @Test
    fun request15_case9_refreshChangedEtag_rejectedAndPreservesPartialData(): Unit = runBlocking {
        val server = startServer { s ->
            s.createContext("/etag_changed.mp4") { ex ->
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("ETag", "\"new-etag-999\"")
                ex.responseHeaders.add("Content-Length", "100000")
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
        }
        val id = "r15_case9"
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        val partFile = File(activeDir, "$id.part").apply { writeBytes(ByteArray(12 * 1024)) }
        db.downloadDao().upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:${server.address.port}/old.mp4",
                fileName = "movie.mp4",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/mp4",
                downloadedBytes = 12L * 1024L,
                totalBytes = 100000L,
                supportsRange = true,
                etag = "\"old-etag-111\"",
                status = DownloadStatus.ERROR
            )
        )

        val result = engine.refreshUrlAndResumeResult(
            id = id,
            newUrl = "http://127.0.0.1:${server.address.port}/etag_changed.mp4",
            newHeaders = emptyMap()
        )
        assertTrue(result is RefreshLinkResult.ResourceMismatch)
        assertEquals(12L * 1024L, partFile.length())
    }

    // -----------------------------------------------------------------------
    // Request 15 Cases 10 & 11: Invalid/Cancel/Restart & Concurrent Refresh Guard
    // -----------------------------------------------------------------------
    @Test
    fun request15_case10_invalidUrlAndSequentialRefresh(): Unit = runBlocking {
        val id = "r15_case10"
        db.downloadDao().upsert(
            DownloadEntity(
                id = id,
                url = "https://example.com/old.mp4",
                fileName = "seq.mp4",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/mp4",
                status = DownloadStatus.ERROR
            )
        )
        val badScheme = engine.refreshUrlAndResumeResult(id, "javascript:alert(1)", emptyMap())
        assertTrue("Expected InvalidUrl for javascript: scheme, got $badScheme", badScheme is RefreshLinkResult.InvalidUrl)
        val blank = engine.refreshUrlAndResumeResult(id, "   ", emptyMap())
        assertTrue("Expected InvalidUrl for blank url, got $blank", blank is RefreshLinkResult.InvalidUrl)
        // Missing & finished checks
        assertTrue(engine.refreshUrlAndResumeResult("no_such_id", "https://example.com/a.mp4", emptyMap()) is RefreshLinkResult.MissingOrFinished)
    }

    @Test
    fun request15_case11_concurrentRefreshForSameId_rejected(): Unit = runBlocking {
        val server = startServer { s ->
            s.createContext("/slow.mp4") { ex ->
                Thread.sleep(450L)
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("ETag", "\"slow-v1\"")
                ex.responseHeaders.add("Content-Length", "100000")
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
        }
        val id = "r15_case11"
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        File(activeDir, "$id.part").writeBytes(ByteArray(16 * 1024))
        db.downloadDao().upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:${server.address.port}/old.mp4",
                fileName = "slow.mp4",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/mp4",
                downloadedBytes = 16L * 1024L,
                totalBytes = 100000L,
                supportsRange = true,
                etag = "\"slow-v1\"",
                status = DownloadStatus.ERROR
            )
        )

        val first = async {
            engine.refreshUrlAndResumeResult(id, "http://127.0.0.1:${server.address.port}/slow.mp4", emptyMap())
        }
        delay(80L)
        val second = engine.refreshUrlAndResumeResult(id, "http://127.0.0.1:${server.address.port}/slow.mp4", emptyMap())
        val firstResult = first.await()
        engine.pauseDownloadAndWait(id, scheduleAfter = false)

        assertTrue("First call should succeed, got $firstResult", firstResult is RefreshLinkResult.Accepted)
        assertTrue("Second concurrent call should return AlreadyRefreshing, got $second", second is RefreshLinkResult.AlreadyRefreshing)
    }

    // -----------------------------------------------------------------------
    // Request 15 Case 12: Resume after engine restart recovers DB + partial file
    // -----------------------------------------------------------------------
    @Test
    fun request15_case12_resumeAfterEngineRestart_completesWithExactBytes(): Unit = runBlocking {
        val payload = ByteArray(128 * 1024) { ((it * 31) + 11).toByte() }
        val server = startServer { s ->
            s.createContext("/restart.bin") { ex ->
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("ETag", "\"restart-v1\"")
                if (ex.requestMethod.equals("HEAD", true)) {
                    ex.responseHeaders.add("Content-Length", payload.size.toString())
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                    return@createContext
                }
                val range = ex.requestHeaders.getFirst("Range").orEmpty()
                val start = range.removePrefix("bytes=").substringBefore("-").toIntOrNull() ?: 0
                val slice = payload.copyOfRange(start, payload.size)
                ex.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                ex.responseHeaders.add("Content-Length", slice.size.toString())
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            }
        }
        val id = "r15_case12"
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        File(activeDir, "$id.part").writeBytes(payload.copyOfRange(0, 64 * 1024))
        db.downloadDao().upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:${server.address.port}/restart.bin",
                fileName = "restart.bin",
                saveFolder = tempDir.absolutePath,
                mimeType = "application/octet-stream",
                downloadedBytes = 64L * 1024L,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 1,
                etag = "\"restart-v1\"",
                status = DownloadStatus.PAUSED
            )
        )
        runCatching { engine.release() }
        engine = createEngine()
        engine.resumeDownload(id)
        waitUntil { db.downloadDao().getById(id)?.status == DownloadStatus.FINISHED }
        assertArrayEquals(payload, readSavedBytes(db.downloadDao().getById(id)!!))
    }

    // -----------------------------------------------------------------------
    // Database migration 1 -> 2 -> 3 -> 4 -> 5 integrity test
    // -----------------------------------------------------------------------
    @Test
    fun databaseMigration_1to5_preservesAllUserRecords() {
        val dbFile = File(tempDir, "mig_test.db")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL(
            "CREATE TABLE IF NOT EXISTS `downloads` (`id` TEXT NOT NULL, `fileName` TEXT NOT NULL, `url` TEXT NOT NULL, `downloadedBytes` INTEGER NOT NULL, `totalBytes` INTEGER NOT NULL, `status` TEXT NOT NULL, PRIMARY KEY(`id`))"
        )
        raw.execSQL(
            "INSERT INTO `downloads` VALUES ('dl1', 'legacy.mp4', 'https://example.com/legacy.mp4', 100, 500, 'PAUSED')"
        )
        raw.execSQL(
            "CREATE TABLE IF NOT EXISTS `bookmarks` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `url` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)"
        )
        raw.execSQL("INSERT INTO `bookmarks` VALUES (1, 'Example', 'https://example.com', 1234)")
        raw.version = 1
        raw.close()

        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .addMigrations(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5
            )
            .allowMainThreadQueries()
            .build()
        try {
            val downloads = runBlocking { migratedDb.downloadDao().getAllOnce() }
            assertEquals(1, downloads.size)
            assertEquals("legacy.mp4", downloads.first().fileName)
            assertEquals(100L, downloads.first().downloadedBytes)
            assertEquals(0, downloads.first().queuePriority)
            val bookmarks = runBlocking { migratedDb.browserDao().getBookmarksOnce() }
            assertEquals(1, bookmarks.size)
            assertEquals("Example", bookmarks.first().title)
            assertEquals(0L, bookmarks.first().folderId)
        } finally {
            migratedDb.close()
        }
    }

    // -----------------------------------------------------------------------
    // PullToRefreshController tests
    // -----------------------------------------------------------------------
    @Test
    fun pullToRefreshController_dragPastThresholdAndRelease_triggersRefresh() {
        val ptr = PullToRefreshController(activationSlopPx = 20f, triggerThresholdPx = 100f, maxPullPx = 160f, damping = 0.5f)
        ptr.onDown(rawX = 200f, rawY = 200f, scrollY = 0, enabled = true)
        val move = ptr.onMove(rawX = 205f, rawY = 460f, scrollY = 0, pointerCount = 1, enabled = true)
        assertTrue(move.consumed)
        assertTrue(move.isReady)
        assertTrue(ptr.onUp())
    }

    @Test
    fun pullToRefreshController_dragPastThresholdThenBackUp_cancelsRefresh() {
        val ptr = PullToRefreshController(activationSlopPx = 20f, triggerThresholdPx = 100f, maxPullPx = 160f, damping = 0.5f)
        ptr.onDown(rawX = 200f, rawY = 200f, scrollY = 0, enabled = true)
        val down = ptr.onMove(rawX = 200f, rawY = 460f, scrollY = 0, pointerCount = 1, enabled = true)
        assertTrue(down.isReady)
        val up = ptr.onMove(rawX = 200f, rawY = 240f, scrollY = 0, pointerCount = 1, enabled = true)
        assertFalse("Dragging back up should cancel ready state", up.isReady)
        assertFalse("Releasing after dragging back up must NOT refresh", ptr.onUp())
    }

    @Test
    fun pullToRefreshController_ignoresScrolledPageHorizontalAndMultitouch() {
        val ptr = PullToRefreshController(activationSlopPx = 20f, triggerThresholdPx = 100f, maxPullPx = 160f, damping = 0.5f)
        // Scrolled away from top
        ptr.onDown(rawX = 200f, rawY = 200f, scrollY = 120, enabled = true)
        assertFalse(ptr.onMove(rawX = 200f, rawY = 460f, scrollY = 120, pointerCount = 1, enabled = true).consumed)
        assertFalse(ptr.onUp())

        // Horizontal swipe
        ptr.onDown(rawX = 100f, rawY = 200f, scrollY = 0, enabled = true)
        assertFalse(ptr.onMove(rawX = 220f, rawY = 230f, scrollY = 0, pointerCount = 1, enabled = true).consumed)
        assertFalse(ptr.onUp())

        // Multi-touch pinch
        ptr.onDown(rawX = 200f, rawY = 200f, scrollY = 0, enabled = true)
        assertTrue(ptr.onMove(rawX = 200f, rawY = 380f, scrollY = 0, pointerCount = 1, enabled = true).consumed)
        ptr.onMove(rawX = 200f, rawY = 420f, scrollY = 0, pointerCount = 2, enabled = true)
        assertFalse(ptr.onUp())
    }

    // -----------------------------------------------------------------------
    // StreamContainerMuxer & MediaMergeCoordinator & Security helpers
    // -----------------------------------------------------------------------
    @Test
    fun mergeCoordinator_backoffAndFileReplaceSafety() {
        val retryAfter = MediaMergeCoordinator.computeRetryBackoffMs(attempt = 1, retryAfterMs = 3_000L)
        assertEquals(3000L, retryAfter)
        val exp = MediaMergeCoordinator.computeRetryBackoffMs(attempt = 4, retryAfterMs = null)
        assertTrue("Expected bounded exponential backoff, got $exp", exp in 1_000L..8_000L)

        val dest = File(tempDir, "keep_me.mp4").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val missing = File(tempDir, "does_not_exist.tmp")
        assertFalse(StreamContainerMuxer.replaceFileSafely(missing, dest))
        assertTrue("Original destination must remain intact", dest.exists() && dest.length() == 4L)

        val initBytes = ByteArray(16 * 1024) { (it % 53).toByte() }
        val seg1Bytes = ByteArray(64 * 1024) { (it % 97).toByte() }
        val seg2Bytes = ByteArray(48 * 1024) { (it % 71).toByte() }
        val initFile = File(tempDir, "init.mp4").apply { writeBytes(initBytes) }
        val seg1 = File(tempDir, "seg1.m4s").apply { writeBytes(seg1Bytes) }
        val seg2 = File(tempDir, "seg2.m4s").apply { writeBytes(seg2Bytes) }
        val combined = File(tempDir, "combined.mp4")

        var lastReported = 0L
        var monotonic = true
        val written = StreamContainerMuxer.concatenateFilesStreaming(
            initFile = initFile,
            segmentFiles = listOf(seg1, seg2),
            outputFile = combined,
            onProgress = { processed, _ ->
                if (processed < lastReported) monotonic = false
                lastReported = processed
            }
        )
        val expected = initBytes + seg1Bytes + seg2Bytes
        assertTrue("Progress must be monotonic", monotonic)
        assertEquals(expected.size.toLong(), written)
        assertArrayEquals(expected, combined.readBytes())
    }

    @Test
    fun securityHardening_schemeAllowlistTagRegexAndRedaction() {
        assertTrue("mailto" in ALLOWED_EXTERNAL_SCHEMES)
        assertTrue("tel" in ALLOWED_EXTERNAL_SCHEMES)
        assertFalse("file" in ALLOWED_EXTERNAL_SCHEMES)
        assertFalse("javascript" in ALLOWED_EXTERNAL_SCHEMES)
        assertTrue(SAFE_TAG_NAME_REGEX.matches("div"))
        assertFalse(SAFE_TAG_NAME_REGEX.matches("div><script>alert(1)</script>"))
        assertTrue(MAX_BRIDGE_URL_LENGTH == 4096)
        val redacted = MediaMetadataResolver.redactSensitiveUrl("https://cdn.example.com/v.mp4?token=SECRET123&sig=ABC")
        assertFalse("Token must be redacted: $redacted", redacted.contains("SECRET123"))
        assertFalse("Signature must be redacted: $redacted", redacted.contains("ABC"))
    }

    @Test
    fun bookmarkUrlValidation_allowsOnlyHttpAndHttpsWithValidHost() {
        assertEquals("https://example.com/path", normalizeSafeBookmarkUrl("https://example.com/path"))
        assertEquals("http://example.com:8080/a", normalizeSafeBookmarkUrl("http://example.com:8080/a"))
        assertEquals("https://example.com", normalizeSafeBookmarkUrl("example.com"))
        assertEquals("https://localhost:3000/test", normalizeSafeBookmarkUrl("localhost:3000/test"))
        assertEquals(null, normalizeSafeBookmarkUrl(""))
        assertEquals(null, normalizeSafeBookmarkUrl("   "))
        assertEquals(null, normalizeSafeBookmarkUrl("javascript:alert(1)"))
        assertEquals(null, normalizeSafeBookmarkUrl("file:///etc/passwd"))
        assertEquals(null, normalizeSafeBookmarkUrl("content://com.android.providers/media"))
        assertEquals(null, normalizeSafeBookmarkUrl("data:text/html,<h1>x</h1>"))
        assertEquals(null, normalizeSafeBookmarkUrl("ftp://example.com/file"))
        assertEquals(null, normalizeSafeBookmarkUrl("https://"))
    }

    @Test
    fun contextMenuPrimaryUrl_prefersLinkOverVideoWhenLinkPresent() {
        val withBoth = BrowserLongPressTarget(
            linkUrl = "https://example.com/watch?v=123",
            videoUrl = "https://cdn.example.com/stream.mp4"
        )
        assertEquals("https://example.com/watch?v=123", withBoth.primaryUrl)

        val videoOnly = BrowserLongPressTarget(
            linkUrl = null,
            videoUrl = "https://cdn.example.com/stream.mp4"
        )
        assertEquals("https://cdn.example.com/stream.mp4", videoOnly.primaryUrl)

        val imageOnly = BrowserLongPressTarget(
            imageUrl = "https://cdn.example.com/poster.jpg"
        )
        assertEquals("https://cdn.example.com/poster.jpg", imageOnly.primaryUrl)
    }

    @Test
    fun formatUserFacingError_translatesCleartextAndStorageMessages() {
        assertEquals(
            DownloadHelpers.CLEARTEXT_BLOCKED_MESSAGE,
            DownloadHelpers.formatUserFacingError("CLEARTEXT communication to example.com not permitted by network security policy")
        )
        assertEquals(
            DownloadHelpers.CLEARTEXT_BLOCKED_MESSAGE,
            DownloadHelpers.formatUserFacingError("Cleartext HTTP traffic not permitted")
        )
        assertEquals(
            "Not enough storage space to continue download. Existing parts preserved.",
            DownloadHelpers.formatUserFacingError("write failed: ENOSPC (No space left on device)")
        )
        assertEquals("HTTP 403", DownloadHelpers.formatUserFacingError("HTTP 403"))
        assertEquals("Download failed", DownloadHelpers.formatUserFacingError(""))
    }

    @Test
    fun redirectRuleHelpers_normalizeMergeAddAndRemove() {
        assertEquals("*", UdmRedirectRuleHelpers.normalizeRuleDomain("", allowWildcard = true) { it })
        assertEquals(null, UdmRedirectRuleHelpers.normalizeRuleDomain("", allowWildcard = false) { it })
        assertEquals("example.com", UdmRedirectRuleHelpers.normalizeRuleDomain("https://www.example.com/path?a=1") { it })

        var settings = UdmSettings()
        settings = UdmRedirectRuleHelpers.applyAddRule(settings, "a.com", "b.com", allow = true)
        assertTrue(settings.allowedRedirectPairs["a.com"]?.contains("b.com") == true)
        // Switching to block removes it from allowed
        settings = UdmRedirectRuleHelpers.applyAddRule(settings, "a.com", "b.com", allow = false)
        assertFalse(settings.allowedRedirectPairs.containsKey("a.com"))
        assertTrue(settings.blockedRedirectPairs["a.com"]?.contains("b.com") == true)

        val merged = UdmRedirectRuleHelpers.mergePairs(
            persisted = mapOf("a.com" to setOf("b.com")),
            session = mapOf("a.com" to setOf("c.com"), "x.com" to setOf("y.com"))
        )
        assertEquals(setOf("b.com", "c.com"), merged["a.com"])
        assertEquals(setOf("y.com"), merged["x.com"])

        settings = UdmRedirectRuleHelpers.applyRemoveRule(settings, "a.com", "b.com", allow = false)
        assertFalse(settings.blockedRedirectPairs.containsKey("a.com"))
    }

    @Test
    fun vaultController_locksOutAfterFiveFailedAttemptsAndUpgradesLegacyPin() {
        var current = UdmSettings(vaultPin = "1234")
        val controller = UdmVaultController(
            settingsProvider = { current },
            updateSettings = { transform -> current = transform(current) },
            showToast = {}
        )
        assertTrue(controller.isVaultLocked())
        assertTrue(controller.verifyPin("1234"))
        assertTrue("Legacy plaintext PIN should upgrade to hash", VaultCrypto.isPinHash(current.vaultPin))

        repeat(5) { assertFalse(controller.verifyPin("0000")) }
        assertTrue("Should be locked out after 5 wrong attempts", controller.getLockoutRemainingMs() > 0L)
        assertFalse("Correct PIN must be blocked during lockout", controller.verifyPin("1234"))
    }

    @Test
    fun mediaUrlUtils_sanitizesHeadersAndNormalizesKeys() {
        val cleaned = MediaUrlUtils.sanitizeReplayHeaders(
            mapOf(
                "Referer" to "https://example.com/",
                "Range" to "bytes=0-100",
                "Sec-Fetch-Mode" to "cors",
                "Host" to "cdn.example.com"
            )
        )
        assertEquals(mapOf("Referer" to "https://example.com/"), cleaned)
        assertEquals("https://example.com/embed/1", MediaUrlUtils.normalizeFrameKey("https://EXAMPLE.com/embed/1/#top"))
        assertEquals("My Awesome Video", MediaUrlUtils.cleanPageTitle("My Awesome Video - Watch Online | Site"))
    }
}
