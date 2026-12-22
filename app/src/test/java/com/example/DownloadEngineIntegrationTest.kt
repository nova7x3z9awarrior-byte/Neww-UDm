package com.example

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.SettingsRepository
import com.example.download.DownloadEngine
import com.example.download.DownloadHelpers
import com.example.download.DownloadPartStore
import com.example.download.HlsMuxer
import com.example.download.RangeNotSupportedException
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DownloadEngineIntegrationTest {

    private lateinit var context: Context
    private lateinit var dao: InMemoryDownloadDao
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var engine: DownloadEngine
    private lateinit var tempDir: File
    private lateinit var okHttpClient: OkHttpClient
    private val servers = mutableListOf<HttpServer>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dao = InMemoryDownloadDao()
        settingsRepo = SettingsRepository(context)
        okHttpClient = OkHttpClient.Builder().build()
        engine = DownloadEngine(context, dao, settingsRepo) { okHttpClient }
        tempDir = Files.createTempDirectory("udm_engine_test").toFile()
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
        runCatching { tempDir.deleteRecursively() }
    }

    private fun startServer(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/file") { exchange ->
            try {
                handler(exchange)
            } catch (_: Exception) {
                runCatching { exchange.close() }
            }
        }
        server.start()
        servers.add(server)
        return server
    }

    private fun serverUrl(server: HttpServer): String =
        "http://127.0.0.1:${server.address.port}/file"

    private fun makePayload(size: Int, seed: Int = 31): ByteArray =
        ByteArray(size) { i -> ((i * seed + (i ushr 8)) and 0xFF).toByte() }

    private fun serveRange(
        exchange: HttpExchange,
        payload: ByteArray,
        etag: String = "\"strong-v1\"",
        lastModified: String = "Wed, 18 Dec 2026 10:00:00 GMT",
        delayPerChunkMs: (Long) -> Long = { 0L },
        onRangeSeen: ((String) -> Unit)? = null
    ) {
        val rangeHeader = exchange.requestHeaders.getFirst("Range")
        onRangeSeen?.invoke(rangeHeader ?: "NONE")
        exchange.responseHeaders.set("Accept-Ranges", "bytes")
        exchange.responseHeaders.set("ETag", etag)
        exchange.responseHeaders.set("Last-Modified", lastModified)

        if (exchange.requestMethod.equals("HEAD", ignoreCase = true)) {
            exchange.responseHeaders.set("Content-Length", payload.size.toString())
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
            return
        }

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").trim()
            val dash = spec.indexOf('-')
            val start = spec.substring(0, dash).toLongOrNull() ?: 0L
            val endRaw = spec.substring(dash + 1).takeIf { it.isNotBlank() }?.toLongOrNull()
            if (start >= payload.size) {
                exchange.responseHeaders.set("Content-Range", "bytes */${payload.size}")
                exchange.sendResponseHeaders(416, -1)
                exchange.close()
                return
            }
            val end = minOf(endRaw ?: (payload.size - 1).toLong(), (payload.size - 1).toLong())
            val len = (end - start + 1).toInt()
            exchange.responseHeaders.set("Content-Range", "bytes $start-$end/${payload.size}")
            exchange.sendResponseHeaders(206, len.toLong())
            exchange.responseBody.use { os ->
                var offset = start.toInt()
                val endIdx = end.toInt() + 1
                while (offset < endIdx) {
                    val step = minOf(32768, endIdx - offset)
                    os.write(payload, offset, step)
                    os.flush()
                    offset += step
                    val d = delayPerChunkMs(start)
                    if (d > 0L) Thread.sleep(d)
                }
            }
        } else {
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { os ->
                os.write(payload)
                os.flush()
            }
        }
    }

    @Test
    fun adaptivePartCountScalesWithFileSizeAndRespectsMax() {
        assertEquals(1, DownloadPartStore.computeAdaptivePartCount(128L * 1024L, 32))
        assertEquals(2, DownloadPartStore.computeAdaptivePartCount(1L * 1024L * 1024L, 32))
        assertEquals(4, DownloadPartStore.computeAdaptivePartCount(5L * 1024L * 1024L, 32))
        assertEquals(8, DownloadPartStore.computeAdaptivePartCount(16L * 1024L * 1024L, 32))
        assertEquals(16, DownloadPartStore.computeAdaptivePartCount(40L * 1024L * 1024L, 32))
        assertEquals(32, DownloadPartStore.computeAdaptivePartCount(120L * 1024L * 1024L, 32))
        assertEquals(6, DownloadPartStore.computeAdaptivePartCount(120L * 1024L * 1024L, 6))
        assertEquals(1, DownloadPartStore.computeAdaptivePartCount(120L * 1024L * 1024L, 1))
    }

    @Test
    fun multiPartDownloadAssemblesExactBytesAndChecksum() = runBlocking {
        val payload = makePayload(3 * 1024 * 1024)
        val server = startServer { ex -> serveRange(ex, payload) }
        val id = "mp_exact"
        val partsDir = File(tempDir, "parts/$id")
        val outFile = File(tempDir, "exact.bin")

        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "exact.bin",
                url = serverUrl(server),
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 4,
                status = DownloadStatus.DOWNLOADING
            )
        )

        engine.downloadMultiPart(
            downloadId = id,
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "\"strong-v1\"",
            lastModified = "Wed, 18 Dec 2026 10:00:00 GMT",
            partsDir = partsDir,
            assembledFile = outFile,
            totalBytes = payload.size.toLong(),
            partsCount = 4,
            bufferBytes = 32768,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )

        assertTrue(outFile.exists())
        assertEquals(payload.size.toLong(), outFile.length())
        assertArrayEquals(payload, outFile.readBytes())

        val expectedHash = DownloadHelpers.computeSha256(outFile)
        val tempCheck = File(tempDir, "check.bin").apply { writeBytes(payload) }
        assertEquals(DownloadHelpers.computeSha256(tempCheck), expectedHash)
        assertTrue(DownloadPartStore.isValidPartition(dao.getChunks(id), payload.size.toLong()))
    }

    @Test
    fun dynamicSplitAndWorkStealingCompleteAsymmetricDownload() = runBlocking {
        val payload = makePayload(6 * 1024 * 1024, seed = 17)
        val rangeRequests = CopyOnWriteArrayList<String>()
        val server = startServer { ex ->
            serveRange(
                exchange = ex,
                payload = payload,
                delayPerChunkMs = { start -> if (start == 0L) 20L else 0L },
                onRangeSeen = { rangeRequests.add(it) }
            )
        }
        val id = "mp_steal"
        val partsDir = File(tempDir, "parts/$id")
        val outFile = File(tempDir, "stolen.bin")

        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "stolen.bin",
                url = serverUrl(server),
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 2,
                status = DownloadStatus.DOWNLOADING
            )
        )

        engine.downloadMultiPart(
            downloadId = id,
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "\"strong-v1\"",
            partsDir = partsDir,
            assembledFile = outFile,
            totalBytes = payload.size.toLong(),
            partsCount = 2,
            bufferBytes = 32768,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )

        assertArrayEquals(payload, outFile.readBytes())
        val finalChunks = dao.getChunks(id)
        assertTrue("Expected dynamic split > 2 chunks, got ${finalChunks.size}", finalChunks.size > 2)
        assertTrue(DownloadPartStore.isValidPartition(finalChunks, payload.size.toLong()))
    }

    @Test
    fun pauseAndResumeContinuesWithoutRestartingDownloadedBytes() = runBlocking {
        val payload = makePayload(4 * 1024 * 1024, seed = 73)
        val resumeRanges = CopyOnWriteArrayList<String>()
        var isResuming = false
        val server = startServer { ex ->
            serveRange(
                exchange = ex,
                payload = payload,
                delayPerChunkMs = { if (!isResuming) 15L else 0L },
                onRangeSeen = { r -> if (isResuming) resumeRanges.add(r) }
            )
        }
        val id = "mp_pause_resume"
        val partsDir = File(tempDir, "parts/$id")
        val outFile = File(tempDir, "resumed.bin")

        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "resumed.bin",
                url = serverUrl(server),
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 4,
                status = DownloadStatus.DOWNLOADING
            )
        )

        val job = launch(Dispatchers.IO) {
            engine.downloadMultiPart(
                downloadId = id,
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "\"strong-v1\"",
                partsDir = partsDir,
                assembledFile = outFile,
                totalBytes = payload.size.toLong(),
                partsCount = 4,
                bufferBytes = 16384,
                wifiOnly = false,
                autoRetry = true,
                httpClient = okHttpClient
            )
        }

        withTimeout(5000L) {
            while (DownloadPartStore.totalBytesOnDisk(partsDir, dao.getChunks(id)) < 128L * 1024L) {
                delay(30L)
            }
        }
        job.cancel()
        job.join()

        val savedChunks = dao.getChunks(id)
        val bytesBeforeResume = DownloadPartStore.totalBytesOnDisk(partsDir, savedChunks)
        assertTrue("Expected partial bytes > 0 before resume", bytesBeforeResume > 0L)
        assertTrue("Expected partial bytes < total", bytesBeforeResume < payload.size.toLong())

        isResuming = true
        engine.downloadMultiPart(
            downloadId = id,
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "\"strong-v1\"",
            partsDir = partsDir,
            assembledFile = outFile,
            totalBytes = payload.size.toLong(),
            partsCount = 4,
            bufferBytes = 32768,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )

        assertArrayEquals(payload, outFile.readBytes())
        assertTrue("Expected resume range requests", resumeRanges.isNotEmpty())
        val zeroStartCount = resumeRanges.count { it.startsWith("bytes=0-") }
        val nonZeroStartCount = resumeRanges.count {
            val start = it.removePrefix("bytes=").substringBefore('-').toLongOrNull() ?: 0L
            start > 0L
        }
        assertTrue("Expected non-zero resume offsets, got $resumeRanges", nonZeroStartCount >= 1)
        assertEquals("Should not restart chunk 0 from byte 0 if it already had bytes", 0, zeroStartCount)
    }

    @Test
    fun concurrentPauseCallsAndResumeDoNotCorruptFiles() = runBlocking {
        val payload = makePayload(2 * 1024 * 1024, seed = 41)
        val server = startServer { ex ->
            serveRange(ex, payload, delayPerChunkMs = { 5L })
        }
        val id = "concurrent_pr"
        val partsDir = File(tempDir, "parts/$id")
        val outFile = File(tempDir, "concurrent.bin")
        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "concurrent.bin",
                url = serverUrl(server),
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 4,
                status = DownloadStatus.DOWNLOADING
            )
        )

        val worker = launch(Dispatchers.IO) {
            try {
                engine.downloadMultiPart(
                    downloadId = id,
                    url = serverUrl(server),
                    headers = emptyMap(),
                    etag = "\"strong-v1\"",
                    partsDir = partsDir,
                    assembledFile = outFile,
                    totalBytes = payload.size.toLong(),
                    partsCount = 4,
                    bufferBytes = 16384,
                    wifiOnly = false,
                    autoRetry = true,
                    httpClient = okHttpClient
                )
            } catch (_: CancellationException) {
            }
        }
        delay(80L)
        val pauses = List(5) { launch(Dispatchers.IO) { engine.pauseDownloadAndWait(id) } }
        worker.cancel()
        worker.join()
        pauses.forEach { it.join() }

        val chunks = dao.getChunks(id)
        assertTrue(DownloadPartStore.isValidPartition(chunks, payload.size.toLong()))

        engine.downloadMultiPart(
            downloadId = id,
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "\"strong-v1\"",
            partsDir = partsDir,
            assembledFile = outFile,
            totalBytes = payload.size.toLong(),
            partsCount = 4,
            bufferBytes = 32768,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )
        assertArrayEquals(payload, outFile.readBytes())
    }

    @Test
    fun missingShortAndOverlongSegmentsRecoverCleanly() = runBlocking {
        val payload = makePayload(256 * 1024, seed = 11)
        val server = startServer { ex -> serveRange(ex, payload) }
        val id = "mp_recover"
        val partsDir = File(tempDir, "parts/$id").apply { mkdirs() }
        val outFile = File(tempDir, "recovered.bin")
        val chunks = DownloadPartStore.createInitialChunks(id, payload.size.toLong(), 4)
        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "recovered.bin",
                url = serverUrl(server),
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 4,
                status = DownloadStatus.PAUSED
            )
        )
        // DB falsely claims all completed
        dao.upsertChunks(chunks.map { it.copy(currentByte = it.endByte + 1L, completed = true) })

        // Part 0 missing; Part 1 short; Part 2 overlong; Part 3 intact
        val c1 = chunks[1]
        DownloadPartStore.partFileInDir(partsDir, 1)
            .writeBytes(payload.copyOfRange(c1.startByte.toInt(), c1.startByte.toInt() + 1000))
        val c2 = chunks[2]
        val overlong = payload.copyOfRange(c2.startByte.toInt(), c2.endByte.toInt() + 1) + ByteArray(512) { 0x7F }
        DownloadPartStore.partFileInDir(partsDir, 2).writeBytes(overlong)
        val c3 = chunks[3]
        DownloadPartStore.partFileInDir(partsDir, 3)
            .writeBytes(payload.copyOfRange(c3.startByte.toInt(), c3.endByte.toInt() + 1))

        val diskBytesBefore = DownloadPartStore.totalBytesOnDisk(partsDir, chunks)
        assertTrue(diskBytesBefore < payload.size.toLong())

        engine.downloadMultiPart(
            downloadId = id,
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "\"strong-v1\"",
            partsDir = partsDir,
            assembledFile = outFile,
            totalBytes = payload.size.toLong(),
            partsCount = 4,
            bufferBytes = 16384,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )
        assertArrayEquals(payload, outFile.readBytes())
    }

    @Test
    fun corruptedAssemblyFailsCleanlyAndPreservesPartFiles() {
        val payload = makePayload(4096)
        val partsDir = File(tempDir, "parts/corrupt").apply { mkdirs() }
        val outFile = File(tempDir, "corrupt.bin")
        val chunks = DownloadPartStore.createInitialChunks("corrupt", payload.size.toLong(), 4)
        chunks.forEachIndexed { idx, c ->
            val raw = payload.copyOfRange(c.startByte.toInt(), c.endByte.toInt() + 1)
            val written = if (idx == 2) raw.copyOf(raw.size - 10) else raw
            DownloadPartStore.partFileInDir(partsDir, c.chunkIndex).writeBytes(written)
        }
        assertFalse(DownloadPartStore.validatePartsForAssembly(partsDir, chunks, payload.size.toLong()))
        assertFalse(DownloadPartStore.assemblePartsToFile(partsDir, chunks, payload.size.toLong(), outFile))
        // Parts MUST still exist for recovery!
        chunks.forEach { c ->
            assertTrue("Part ${c.chunkIndex} must be preserved on assembly failure", DownloadPartStore.partFileInDir(partsDir, c.chunkIndex).exists())
        }
    }

    @Test
    fun singleStreamHttp200OnResumePreservesExistingPartialFile() = runBlocking {
        val fullPayload = makePayload(16384, seed = 29)
        val existingBytes = fullPayload.copyOf(4096)
        val server = startServer { ex ->
            ex.responseHeaders.set("Accept-Ranges", "bytes")
            ex.responseHeaders.set("ETag", "\"same-etag\"")
            ex.sendResponseHeaders(200, fullPayload.size.toLong())
            ex.responseBody.use { it.write(fullPayload) }
        }
        val partFile = File(tempDir, "single200.part").apply { writeBytes(existingBytes) }
        try {
            engine.downloadSingleStream(
                downloadId = "ss_200",
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "\"same-etag\"",
                partFile = partFile,
                knownTotal = fullPayload.size.toLong(),
                acceptRanges = true,
                bufferBytes = 8192,
                wifiOnly = false,
                autoRetry = false,
                httpClient = okHttpClient
            )
            fail("Expected exception when server replies HTTP 200 on resume")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("200") || expected.message.orEmpty().contains("preserved"))
        }
        assertEquals(existingBytes.size.toLong(), partFile.length())
        assertArrayEquals(existingBytes, partFile.readBytes())
    }

    @Test
    fun http206InvalidContentRangePreservesExistingBytes() = runBlocking {
        val existingBytes = makePayload(2048, seed = 5)
        val badHeaders = listOf(
            "bytes 100-3000/10000",   // wrong start
            "bytes 2048-1000/10000",  // inverted range
            "bytes 2048-4095/9999"    // mismatched total
        )
        for ((idx, header) in badHeaders.withIndex()) {
            val server = startServer { ex ->
                ex.responseHeaders.set("Content-Range", header)
                val body = ByteArray(100) { 1 }
                ex.sendResponseHeaders(206, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            val partFile = File(tempDir, "bad206_$idx.part").apply { writeBytes(existingBytes) }
            try {
                engine.downloadSingleStream(
                    downloadId = "ss_bad206_$idx",
                    url = serverUrl(server),
                    headers = emptyMap(),
                    etag = "",
                    partFile = partFile,
                    knownTotal = 10000L,
                    acceptRanges = true,
                    bufferBytes = 4096,
                    wifiOnly = false,
                    autoRetry = false,
                    httpClient = okHttpClient
                )
                fail("Expected error for invalid Content-Range: $header")
            } catch (_: IllegalStateException) {
                assertEquals(existingBytes.size.toLong(), partFile.length())
                assertArrayEquals(existingBytes, partFile.readBytes())
            }
        }
    }

    @Test
    fun http416ConfirmedCompleteAndSizeChanged() = runBlocking {
        val payload = makePayload(4096, seed = 13)
        // Case A: server confirms exact size already downloaded
        val completeServer = startServer { ex ->
            ex.responseHeaders.set("Content-Range", "bytes */${payload.size}")
            ex.sendResponseHeaders(416, -1)
            ex.close()
        }
        val completePart = File(tempDir, "r416_ok.part").apply { writeBytes(payload) }
        dao.upsert(DownloadEntity("ss_416_ok", "ok.bin", serverUrl(completeServer), totalBytes = -1L))
        engine.downloadSingleStream(
            downloadId = "ss_416_ok",
            url = serverUrl(completeServer),
            headers = emptyMap(),
            etag = "",
            partFile = completePart,
            knownTotal = -1L,
            acceptRanges = true,
            bufferBytes = 4096,
            wifiOnly = false,
            autoRetry = false,
            httpClient = okHttpClient
        )
        assertArrayEquals(payload, completePart.readBytes())

        // Case B: server reports different total size -> throw and preserve file
        val changedServer = startServer { ex ->
            ex.responseHeaders.set("Content-Range", "bytes */99999")
            ex.sendResponseHeaders(416, -1)
            ex.close()
        }
        val changedPart = File(tempDir, "r416_bad.part").apply { writeBytes(payload) }
        try {
            engine.downloadSingleStream(
                downloadId = "ss_416_bad",
                url = serverUrl(changedServer),
                headers = emptyMap(),
                etag = "",
                partFile = changedPart,
                knownTotal = 99999L,
                acceptRanges = true,
                bufferBytes = 4096,
                wifiOnly = false,
                autoRetry = false,
                httpClient = okHttpClient
            )
            fail("Expected HTTP 416 size mismatch error")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("416"))
        }
        assertArrayEquals(payload, changedPart.readBytes())
    }

    @Test
    fun etagMismatchPreservesExistingPartialFile() = runBlocking {
        val existing = makePayload(2048, seed = 9)
        val server = startServer { ex ->
            ex.responseHeaders.set("ETag", "\"new-v2\"")
            val body = makePayload(8192, seed = 88)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        val partFile = File(tempDir, "etag_mismatch.part").apply { writeBytes(existing) }
        try {
            engine.downloadSingleStream(
                downloadId = "ss_etag",
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "\"old-v1\"",
                partFile = partFile,
                knownTotal = 8192L,
                acceptRanges = true,
                bufferBytes = 4096,
                wifiOnly = false,
                autoRetry = true,
                httpClient = okHttpClient
            )
            fail("Expected ETag mismatch error")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("ETag", ignoreCase = true))
        }
        assertArrayEquals(existing, partFile.readBytes())
    }

    @Test
    fun http429RetryAfterRetriesAndSucceeds() = runBlocking {
        val payload = makePayload(8192, seed = 23)
        val attempts = AtomicInteger(0)
        val server = startServer { ex ->
            if (attempts.getAndIncrement() == 0) {
                ex.responseHeaders.set("Retry-After", "0")
                ex.sendResponseHeaders(429, -1)
                ex.close()
            } else {
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        val partFile = File(tempDir, "retry429.part")
        engine.downloadSingleStream(
            downloadId = "ss_429",
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "",
            partFile = partFile,
            knownTotal = payload.size.toLong(),
            acceptRanges = false,
            bufferBytes = 4096,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )
        assertTrue(attempts.get() >= 2)
        assertArrayEquals(payload, partFile.readBytes())

        // Retry-After parser checks (delta-seconds + HTTP-date)
        assertEquals(5000L, DownloadHelpers.parseRetryAfterMillis("5"))
        assertEquals(30_000L, DownloadHelpers.parseRetryAfterMillis("120"))
        val now = 1_700_000_000_000L
        val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        val dateStr = sdf.format(Date(now + 4000L))
        assertEquals(4000L, DownloadHelpers.parseRetryAfterMillis(dateStr, nowMs = now))
    }

    @Test
    fun singleStreamFallbackWhenServerOmitsRangeSupport() = runBlocking {
        val payload = makePayload(128 * 1024, seed = 37)
        val server = startServer { ex ->
            // Always ignore Range header and send HTTP 200
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        val id = "fallback_ss"
        val partsDir = File(tempDir, "parts/$id")
        val outFile = File(tempDir, "fallback.bin")
        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "fallback.bin",
                url = serverUrl(server),
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 2
            )
        )
        try {
            engine.downloadMultiPart(
                downloadId = id,
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "",
                partsDir = partsDir,
                assembledFile = outFile,
                totalBytes = payload.size.toLong(),
                partsCount = 2,
                bufferBytes = 16384,
                wifiOnly = false,
                autoRetry = false,
                httpClient = okHttpClient
            )
            fail("Expected RangeNotSupportedException when server replies HTTP 200 to ranged requests")
        } catch (_: RangeNotSupportedException) {
            // Expected — now fallback to single-stream download
        }
        val singlePart = File(tempDir, "fallback.part")
        engine.downloadSingleStream(
            downloadId = id,
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "",
            partFile = singlePart,
            knownTotal = payload.size.toLong(),
            acceptRanges = false,
            bufferBytes = 16384,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )
        assertArrayEquals(payload, singlePart.readBytes())
    }

    @Test
    fun hlsPausePreservesPersistedSegmentBytesInsteadOfResettingToZero() = runBlocking {
        val id = "hls-pause-bytes"
        val hlsDir = File(File(context.filesDir, "udm_active"), "hls_$id").apply { mkdirs() }
        File(hlsDir, "vseg_00000.bin").writeBytes(ByteArray(12_345))
        File(hlsDir, "aseg_00000.bin").writeBytes(ByteArray(4_321))
        File(hlsDir, "init_video.mp4").writeBytes(ByteArray(1_000))
        File(hlsDir, "vseg_00001.tmp").writeBytes(ByteArray(9_999))
        File(hlsDir, "hls_manifest.json").writeText("{}")

        val expected = 12_345L + 4_321L + 1_000L
        assertEquals(expected, HlsMuxer.computeDownloadedBytes(hlsDir))

        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "stream.mp4",
                url = "http://127.0.0.1/master.m3u8",
                isHls = true,
                status = DownloadStatus.DOWNLOADING,
                downloadedBytes = expected,
                totalBytes = 100_000L
            )
        )
        engine.pauseDownloadAndWait(id)
        val afterPause = dao.getById(id)
        assertNotNull(afterPause)
        assertEquals(DownloadStatus.PAUSED, afterPause!!.status)
        assertEquals(expected, afterPause.downloadedBytes)
    }

    @Test
    fun hlsManifestPinningKeepsQualityAndSkipsSavedSegmentsAcrossTokenRotation() = runBlocking {
        val seg0Hits = AtomicInteger(0)
        val seg1Hits = AtomicInteger(0)
        val token = AtomicInteger(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { exchange ->
                try {
                    val path = exchange.requestURI.path
                    val body = when (path) {
                        "/master.m3u8" -> """
                            #EXTM3U
                            #EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720
                            /v720.m3u8?token=t${token.get()}
                            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080
                            /v1080.m3u8?token=t${token.get()}
                        """.trimIndent().toByteArray()
                        "/v720.m3u8" -> """
                            #EXTM3U
                            #EXT-X-TARGETDURATION:4
                            #EXTINF:4.0,
                            /seg0.ts?token=t${token.get()}
                            #EXTINF:4.0,
                            /seg1.ts?token=t${token.get()}
                            #EXT-X-ENDLIST
                        """.trimIndent().toByteArray()
                        "/seg0.ts" -> {
                            seg0Hits.incrementAndGet()
                            ByteArray(1024) { 1 }
                        }
                        "/seg1.ts" -> {
                            seg1Hits.incrementAndGet()
                            ByteArray(1024) { 2 }
                        }
                        else -> ByteArray(0)
                    }
                    val code = if (body.isEmpty()) 404 else 200
                    exchange.sendResponseHeaders(code, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                } catch (_: Exception) {
                    runCatching { exchange.close() }
                }
            }
            start()
        }
        servers.add(server)

        val workDir = File(tempDir, "hls_pin_test").apply { mkdirs() }
        val output = File(tempDir, "hls_pin_out.mp4")
        val muxer = HlsMuxer { okHttpClient }
        val masterUrl = "http://127.0.0.1:${server.address.port}/master.m3u8"

        // Run 1: pins 720p and downloads seg0 + seg1
        muxer.downloadAndMuxToMp4(
            playlistUrl = masterUrl,
            headers = emptyMap(),
            workDir = workDir,
            outputFile = output,
            preferredQuality = "720p",
            concurrency = 2,
            httpClient = okHttpClient,
            onProgress = {},
            onMuxing = {}
        )
        assertEquals(1, seg0Hits.get())
        assertEquals(1, seg1Hits.get())
        assertTrue(File(workDir, "hls_manifest.json").exists())

        // Rotate signed token and change requested quality to 1080p:
        // Run 2 must stay pinned to 720p and reuse existing vseg_00000.bin & vseg_00001.bin without re-fetching.
        token.set(2)
        muxer.downloadAndMuxToMp4(
            playlistUrl = masterUrl,
            headers = emptyMap(),
            workDir = workDir,
            outputFile = output,
            preferredQuality = "1080p",
            concurrency = 2,
            httpClient = okHttpClient,
            onProgress = {},
            onMuxing = {}
        )
        assertEquals(1, seg0Hits.get())
        assertEquals(1, seg1Hits.get())
    }

    @Test
    fun multiPartMetadataMismatchPreservesExistingBinFiles() = runBlocking {
        val id = "mp-mismatch"
        val partsDir = DownloadPartStore.partsDirFor(File(context.filesDir, "udm_active"), id).apply { mkdirs() }
        val savedPart = File(partsDir, "part_000.bin")
        val savedBytes = ByteArray(2048) { 7 }
        savedPart.writeBytes(savedBytes)

        val server = startServer { exchange ->
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }

        var caught: Throwable? = null
        try {
            engine.downloadMultiPart(
                downloadId = id,
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "",
                partsDir = partsDir,
                assembledFile = File(tempDir, "$id.part"),
                totalBytes = 10_000L,
                partsCount = 2,
                bufferBytes = 16384,
                wifiOnly = false,
                autoRetry = false,
                httpClient = okHttpClient
            )
        } catch (t: Throwable) {
            caught = t
        }
        assertNotNull(caught)
        assertTrue(caught!!.message.orEmpty().contains("preserved on disk"))
        assertTrue(savedPart.exists())
        assertArrayEquals(savedBytes, savedPart.readBytes())
    }

    @Test
    fun contentRangeParsingAndStrongEtagValidation() {
        val r1 = DownloadHelpers.parseContentRangeDetails("bytes 1024-2047/4096")
        assertEquals(1024L, r1.start)
        assertEquals(2047L, r1.end)
        assertEquals(4096L, r1.total)

        val r2 = DownloadHelpers.parseContentRangeDetails("bytes */4096")
        assertEquals(null, r2.start)
        assertEquals(null, r2.end)
        assertEquals(4096L, r2.total)

        val r3 = DownloadHelpers.parseContentRangeDetails("bytes 0-99/*")
        assertEquals(0L, r3.start)
        assertEquals(99L, r3.end)
        assertEquals(null, r3.total)

        val bad = DownloadHelpers.parseContentRangeDetails("invalid-header")
        assertEquals(null, bad.start)
        assertEquals(null, bad.end)
        assertEquals(null, bad.total)

        assertTrue(DownloadHelpers.isStrongEtag("\"abc123\""))
        assertFalse(DownloadHelpers.isStrongEtag("W/\"abc123\""))
        assertFalse(DownloadHelpers.isStrongEtag(""))
    }

    @Test
    fun roomMigration2To3AddsNewColumnsPreservingRows() {
        val dbName = "migration_test_${System.nanoTime()}.db"
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE downloads (
                            id TEXT PRIMARY KEY NOT NULL,
                            fileName TEXT NOT NULL,
                            url TEXT NOT NULL,
                            etag TEXT NOT NULL DEFAULT ''
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE download_chunks (
                            downloadId TEXT NOT NULL,
                            chunkIndex INTEGER NOT NULL,
                            startByte INTEGER NOT NULL,
                            endByte INTEGER NOT NULL,
                            currentByte INTEGER NOT NULL,
                            completed INTEGER NOT NULL,
                            PRIMARY KEY(downloadId, chunkIndex)
                        )
                        """.trimIndent()
                    )
                    db.execSQL("INSERT INTO downloads (id, fileName, url, etag) VALUES ('d1', 'video.mp4', 'https://example.com/v.mp4', '\"e1\"')")
                    db.execSQL("INSERT INTO download_chunks (downloadId, chunkIndex, startByte, endByte, currentByte, completed) VALUES ('d1', 0, 0, 99, 50, 0)")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val db = helper.writableDatabase
        try {
            AppDatabase.MIGRATION_2_3.migrate(db)

            db.query("SELECT id, fileName, etag, lastModified, expectedChecksum, retryCount FROM downloads WHERE id = 'd1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("d1", c.getString(0))
                assertEquals("video.mp4", c.getString(1))
                assertEquals("\"e1\"", c.getString(2))
                assertEquals("", c.getString(3))
                assertEquals("", c.getString(4))
                assertEquals(0, c.getInt(5))
            }
            db.query("SELECT downloadId, chunkIndex, currentByte, retryCount FROM download_chunks WHERE downloadId = 'd1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(50L, c.getLong(2))
                assertEquals(0, c.getInt(3))
            }
            assertNotNull(db)
        } finally {
            db.close()
            helper.close()
            context.deleteDatabase(dbName)
        }
    }

    private class InMemoryDownloadDao : DownloadDao {
        private val itemsFlow = MutableStateFlow<List<DownloadEntity>>(emptyList())
        private val chunksMap = mutableMapOf<String, MutableMap<Int, DownloadChunkEntity>>()
        private val chunksFlows = mutableMapOf<String, MutableStateFlow<List<DownloadChunkEntity>>>()
        private val lock = Any()

        override fun observeAll(): Flow<List<DownloadEntity>> = itemsFlow

        override suspend fun getAllOnce(): List<DownloadEntity> = synchronized(lock) { itemsFlow.value }

        override suspend fun getPausedDownloads(): List<DownloadEntity> = synchronized(lock) {
            itemsFlow.value.filter { it.status == DownloadStatus.PAUSED }
        }

        override suspend fun countScheduledPaused(): Int = synchronized(lock) {
            itemsFlow.value.count { it.status == DownloadStatus.PAUSED && it.errorMessage.startsWith("Scheduled for", ignoreCase = true) }
        }

        override suspend fun getActiveAndQueuedIds(): List<String> = synchronized(lock) {
            itemsFlow.value.filter {
                it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.MUXING
            }.map { it.id }
        }

        override suspend fun getFinishedIds(): List<String> = synchronized(lock) {
            itemsFlow.value.filter { it.status == DownloadStatus.FINISHED }.map { it.id }
        }

        override suspend fun getPerItemSpeedLimit(id: String): Long? = synchronized(lock) {
            itemsFlow.value.firstOrNull { it.id == id }?.perItemSpeedLimitBytesPerSec
        }

        override suspend fun findByFileNameAndHidden(fileName: String, hiddenFile: Boolean): List<DownloadEntity> = synchronized(lock) {
            itemsFlow.value.filter { it.fileName.equals(fileName, ignoreCase = true) && it.hiddenFile == hiddenFile }
        }

        override suspend fun getQueuedDownloads(): List<DownloadEntity> = synchronized(lock) {
            itemsFlow.value.filter { it.status == DownloadStatus.QUEUED }
        }

        override suspend fun getFileNamesInFolder(saveFolder: String, hiddenFile: Boolean): List<String> = synchronized(lock) {
            itemsFlow.value.filter { it.saveFolder.equals(saveFolder, ignoreCase = true) && it.hiddenFile == hiddenFile }.map { it.fileName }
        }

        override suspend fun getById(id: String): DownloadEntity? = synchronized(lock) {
            itemsFlow.value.firstOrNull { it.id == id }
        }

        override suspend fun upsert(item: DownloadEntity) = synchronized(lock) {
            val rest = itemsFlow.value.filterNot { it.id == item.id }
            itemsFlow.value = (listOf(item) + rest).sortedByDescending { it.createdAt }
        }

        override suspend fun updateProgress(
            id: String,
            downloadedBytes: Long,
            totalBytes: Long,
            speed: Long,
            status: DownloadStatus,
            error: String
        ) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(
                    downloadedBytes = downloadedBytes,
                    totalBytes = totalBytes,
                    speedBytesPerSec = speed,
                    status = status,
                    errorMessage = error
                ) else it
            }
        }

        override suspend fun updateStatus(id: String, status: DownloadStatus, error: String) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(status = status, speedBytesPerSec = 0L, errorMessage = error) else it
            }
        }

        override suspend fun updateDownloadedBytesOnly(id: String, downloadedBytes: Long) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(downloadedBytes = downloadedBytes, speedBytesPerSec = 0L) else it
            }
        }

        override suspend fun updateValidators(id: String, etag: String, lastModified: String) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(etag = etag, lastModified = lastModified) else it
            }
        }

        override suspend fun updateRetryCount(id: String, retryCount: Int) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(retryCount = retryCount) else it
            }
        }

        override suspend fun refreshUrl(
            id: String,
            newUrl: String,
            headersJson: String,
            isHls: Boolean,
            mimeType: String,
            newPageUrl: String,
            status: DownloadStatus
        ) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(
                    url = newUrl,
                    headersJson = headersJson,
                    isHls = isHls,
                    mimeType = mimeType,
                    pageUrl = if (newPageUrl.isNotBlank()) newPageUrl else it.pageUrl,
                    etag = "",
                    lastModified = "",
                    retryCount = 0,
                    speedBytesPerSec = 0L,
                    status = status,
                    errorMessage = ""
                ) else it
            }
        }

        override suspend fun updateFileLocation(
            id: String,
            fileName: String,
            localPath: String,
            contentUri: String
        ) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(fileName = fileName, localPath = localPath, contentUri = contentUri) else it
            }
        }

        override suspend fun updateQueuePriority(id: String, priority: Int) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(queuePriority = priority) else it
            }.sortedWith(compareByDescending<DownloadEntity> { it.queuePriority }.thenByDescending { it.createdAt })
        }

        override suspend fun getMaxQueuePriority(): Int = synchronized(lock) {
            itemsFlow.value.maxOfOrNull { it.queuePriority } ?: 0
        }

        override suspend fun updatePerItemSpeedLimit(id: String, bytesPerSec: Long) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(perItemSpeedLimitBytesPerSec = bytesPerSec) else it
            }
        }

        override suspend fun updateOutputContainer(id: String, container: String) = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.id == id) it.copy(outputContainer = container) else it
            }
        }

        override suspend fun resumeAllPaused() = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.map {
                if (it.status == DownloadStatus.PAUSED) it.copy(status = DownloadStatus.QUEUED, speedBytesPerSec = 0L, errorMessage = "") else it
            }
        }

        override suspend fun deleteFinished() = synchronized(lock) {
            itemsFlow.value = itemsFlow.value.filterNot { it.status == DownloadStatus.FINISHED }
        }

        override suspend fun deleteById(id: String) {
            synchronized(lock) {
                itemsFlow.value = itemsFlow.value.filterNot { it.id == id }
                chunksMap.remove(id)
                chunksFlows.remove(id)
            }
        }

        override suspend fun getChunks(downloadId: String): List<DownloadChunkEntity> = synchronized(lock) {
            chunksMap[downloadId]?.values?.sortedBy { it.startByte } ?: emptyList()
        }

        override fun observeChunks(downloadId: String): Flow<List<DownloadChunkEntity>> = synchronized(lock) {
            chunksFlows.getOrPut(downloadId) {
                MutableStateFlow(chunksMap[downloadId]?.values?.sortedBy { it.startByte } ?: emptyList())
            }.map { it }
        }

        override suspend fun upsertChunks(chunks: List<DownloadChunkEntity>) = synchronized(lock) {
            chunks.groupBy { it.downloadId }.forEach { (id, list) ->
                val map = chunksMap.getOrPut(id) { mutableMapOf() }
                list.forEach { map[it.chunkIndex] = it }
                chunksFlows.getOrPut(id) { MutableStateFlow(emptyList()) }.value =
                    map.values.sortedBy { it.startByte }
            }
        }

        override suspend fun updateChunk(
            downloadId: String,
            chunkIndex: Int,
            currentByte: Long,
            completed: Boolean
        ) = synchronized(lock) {
            val map = chunksMap[downloadId] ?: return@synchronized
            val existing = map[chunkIndex] ?: return@synchronized
            map[chunkIndex] = existing.copy(currentByte = currentByte, completed = completed)
            chunksFlows[downloadId]?.value = map.values.sortedBy { it.startByte }
        }

        override suspend fun deleteChunks(downloadId: String) = synchronized(lock) {
            chunksMap.remove(downloadId)
            chunksFlows[downloadId]?.value = emptyList()
        }
    }
}
