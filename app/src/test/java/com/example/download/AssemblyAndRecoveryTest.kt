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
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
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
class AssemblyAndRecoveryTest {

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
        tempDir = Files.createTempDirectory("udm_assembly_test").toFile()
        runBlocking {
            settingsRepo.update {
                it.copy(
                    maxConcurrentDownloads = 2,
                    partsCount = 4,
                    chunksPerPart = 4,
                    maxHttpRequests = 8,
                    maxHttpRequestsPerHost = 4,
                    autoRetry = false,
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

    private fun makePayload(size: Int, seed: Int = 29): ByteArray =
        ByteArray(size) { i -> ((i * seed + (i ushr 6)) and 0xFF).toByte() }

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

    private fun serverUrl(server: HttpServer): String =
        "http://127.0.0.1:${server.address.port}/file"

    private suspend fun waitUntil(timeoutMs: Long = 10_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(25L)
            }
        }
    }

    private fun writeCompleteParts(
        downloadId: String,
        partsDir: File,
        payload: ByteArray,
        partsCount: Int,
        includeChecksums: Boolean = true
    ): Pair<List<DownloadChunkEntity>, Map<Int, String>> {
        partsDir.mkdirs()
        val chunks = DownloadPartStore.createInitialChunks(downloadId, payload.size.toLong(), partsCount)
        val checksums = mutableMapOf<Int, String>()
        val completed = chunks.map { c ->
            val slice = payload.copyOfRange(c.startByte.toInt(), c.endByte.toInt() + 1)
            val f = DownloadPartStore.partFileInDir(partsDir, c.chunkIndex)
            f.writeBytes(slice)
            if (includeChecksums) {
                checksums[c.chunkIndex] = DownloadPartStore.computeFileSha256(f)
            }
            c.copy(currentByte = c.endByte + 1L, completed = true)
        }
        assertTrue(DownloadPartStore.saveManifest(partsDir, downloadId, payload.size.toLong(), completed, checksums))
        return completed to checksums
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

    // 1. All parts downloaded successfully
    @Test
    fun scenario01_allPartsDownloadedSuccessfully_assemblesExactBytes() {
        val payload = makePayload(256 * 1024, seed = 11)
        val partsDir = File(tempDir, "parts_01")
        val outFile = File(tempDir, "assembled_01.bin")
        val (chunks, checksums) = writeCompleteParts("s01", partsDir, payload, partsCount = 4)

        val inspection = DownloadPartStore.inspectPartsForAssembly(partsDir, chunks, payload.size.toLong(), checksums)
        assertTrue(inspection.isReady)
        assertEquals(4, inspection.validParts)
        assertEquals(4, inspection.totalParts)
        assertTrue(inspection.issues.isEmpty())

        val ok = DownloadPartStore.assemblePartsToFile(partsDir, chunks, payload.size.toLong(), outFile, checksums)
        assertTrue(ok)
        assertEquals(payload.size.toLong(), outFile.length())
        assertArrayEquals(payload, outFile.readBytes())
    }

    // 2. Final part missing
    @Test
    fun scenario02_finalPartMissing_refusesAssemblyAndPreservesValidParts() {
        val payload = makePayload(256 * 1024, seed = 13)
        val partsDir = File(tempDir, "parts_02")
        val outFile = File(tempDir, "assembled_02.bin")
        val (chunks, checksums) = writeCompleteParts("s02", partsDir, payload, partsCount = 4)

        val lastPart = DownloadPartStore.partFileInDir(partsDir, 3)
        assertTrue(lastPart.delete())

        val inspection = DownloadPartStore.inspectPartsForAssembly(partsDir, chunks, payload.size.toLong(), checksums)
        assertFalse(inspection.isReady)
        assertEquals(3, inspection.validParts)
        assertTrue(inspection.issues.any { it.type == DownloadPartStore.PartIssueType.MISSING_FILE && it.chunkIndex == 3 })

        assertFalse(DownloadPartStore.assemblePartsToFile(partsDir, chunks, payload.size.toLong(), outFile, checksums))
        assertFalse(outFile.exists())
        // Valid parts 0..2 must remain intact.
        for (idx in 0..2) {
            assertTrue(DownloadPartStore.partFileInDir(partsDir, idx).exists())
        }
    }

    // 3. Final part incomplete
    @Test
    fun scenario03_finalPartIncomplete_refusesAssemblyAndPreservesValidParts() {
        val payload = makePayload(256 * 1024, seed = 17)
        val partsDir = File(tempDir, "parts_03")
        val outFile = File(tempDir, "assembled_03.bin")
        val (chunks, checksums) = writeCompleteParts("s03", partsDir, payload, partsCount = 4)

        val lastFile = DownloadPartStore.partFileInDir(partsDir, 3)
        val truncated = lastFile.readBytes().copyOf(lastFile.length().toInt() - 1024)
        lastFile.writeBytes(truncated)

        val inspection = DownloadPartStore.inspectPartsForAssembly(partsDir, chunks, payload.size.toLong(), checksums)
        assertFalse(inspection.isReady)
        assertEquals(3, inspection.validParts)
        assertTrue(inspection.issues.any { it.type == DownloadPartStore.PartIssueType.INCOMPLETE_FILE && it.chunkIndex == 3 })
        assertFalse(DownloadPartStore.assemblePartsToFile(partsDir, chunks, payload.size.toLong(), outFile, checksums))
        assertFalse(outFile.exists())
        for (idx in 0..2) {
            assertEquals(DownloadPartStore.expectedLength(chunks[idx]), DownloadPartStore.partFileInDir(partsDir, idx).length())
        }
    }

    // 4. Duplicate part index
    @Test
    fun scenario04_duplicatePartIndex_refusesAssembly() {
        val payload = makePayload(128 * 1024, seed = 19)
        val partsDir = File(tempDir, "parts_04")
        val outFile = File(tempDir, "assembled_04.bin")
        val (chunks, checksums) = writeCompleteParts("s04", partsDir, payload, partsCount = 3)

        val dupChunks = listOf(chunks[0], chunks[1], chunks[2].copy(chunkIndex = 1))
        val inspection = DownloadPartStore.inspectPartsForAssembly(partsDir, dupChunks, payload.size.toLong(), checksums)
        assertFalse(inspection.isReady)
        assertTrue(inspection.issues.any { it.type == DownloadPartStore.PartIssueType.DUPLICATE_INDEX && it.chunkIndex == 1 })
        assertFalse(DownloadPartStore.assemblePartsToFile(partsDir, dupChunks, payload.size.toLong(), outFile, checksums))
        assertFalse(outFile.exists())
    }

    // 5. Incorrect part length (oversized)
    @Test
    fun scenario05_incorrectOversizedPartLength_refusesAssembly() {
        val payload = makePayload(128 * 1024, seed = 23)
        val partsDir = File(tempDir, "parts_05")
        val outFile = File(tempDir, "assembled_05.bin")
        val (chunks, checksums) = writeCompleteParts("s05", partsDir, payload, partsCount = 4)

        val part2 = DownloadPartStore.partFileInDir(partsDir, 2)
        part2.appendBytes(ByteArray(512) { 0x7F })

        val inspection = DownloadPartStore.inspectPartsForAssembly(partsDir, chunks, payload.size.toLong(), checksums)
        assertFalse(inspection.isReady)
        assertTrue(inspection.issues.any { it.type == DownloadPartStore.PartIssueType.OVERSIZED_FILE && it.chunkIndex == 2 })
        assertFalse(DownloadPartStore.assemblePartsToFile(partsDir, chunks, payload.size.toLong(), outFile, checksums))
        assertFalse(outFile.exists())
    }

    // 6. Corrupted part (SHA-256 mismatch)
    @Test
    fun scenario06_corruptedPartChecksumMismatch_resetsOnlyCorruptPart() {
        val payload = makePayload(256 * 1024, seed = 31)
        val partsDir = File(tempDir, "parts_06")
        val outFile = File(tempDir, "assembled_06.bin")
        val (chunks, checksums) = writeCompleteParts("s06", partsDir, payload, partsCount = 4, includeChecksums = true)

        val part1 = DownloadPartStore.partFileInDir(partsDir, 1)
        val bytes = part1.readBytes()
        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
        part1.writeBytes(bytes)

        val inspection = DownloadPartStore.inspectPartsForAssembly(partsDir, chunks, payload.size.toLong(), checksums)
        assertFalse(inspection.isReady)
        assertEquals(3, inspection.validParts)
        assertTrue(inspection.issues.any { it.type == DownloadPartStore.PartIssueType.CHECKSUM_MISMATCH && it.chunkIndex == 1 })
        assertFalse(DownloadPartStore.assemblePartsToFile(partsDir, chunks, payload.size.toLong(), outFile, checksums))

        val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, chunks, checksums)
        assertTrue(reconciled.first { it.chunkIndex == 0 }.completed)
        assertFalse(reconciled.first { it.chunkIndex == 1 }.completed)
        assertEquals(reconciled.first { it.chunkIndex == 1 }.startByte, reconciled.first { it.chunkIndex == 1 }.currentByte)
        assertTrue(reconciled.first { it.chunkIndex == 2 }.completed)
        assertTrue(reconciled.first { it.chunkIndex == 3 }.completed)
    }

    // 7. Assembly interrupted (cancellation)
    @Test
    fun scenario07_assemblyInterrupted_cleansTempAndPreservesAllValidParts() {
        val payload = makePayload(512 * 1024, seed = 37)
        val partsDir = File(tempDir, "parts_07")
        val outFile = File(tempDir, "assembled_07.bin")
        val (chunks, checksums) = writeCompleteParts("s07", partsDir, payload, partsCount = 4)

        val cancelled = AtomicBoolean(false)
        val ok = DownloadPartStore.assemblePartsToFile(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = outFile,
            checksums = checksums,
            onProgress = { written, _ ->
                if (written > 0L) cancelled.set(true)
            },
            isCancelled = { cancelled.get() }
        )
        assertFalse(ok)
        assertFalse(outFile.exists())
        assertFalse(File(tempDir, "assembled_07.bin.assembling").exists())
        for (idx in 0..3) {
            assertTrue(DownloadPartStore.partFileInDir(partsDir, idx).exists())
        }
    }

    // 8. Application process interrupted during assembly (stale .assembling temp file + intact parts/)
    @Test
    fun scenario08_processInterruptedDuringAssembly_recoversWithoutHttpRequests() = runBlocking {
        val httpHits = AtomicInteger(0)
        val server = startServer { ex ->
            httpHits.incrementAndGet()
            ex.sendResponseHeaders(500, -1)
            ex.close()
        }

        val id = "s08_stale_assembling"
        val payload = makePayload(256 * 1024, seed = 41)
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id)
        val staleTemp = File(activeDir(), "$id.part.assembling")
        val (chunks, _) = writeCompleteParts(id, partsDir, payload, partsCount = 4)
        staleTemp.writeBytes(ByteArray(12345) { 0x55 })

        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "s08_video.bin",
                url = serverUrl(server),
                saveFolder = File(tempDir, "out_08").apply { mkdirs() }.absolutePath,
                totalBytes = payload.size.toLong(),
                downloadedBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 4,
                status = DownloadStatus.MUXING,
                errorMessage = "Assembling parts"
            )
        )
        dao.upsertChunks(chunks)

        // Simulate restart: status reset to PAUSED by recovery, then resumed.
        dao.updateStatus(id, DownloadStatus.PAUSED, "")
        engine.resumeDownload(id)

        waitUntil {
            val st = dao.getById(id)?.status
            st == DownloadStatus.FINISHED || st == DownloadStatus.ERROR
        }

        val finalItem = dao.getById(id)!!
        assertEquals("Expected FINISHED, got ${finalItem.status}: ${finalItem.errorMessage}", DownloadStatus.FINISHED, finalItem.status)
        assertEquals(0, httpHits.get())
        assertFalse(staleTemp.exists())
        assertArrayEquals(payload, readSavedBytes(finalItem))
    }

    // 9. Assembly retry without downloading parts again
    @Test
    fun scenario09_assemblyRetryAfterFailure_completesWithoutRedownloadingParts() = runBlocking {
        val httpHits = AtomicInteger(0)
        val server = startServer { ex ->
            httpHits.incrementAndGet()
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }

        val id = "s09_retry_assembly"
        val payload = makePayload(256 * 1024, seed = 43)
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id)
        val (chunks, checksums) = writeCompleteParts(id, partsDir, payload, partsCount = 4)

        // Corrupt last part checksum check in a manual pass to simulate failed assembly, then fix it.
        val outFile = File(tempDir, "manual_09.bin")
        val badChecksums = checksums.toMutableMap().apply { put(3, "0".repeat(64)) }
        assertFalse(DownloadPartStore.assemblePartsToFile(partsDir, chunks, payload.size.toLong(), outFile, badChecksums))
        assertFalse(outFile.exists())

        // Retry via engine with valid parts on disk & server returning HTTP 403 — zero network requests.
        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "s09_retry.bin",
                url = serverUrl(server),
                saveFolder = File(tempDir, "out_09").apply { mkdirs() }.absolutePath,
                totalBytes = payload.size.toLong(),
                downloadedBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 4,
                status = DownloadStatus.ERROR,
                errorMessage = "Local assembly failed"
            )
        )
        dao.upsertChunks(chunks)
        engine.resumeDownload(id)

        waitUntil {
            val st = dao.getById(id)?.status
            st == DownloadStatus.FINISHED || st == DownloadStatus.ERROR && dao.getById(id)?.errorMessage != "Local assembly failed"
        }
        val finalItem = dao.getById(id)!!
        assertEquals(DownloadStatus.FINISHED, finalItem.status)
        assertEquals(0, httpHits.get())
        assertArrayEquals(payload, readSavedBytes(finalItem))
    }

    // 10. HTTP 403 on the last segment
    @Test
    fun scenario10_http403OnLastSegment_reportsHttpExceptionAndPreservesCompletedParts() = runBlocking {
        val payload = makePayload(1024 * 1024, seed = 47) // 1 MB, 4 parts of 256 KB
        val lastChunkStart = 768L * 1024L
        val server = startServer { ex ->
            val range = ex.requestHeaders.getFirst("Range").orEmpty()
            val start = range.removePrefix("bytes=").substringBefore('-').toLongOrNull() ?: 0L
            if (start >= lastChunkStart) {
                ex.sendResponseHeaders(403, -1)
                ex.close()
                return@startServer
            }
            val spec = range.removePrefix("bytes=").trim()
            val end = spec.substringAfter('-').toLongOrNull() ?: (payload.size - 1).toLong()
            val len = (end - start + 1).toInt()
            ex.responseHeaders.set("Accept-Ranges", "bytes")
            ex.responseHeaders.set("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, len.toLong())
            ex.responseBody.use { os ->
                os.write(payload, start.toInt(), len)
                os.flush()
            }
        }

        val id = "s10_403_last"
        val partsDir = File(tempDir, "parts_10/$id")
        val outFile = File(tempDir, "s10_out.bin")
        partsDir.mkdirs()
        val initialChunks = DownloadPartStore.createInitialChunks(id, payload.size.toLong(), 4)
        val seededChunks = initialChunks.map { c ->
            if (c.chunkIndex < 3) {
                val slice = payload.copyOfRange(c.startByte.toInt(), c.endByte.toInt() + 1)
                DownloadPartStore.partFileInDir(partsDir, c.chunkIndex).writeBytes(slice)
                c.copy(currentByte = c.endByte + 1L, completed = true)
            } else {
                c
            }
        }
        assertTrue(DownloadPartStore.saveManifest(partsDir, id, payload.size.toLong(), seededChunks))
        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "s10_out.bin",
                url = serverUrl(server),
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 4,
                status = DownloadStatus.DOWNLOADING
            )
        )
        dao.upsertChunks(seededChunks)

        var caught: Throwable? = null
        try {
            engine.downloadMultiPart(
                downloadId = id,
                url = serverUrl(server),
                headers = emptyMap(),
                etag = "",
                lastModified = "",
                partsDir = partsDir,
                assembledFile = outFile,
                totalBytes = payload.size.toLong(),
                partsCount = 4,
                bufferBytes = 32768,
                wifiOnly = false,
                autoRetry = false,
                httpClient = okHttpClient
            )
            fail("Expected DownloadHttpException for HTTP 403 on last segment")
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue("Expected DownloadHttpException, got ${caught?.javaClass?.name}: ${caught?.message}", caught is DownloadHttpException)
        val httpErr = caught as DownloadHttpException
        assertEquals(403, httpErr.httpCode)
        assertEquals(3, httpErr.partIndex)
        assertTrue(httpErr.message.orEmpty().contains("Part 4/4", ignoreCase = true))
        assertTrue(httpErr.message.orEmpty().contains("3/4 parts complete", ignoreCase = true))
        assertFalse("Assembled file must not exist on 403", outFile.exists())
        assertEquals(DownloadStatus.DOWNLOADING, dao.getById(id)?.status)
        // Parts 0..2 must be preserved on disk.
        val chunks = dao.getChunks(id)
        for (idx in 0..2) {
            val f = DownloadPartStore.partFileInDir(partsDir, idx)
            assertTrue("Expected part $idx preserved", f.exists())
            assertEquals(DownloadPartStore.expectedLength(chunks.first { it.chunkIndex == idx }), f.length())
        }
    }

    // 11. HTTP 403 not propagated into assembly when all parts are already complete + offline assembly error separation
    @Test
    fun scenario11_http403NeverPropagatedWhenPartsComplete_andAssemblyErrorSeparateFromOffline() = runBlocking {
        val httpHits = AtomicInteger(0)
        val server = startServer { ex ->
            httpHits.incrementAndGet()
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }

        val id = "s11_no_403_propagation"
        val payload = makePayload(256 * 1024, seed = 53)
        val partsDir = DownloadPartStore.partsDirFor(activeDir(), id)
        val (chunks, _) = writeCompleteParts(id, partsDir, payload, partsCount = 4)

        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "s11_complete.bin",
                url = serverUrl(server),
                saveFolder = File(tempDir, "out_11").apply { mkdirs() }.absolutePath,
                totalBytes = payload.size.toLong(),
                downloadedBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 4,
                status = DownloadStatus.ERROR,
                errorMessage = "Link expired (HTTP 403)."
            )
        )
        dao.upsertChunks(chunks)

        // Even while server always returns HTTP 403, resuming with all valid parts finishes with 0 HTTP requests.
        engine.resumeDownload(id)
        waitUntil {
            val st = dao.getById(id)?.status
            st == DownloadStatus.FINISHED || (st == DownloadStatus.ERROR && dao.getById(id)?.errorMessage != "Link expired (HTTP 403).")
        }
        val finished = dao.getById(id)!!
        assertEquals(DownloadStatus.FINISHED, finished.status)
        assertEquals(0, httpHits.get())
        assertFalse(finished.errorMessage.contains("403"))
        assertArrayEquals(payload, readSavedBytes(finished))

        // Verify DownloadAssemblyException is NOT misreported as "No internet — paused" when offline.
        setNetworkConnected(false)
        val badId = "s11_bad_assembly_offline"
        val badPart = File(activeDir(), "$badId.part")
        badPart.writeBytes("<html>403 Forbidden</html>".toByteArray())
        dao.upsert(
            DownloadEntity(
                id = badId,
                fileName = "video.mp4",
                url = serverUrl(server),
                saveFolder = File(tempDir, "out_11b").apply { mkdirs() }.absolutePath,
                totalBytes = badPart.length(),
                downloadedBytes = badPart.length(),
                status = DownloadStatus.PAUSED
            )
        )
        engine.resumeDownload(badId)
        waitUntil {
            val st = dao.getById(badId)?.status
            st == DownloadStatus.ERROR || st == DownloadStatus.FINISHED
        }
        val badItem = dao.getById(badId)!!
        assertEquals(DownloadStatus.ERROR, badItem.status)
        assertFalse(badItem.errorMessage.contains("No internet", ignoreCase = true))
        assertFalse(badItem.errorMessage.contains("HTTP 403", ignoreCase = true))
    }

    // 12. Successful assembly without any additional network request (Fast-Path 1 & Fast-Path 2)
    @Test
    fun scenario12_fastPathsAssembleAndFinalizeWithZeroNetworkRequests() = runBlocking {
        val httpHits = AtomicInteger(0)
        val server = startServer { ex ->
            httpHits.incrementAndGet()
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }

        // Fast-Path 1: pre-assembled $id.part matching exact totalBytes
        val id1 = "s12_fastpath1"
        val payload1 = makePayload(128 * 1024, seed = 59)
        File(activeDir(), "$id1.part").writeBytes(payload1)
        dao.upsert(
            DownloadEntity(
                id = id1,
                fileName = "s12_fp1.bin",
                url = serverUrl(server),
                saveFolder = File(tempDir, "out_12a").apply { mkdirs() }.absolutePath,
                totalBytes = payload1.size.toLong(),
                downloadedBytes = payload1.size.toLong(),
                status = DownloadStatus.PAUSED
            )
        )
        engine.resumeDownload(id1)
        waitUntil {
            val st = dao.getById(id1)?.status
            st == DownloadStatus.FINISHED || st == DownloadStatus.ERROR
        }
        val item1 = dao.getById(id1)!!
        assertEquals("FP1 failed: ${item1.errorMessage}", DownloadStatus.FINISHED, item1.status)
        assertArrayEquals(payload1, readSavedBytes(item1))

        // Fast-Path 2: pre-completed parts/<id>/ with parts.json manifest even when DB chunks are empty
        val id2 = "s12_fastpath2"
        val payload2 = makePayload(256 * 1024, seed = 61)
        val partsDir2 = DownloadPartStore.partsDirFor(activeDir(), id2)
        writeCompleteParts(id2, partsDir2, payload2, partsCount = 4)
        dao.upsert(
            DownloadEntity(
                id = id2,
                fileName = "s12_fp2.bin",
                url = serverUrl(server),
                saveFolder = File(tempDir, "out_12b").apply { mkdirs() }.absolutePath,
                totalBytes = payload2.size.toLong(),
                downloadedBytes = payload2.size.toLong(),
                supportsRange = true,
                partsCount = 4,
                status = DownloadStatus.PAUSED
            )
        )
        // Intentionally do NOT insert chunks into DB to verify parts.json recovery + zero-request assembly.
        engine.resumeDownload(id2)
        waitUntil {
            val st = dao.getById(id2)?.status
            st == DownloadStatus.FINISHED || st == DownloadStatus.ERROR
        }
        val item2 = dao.getById(id2)!!
        assertEquals("FP2 failed: ${item2.errorMessage}", DownloadStatus.FINISHED, item2.status)
        assertArrayEquals(payload2, readSavedBytes(item2))

        assertEquals("Expected ZERO HTTP requests across both fast-paths", 0, httpHits.get())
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
