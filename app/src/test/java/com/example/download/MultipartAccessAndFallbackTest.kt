package com.example.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.SettingsRepository
import com.example.network.HttpCompatibility
import com.example.network.HttpCompatibility.HttpAccessCategory
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MultipartAccessAndFallbackTest {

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
        setNetworkConnected(true)
        dao = InMemoryDownloadDao()
        settingsRepo = SettingsRepository(context)
        okHttpClient = OkHttpClient.Builder().build()
        engine = DownloadEngine(context, dao, settingsRepo) { okHttpClient }
        tempDir = Files.createTempDirectory("udm_mp_access_test").toFile()
        runBlocking {
            settingsRepo.update {
                it.copy(
                    maxConcurrentDownloads = 2,
                    partsCount = 6,
                    chunksPerPart = 4,
                    maxHttpRequests = 8,
                    maxHttpRequestsPerHost = 6,
                    autoRetry = true,
                    speedTotals = false
                )
            }
        }
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
        runCatching { engine.release() }
        runCatching { tempDir.deleteRecursively() }
        runCatching { activeDir().deleteRecursively() }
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

    private fun activeDir(): File = File(context.filesDir, "udm_active").apply { mkdirs() }

    private fun makePayload(size: Int, seed: Int = 37): ByteArray =
        ByteArray(size) { i -> ((i * seed + (i ushr 5)) and 0xFF).toByte() }

    private fun parseRangeHeader(header: String?, totalLen: Int): Pair<Int, Int>? {
        if (header == null || !header.startsWith("bytes=")) return null
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val parts = spec.split('-')
        if (parts.size != 2) return null
        val start = parts[0].toIntOrNull() ?: return null
        val end = parts[1].toIntOrNull() ?: (totalLen - 1)
        return start to end.coerceAtMost(totalLen - 1)
    }

    private fun sendRangeSlice(ex: HttpExchange, payload: ByteArray, start: Int, end: Int, etag: String? = null) {
        val slice = payload.copyOfRange(start, end + 1)
        if (etag != null) ex.responseHeaders.add("ETag", etag)
        ex.responseHeaders.add("Accept-Ranges", "bytes")
        ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
        ex.responseHeaders.add("Content-Length", slice.size.toString())
        ex.sendResponseHeaders(206, slice.size.toLong())
        ex.responseBody.use { it.write(slice) }
    }

    private fun startServer(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/file") { ex ->
            try {
                handler(ex)
            } catch (_: Exception) {
                runCatching { ex.close() }
            }
        }
        server.start()
        servers.add(server)
        return server
    }

    private fun serverUrl(server: HttpServer, query: String = ""): String =
        "http://127.0.0.1:${server.address.port}/file" + (if (query.isNotEmpty()) "?$query" else "")

    private suspend fun waitUntil(timeoutMs: Long = 15_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(25L)
            }
        }
    }

    private fun readSavedBytes(item: DownloadEntity): ByteArray {
        if (item.localPath.isNotBlank()) {
            val f = File(item.localPath)
            if (f.exists()) return f.readBytes()
        }
        if (item.contentUri.isNotBlank()) {
            val uri = android.net.Uri.parse(item.contentUri)
            context.contentResolver.openInputStream(uri)?.use { return it.readBytes() }
        }
        val fallback = File(item.saveFolder, item.fileName)
        if (fallback.exists()) return fallback.readBytes()
        throw AssertionError("Saved file missing for ${item.id}")
    }

    // 1. Six-part successful download
    @Test
    fun scenario01_sixPartSuccessfulDownload_rangesContiguousAndExactBytes() = runBlocking {
        val payload = makePayload(600_000)
        val chunks = DownloadPartStore.createInitialChunks("dl_s1", payload.size.toLong(), 6)
        assertEquals(6, chunks.size)
        assertTrue(DownloadPartStore.isValidPartition(chunks, payload.size.toLong()))

        val server = startServer { ex ->
            val range = parseRangeHeader(ex.requestHeaders.getFirst("Range"), payload.size)
            if (range != null) {
                sendRangeSlice(ex, payload, range.first, range.second, etag = "\"s1-etag\"")
            } else {
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), "dl_s1")
        val assembled = File(tempDir, "s1.bin")
        engine.downloadMultiPart(
            downloadId = "dl_s1",
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "\"s1-etag\"",
            partsDir = partsDir,
            assembledFile = assembled,
            totalBytes = payload.size.toLong(),
            partsCount = 6,
            bufferBytes = 16 * 1024,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )
        assertTrue(assembled.exists())
        assertArrayEquals(payload, assembled.readBytes())
    }

    // 2. Part 4 returning HTTP 403 (permanent forbidden)
    @Test
    fun scenario02_part4ReturningHttp403_reportsExactPartAndPreservesOtherParts() = runBlocking {
        val payload = makePayload(600_000)
        val id = "dl_s2"
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id).apply { mkdirs() }
        val chunks = DownloadPartStore.createInitialChunks(id, payload.size.toLong(), 6)
        val part4Start = chunks[3].startByte
        val part4End = chunks[3].endByte
        val server = startServer { ex ->
            val range = parseRangeHeader(ex.requestHeaders.getFirst("Range"), payload.size)
                ?: (0 to payload.size - 1)
            if (range.first.toLong() == part4Start && range.second.toLong() == part4End) {
                val msg = "Access denied for this segment".toByteArray()
                ex.sendResponseHeaders(403, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
            } else {
                sendRangeSlice(ex, payload, range.first, range.second, etag = "\"s2-etag\"")
            }
        }
        val assembled = File(tempDir, "s2.bin")
        var caught: Throwable? = null
        try {
            engine.downloadMultiPart(
                downloadId = id,
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "\"s2-etag\"",
                partsDir = partsDir,
                assembledFile = assembled,
                totalBytes = payload.size.toLong(),
                partsCount = 6,
                bufferBytes = 16 * 1024,
                wifiOnly = false,
                autoRetry = true,
                httpClient = okHttpClient
            )
            fail("Expected DownloadHttpException for permanent HTTP 403 on Part 4/6")
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue("Expected DownloadHttpException, got $caught", caught is DownloadHttpException)
        val httpErr = caught as DownloadHttpException
        assertEquals(403, httpErr.httpCode)
        assertEquals(3, httpErr.partIndex)
        assertTrue("Message should identify Part 4/6: ${httpErr.message}", httpErr.message.orEmpty().contains("Part 4/6"))
        assertFalse(assembled.exists())
        // All other 5 parts should have completed and been preserved on disk.
        val savedChunks = dao.getChunks(id)
        val doneCount = savedChunks.count { it.completed }
        assertTrue("Expected healthy sibling parts to be preserved, got $doneCount/6", doneCount >= 4)
    }

    // 3. Part 4 returning HTTP 416
    @Test
    fun scenario03_part4ReturningHttp416_reportsPart4AndPreservesParts() = runBlocking {
        val payload = makePayload(600_000)
        val id = "dl_s3"
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id).apply { mkdirs() }
        val chunks = DownloadPartStore.createInitialChunks(id, payload.size.toLong(), 6)
        val part4Start = chunks[3].startByte
        val server = startServer { ex ->
            val range = parseRangeHeader(ex.requestHeaders.getFirst("Range"), payload.size)
                ?: (0 to payload.size - 1)
            if (range.first.toLong() == part4Start) {
                ex.responseHeaders.add("Content-Range", "bytes */${payload.size}")
                ex.sendResponseHeaders(416, -1)
                ex.close()
            } else {
                sendRangeSlice(ex, payload, range.first, range.second, etag = "\"s3-etag\"")
            }
        }
        val assembled = File(tempDir, "s3.bin")
        var caught: Throwable? = null
        try {
            engine.downloadMultiPart(
                downloadId = id,
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "\"s3-etag\"",
                partsDir = partsDir,
                assembledFile = assembled,
                totalBytes = payload.size.toLong(),
                partsCount = 6,
                bufferBytes = 16 * 1024,
                wifiOnly = false,
                autoRetry = false,
                httpClient = okHttpClient
            )
            fail("Expected DownloadHttpException for HTTP 416 on Part 4/6")
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue("Expected DownloadHttpException, got $caught", caught is DownloadHttpException)
        val httpErr = caught as DownloadHttpException
        assertEquals(416, httpErr.httpCode)
        assertEquals(3, httpErr.partIndex)
        assertTrue("Message should mention Part 4/6: ${httpErr.message}", httpErr.message.orEmpty().contains("Part 4/6"))
        assertFalse(assembled.exists())
    }

    // 4. Missing Referer classification
    @Test
    fun scenario04_missingReferer_classifiedAsHotlinkNotExpired() {
        val diag = HttpCompatibility.classifyHttpForbidden(
            httpCode = 403,
            requestUrl = "https://cdn.example.com/video.mp4",
            hadRange = true,
            hadCookie = true,
            hadReferer = false,
            hadOrigin = false,
            bodySnippet = "Direct access denied. Missing Referer header."
        )
        assertEquals(HttpAccessCategory.MISSING_REFERER_OR_HOTLINK, diag.category)
        assertTrue(diag.userMessage.contains("hotlink/Referer", ignoreCase = true))
        assertFalse(diag.userMessage.contains("Link expired", ignoreCase = true))
    }

    // 5. Missing cookies classification
    @Test
    fun scenario05_missingCookies_classifiedAsSessionRequired() {
        val diag = HttpCompatibility.classifyHttpForbidden(
            httpCode = 403,
            requestUrl = "https://private.example.com/file.mp4",
            hadRange = true,
            hadCookie = false,
            hadReferer = true,
            hadOrigin = false,
            bodySnippet = "Session cookie required to access this file."
        )
        assertEquals(HttpAccessCategory.MISSING_COOKIES_OR_SESSION, diag.category)
        assertTrue(diag.userMessage.contains("cookies", ignoreCase = true))
    }

    // 6. Incorrect Range request validation
    @Test
    fun scenario06_incorrectRange_rejectedByValidator() {
        val errStart = DownloadTransferRunner.validatePartialContentRange(
            rawHeader = "bytes 10-99/1000",
            expectedStart = 0L,
            maxAllowedEnd = 99L,
            expectedTotalBytes = 1000L,
            bodyContentLength = 90L
        )
        assertNotNull(errStart)
        val errEnd = DownloadTransferRunner.validatePartialContentRange(
            rawHeader = "bytes 0-150/1000",
            expectedStart = 0L,
            maxAllowedEnd = 99L,
            expectedTotalBytes = 1000L,
            bodyContentLength = 151L
        )
        assertNotNull(errEnd)
        val errTotal = DownloadTransferRunner.validatePartialContentRange(
            rawHeader = "bytes 0-99/2000",
            expectedStart = 0L,
            maxAllowedEnd = 99L,
            expectedTotalBytes = 1000L,
            bodyContentLength = 100L
        )
        assertNotNull(errTotal)
    }

    // 7. Invalid Content-Range & Content-Length mismatch
    @Test
    fun scenario07_invalidContentRangeAndLengthMismatch_rejected() {
        assertNotNull(
            DownloadTransferRunner.validatePartialContentRange(null, 0L, 99L, 1000L, 100L)
        )
        assertNotNull(
            DownloadTransferRunner.validatePartialContentRange("bytes */1000", 0L, 99L, 1000L, 100L)
        )
        assertNotNull(
            DownloadTransferRunner.validatePartialContentRange("bytes 50-40/1000", 50L, 99L, 1000L, 10L)
        )
        assertNotNull(
            DownloadTransferRunner.validatePartialContentRange("bytes 0-99/1000", 0L, 99L, 1000L, 80L)
        )
    }

    // 8. Server returning HTTP 200 instead of HTTP 206
    @Test
    fun scenario08_serverReturnsHttp200ForRange_throwsRangeNotSupported() = runBlocking {
        val payload = makePayload(200_000)
        val server = startServer { ex ->
            ex.responseHeaders.add("Content-Length", payload.size.toString())
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), "dl_s8")
        val assembled = File(tempDir, "s8.bin")
        var caught: Throwable? = null
        try {
            engine.downloadMultiPart(
                downloadId = "dl_s8",
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "",
                partsDir = partsDir,
                assembledFile = assembled,
                totalBytes = payload.size.toLong(),
                partsCount = 6,
                bufferBytes = 16 * 1024,
                wifiOnly = false,
                autoRetry = false,
                httpClient = okHttpClient
            )
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue("Expected RangeNotSupportedException, got $caught", caught is RangeNotSupportedException)
    }

    // 9. Server rejecting concurrent requests (returns 403 when >1 active, succeeds sequentially)
    @Test
    fun scenario09_serverRejectsConcurrentRequests_stepsDownAndCompletes() = runBlocking {
        val payload = makePayload(600_000)
        val inFlight = AtomicInteger(0)
        val concurrentRejections = AtomicInteger(0)
        val server = startServer { ex ->
            val current = inFlight.incrementAndGet()
            try {
                Thread.sleep(25L)
                if (current > 1) {
                    concurrentRejections.incrementAndGet()
                    val msg = "Too many concurrent connections".toByteArray()
                    ex.sendResponseHeaders(403, msg.size.toLong())
                    ex.responseBody.use { it.write(msg) }
                } else {
                    val range = parseRangeHeader(ex.requestHeaders.getFirst("Range"), payload.size)
                        ?: (0 to payload.size - 1)
                    sendRangeSlice(ex, payload, range.first, range.second, etag = "\"s9-etag\"")
                }
            } finally {
                inFlight.decrementAndGet()
            }
        }
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), "dl_s9")
        val assembled = File(tempDir, "s9.bin")
        engine.downloadMultiPart(
            downloadId = "dl_s9",
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "\"s9-etag\"",
            partsDir = partsDir,
            assembledFile = assembled,
            totalBytes = payload.size.toLong(),
            partsCount = 6,
            bufferBytes = 16 * 1024,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )
        assertTrue("Expected at least one concurrent rejection to exercise step-down", concurrentRejections.get() > 0)
        assertTrue(assembled.exists())
        assertArrayEquals(payload, assembled.readBytes())
    }

    // 10 & 12. Server does not support multipart -> automatic fallback to single-stream download
    @Test
    fun scenario10_and_12_multipartRejectedWith403_fallsBackAutomaticallyToSingleStream() = runBlocking {
        val payload = makePayload(180_000)
        val singleStreamHits = AtomicInteger(0)
        val server = startServer { ex ->
            if (ex.requestMethod.equals("HEAD", true)) {
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
            } else if (ex.requestHeaders.getFirst("Range") != null) {
                val msg = "Range requests are not allowed".toByteArray()
                ex.sendResponseHeaders(403, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
            } else {
                singleStreamHits.incrementAndGet()
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        val id = "dl_s10_fallback"
        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "s10_fallback.bin",
                url = serverUrl(server),
                saveFolder = tempDir.absolutePath,
                mimeType = "application/octet-stream",
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 6,
                status = DownloadStatus.PAUSED
            )
        )
        engine.resumeDownload(id)
        waitUntil {
            val status = dao.getById(id)?.status
            status == DownloadStatus.FINISHED || status == DownloadStatus.ERROR
        }
        val finished = dao.getById(id)!!
        assertEquals("Expected FINISHED via single-stream fallback, error=${finished.errorMessage}", DownloadStatus.FINISHED, finished.status)
        assertTrue("Expected single-stream GET request", singleStreamHits.get() > 0)
        assertArrayEquals(payload, readSavedBytes(finished))
    }

    // 11. Transient 503 on Part 4 retries ONLY Part 4 with backoff and completes
    @Test
    fun scenario11_transient503OnPart4_retriesOnlyPart4AndCompletes() = runBlocking {
        val payload = makePayload(600_000)
        val id = "dl_s11"
        val chunks = DownloadPartStore.createInitialChunks(id, payload.size.toLong(), 6)
        val part4Start = chunks[3].startByte
        val part4Hits = AtomicInteger(0)
        val part1Hits = AtomicInteger(0)
        val server = startServer { ex ->
            val range = parseRangeHeader(ex.requestHeaders.getFirst("Range"), payload.size)
                ?: (0 to payload.size - 1)
            if (range.first.toLong() == 0L) part1Hits.incrementAndGet()
            if (range.first.toLong() == part4Start && part4Hits.incrementAndGet() == 1) {
                ex.responseHeaders.add("Retry-After", "0")
                val msg = "Temporarily busy".toByteArray()
                ex.sendResponseHeaders(503, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
            } else {
                sendRangeSlice(ex, payload, range.first, range.second, etag = "\"s11-etag\"")
            }
        }
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id)
        val assembled = File(tempDir, "s11.bin")
        engine.downloadMultiPart(
            downloadId = id,
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "\"s11-etag\"",
            partsDir = partsDir,
            assembledFile = assembled,
            totalBytes = payload.size.toLong(),
            partsCount = 6,
            bufferBytes = 16 * 1024,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )
        assertEquals(2, part4Hits.get())
        assertEquals(1, part1Hits.get())
        assertArrayEquals(payload, assembled.readBytes())
    }

    // 13. Expired signed URL fails fast with EXPIRED_SIGNED_URL and no redundant retries
    @Test
    fun scenario13_expiredSignedUrl_classifiedAndFailsFastWithoutRetrying() = runBlocking {
        val payload = makePayload(200_000)
        val hits = AtomicInteger(0)
        val server = startServer { ex ->
            hits.incrementAndGet()
            val msg = "Request has expired".toByteArray()
            ex.sendResponseHeaders(403, msg.size.toLong())
            ex.responseBody.use { it.write(msg) }
        }
        val id = "dl_s13"
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id)
        val assembled = File(tempDir, "s13.bin")
        var caught: DownloadHttpException? = null
        try {
            engine.downloadMultiPart(
                downloadId = id,
                url = serverUrl(server, "Expires=1600000000&Signature=secret"),
                headers = emptyMap(),
                etag = "",
                partsDir = partsDir,
                assembledFile = assembled,
                totalBytes = payload.size.toLong(),
                partsCount = 1,
                bufferBytes = 16 * 1024,
                wifiOnly = false,
                autoRetry = true,
                httpClient = okHttpClient
            )
            fail("Expected DownloadHttpException for expired signed URL")
        } catch (he: DownloadHttpException) {
            caught = he
        }
        assertNotNull(caught)
        assertEquals(403, caught!!.httpCode)
        assertEquals(HttpAccessCategory.EXPIRED_SIGNED_URL, caught.accessCategory)
        assertEquals("Expired signed URL must not loop retries", 1, hits.get())
    }

    // 14. Resource changing during resume (ETag mismatch)
    @Test
    fun scenario14_resourceChangesDuringResume_etagMismatchRejected() = runBlocking {
        val payload = makePayload(300_000)
        val server = startServer { ex ->
            val range = parseRangeHeader(ex.requestHeaders.getFirst("Range"), payload.size)
                ?: (0 to payload.size - 1)
            sendRangeSlice(ex, payload, range.first, range.second, etag = "\"version-2\"")
        }
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), "dl_s14")
        val assembled = File(tempDir, "s14.bin")
        var caught: Throwable? = null
        try {
            engine.downloadMultiPart(
                downloadId = "dl_s14",
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "\"version-1\"",
                partsDir = partsDir,
                assembledFile = assembled,
                totalBytes = payload.size.toLong(),
                partsCount = 4,
                bufferBytes = 16 * 1024,
                wifiOnly = false,
                autoRetry = true,
                httpClient = okHttpClient
            )
            fail("Expected ETag mismatch rejection")
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue("Expected ETag mismatch error, got ${caught?.message}", caught?.message.orEmpty().contains("ETag mismatch", ignoreCase = true))
        assertFalse(assembled.exists())
    }

    // 15. Missing final part blocks assembly and preserves valid parts
    @Test
    fun scenario15_missingFinalPart_refusesAssemblyAndPreservesParts() {
        val payload = makePayload(60_000)
        val id = "dl_s15"
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id).apply { mkdirs() }
        val chunks = DownloadPartStore.createInitialChunks(id, payload.size.toLong(), 6)
        val checksums = mutableMapOf<Int, String>()
        for (i in 0 until 5) {
            val f = DownloadPartStore.partFileInDir(partsDir, i)
            f.writeBytes(payload.copyOfRange(chunks[i].startByte.toInt(), chunks[i].endByte.toInt() + 1))
            checksums[i] = DownloadPartStore.computeFileSha256(f)
        }
        val marked = chunks.mapIndexed { idx, c -> c.copy(currentByte = c.endByte + 1L, completed = idx < 5) }
        val inspection = DownloadPartStore.inspectPartsForAssembly(partsDir, marked, payload.size.toLong(), checksums)
        assertFalse(inspection.isReady)
        assertEquals(5, inspection.validParts)
        assertTrue(inspection.affectedPartIndexes.contains(5))
        val assembled = File(tempDir, "s15.bin")
        assertFalse(DownloadPartStore.assemblePartsToFile(partsDir, marked, payload.size.toLong(), assembled, checksums))
        assertFalse(assembled.exists())
        assertTrue(DownloadPartStore.partFileInDir(partsDir, 0).exists())
    }

    // 16 & 18. Recovery downloads ONLY missing Part 4 and assembles without re-downloading valid parts
    @Test
    fun scenario16_and_18_recoveryDownloadsOnlyMissingPartWithoutRedownloadingValidParts() = runBlocking {
        val payload = makePayload(600_000)
        val id = "dl_s16"
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id).apply { mkdirs() }
        val chunks = DownloadPartStore.createInitialChunks(id, payload.size.toLong(), 6)
        val checksums = mutableMapOf<Int, String>()
        val preseeded = chunks.mapIndexed { idx, c ->
            if (idx != 3) {
                val f = DownloadPartStore.partFileInDir(partsDir, idx)
                f.writeBytes(payload.copyOfRange(c.startByte.toInt(), c.endByte.toInt() + 1))
                checksums[idx] = DownloadPartStore.computeFileSha256(f)
                c.copy(currentByte = c.endByte + 1L, completed = true)
            } else {
                c.copy(currentByte = c.startByte, completed = false)
            }
        }
        dao.upsertChunks(preseeded)
        DownloadPartStore.saveManifest(partsDir, id, payload.size.toLong(), preseeded, checksums)

        val requestedRanges = Collections.synchronizedList(mutableListOf<Long>())
        val server = startServer { ex ->
            val range = parseRangeHeader(ex.requestHeaders.getFirst("Range"), payload.size)
                ?: (0 to payload.size - 1)
            requestedRanges.add(range.first.toLong())
            sendRangeSlice(ex, payload, range.first, range.second, etag = "\"s16-etag\"")
        }
        val assembled = File(tempDir, "s16.bin")
        engine.downloadMultiPart(
            downloadId = id,
            url = serverUrl(server),
            headers = emptyMap(),
            etag = "\"s16-etag\"",
            partsDir = partsDir,
            assembledFile = assembled,
            totalBytes = payload.size.toLong(),
            partsCount = 6,
            bufferBytes = 16 * 1024,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )
        assertEquals("Only missing Part 4 should be requested", listOf(chunks[3].startByte), requestedRanges)
        assertTrue(assembled.exists())
        assertArrayEquals(payload, assembled.readBytes())
    }

    // 17. Application interruption during assembly recovers with zero HTTP requests
    @Test
    fun scenario17_interruptedAssembly_recoversWithZeroHttpRequests() = runBlocking {
        val payload = makePayload(240_000)
        val id = "dl_s17"
        val httpHits = AtomicInteger(0)
        val server = startServer { ex ->
            httpHits.incrementAndGet()
            val msg = "Expired link".toByteArray()
            ex.sendResponseHeaders(403, msg.size.toLong())
            ex.responseBody.use { it.write(msg) }
        }
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id).apply { mkdirs() }
        val chunks = DownloadPartStore.createInitialChunks(id, payload.size.toLong(), 6)
        val checksums = mutableMapOf<Int, String>()
        val completed = chunks.mapIndexed { idx, c ->
            val f = DownloadPartStore.partFileInDir(partsDir, idx)
            f.writeBytes(payload.copyOfRange(c.startByte.toInt(), c.endByte.toInt() + 1))
            checksums[idx] = DownloadPartStore.computeFileSha256(f)
            c.copy(currentByte = c.endByte + 1L, completed = true)
        }
        dao.upsertChunks(completed)
        DownloadPartStore.saveManifest(partsDir, id, payload.size.toLong(), completed, checksums)
        // Simulate interrupted previous assembly temp file
        File(activeDir(), "$id.part.assembling").writeBytes(payload.copyOfRange(0, 1024))

        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "s17_recovered.bin",
                url = serverUrl(server, "Expires=1600000000"),
                saveFolder = tempDir.absolutePath,
                mimeType = "application/octet-stream",
                totalBytes = payload.size.toLong(),
                downloadedBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 6,
                status = DownloadStatus.ERROR,
                errorMessage = "Interrupted during assembly"
            )
        )
        engine.resumeDownload(id)
        waitUntil {
            val status = dao.getById(id)?.status
            status == DownloadStatus.FINISHED || (status == DownloadStatus.ERROR && dao.getById(id)?.errorMessage != "Interrupted during assembly")
        }
        val item = dao.getById(id)!!
        assertEquals("Expected FINISHED via local recovery, error=${item.errorMessage}", DownloadStatus.FINISHED, item.status)
        assertEquals("Zero HTTP requests should be made during assembly recovery", 0, httpHits.get())
        assertArrayEquals(payload, readSavedBytes(item))
    }

    // Extra verification: Origin stripped automatically on non-expired HTTP 403 in multipart
    @Test
    fun originHeaderRejectedWith403_retriesPartWithoutOriginAndSucceeds() = runBlocking {
        val payload = makePayload(200_000)
        val originRejected = AtomicBoolean(false)
        val server = startServer { ex ->
            if (ex.requestHeaders.getFirst("Origin") != null) {
                originRejected.set(true)
                val msg = "Forbidden cross-origin header".toByteArray()
                ex.sendResponseHeaders(403, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
            } else {
                val range = parseRangeHeader(ex.requestHeaders.getFirst("Range"), payload.size)
                    ?: (0 to payload.size - 1)
                sendRangeSlice(ex, payload, range.first, range.second, etag = "\"origin-ok\"")
            }
        }
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), "dl_origin")
        val assembled = File(tempDir, "origin.bin")
        engine.downloadMultiPart(
            downloadId = "dl_origin",
            url = serverUrl(server),
            headers = mapOf("Origin" to "https://site.example.com"),
            etag = "\"origin-ok\"",
            partsDir = partsDir,
            assembledFile = assembled,
            totalBytes = payload.size.toLong(),
            partsCount = 4,
            bufferBytes = 16 * 1024,
            wifiOnly = false,
            autoRetry = true,
            httpClient = okHttpClient
        )
        assertTrue(originRejected.get())
        assertArrayEquals(payload, assembled.readBytes())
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
