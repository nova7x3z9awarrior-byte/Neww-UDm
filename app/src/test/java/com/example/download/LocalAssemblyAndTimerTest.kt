package com.example.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.SettingsRepository
import com.example.download.DownloadPartStore.AssemblyErrorType
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.SyncFailedException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalAssemblyAndTimerTest {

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
        tempDir = Files.createTempDirectory("udm_local_asm_test").toFile()
        runBlocking {
            settingsRepo.update {
                it.copy(
                    maxConcurrentDownloads = 2,
                    partsCount = 6,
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
        val network = cm.activeNetwork ?: return
        val caps = ShadowNetworkCapabilities.newInstance()
        if (connected) {
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        }
        shadowOf(cm).setNetworkCapabilities(network, caps)
    }

    private fun activeDir(): File = File(context.filesDir, "udm_active").apply { mkdirs() }

    private fun makePayload(size: Int, seed: Int = 29): ByteArray =
        ByteArray(size) { i -> ((i * seed + (i ushr 4)) and 0xFF).toByte() }

    private fun createPartsFixture(
        downloadId: String,
        payload: ByteArray,
        partCount: Int,
        baseDir: File = tempDir,
        recordChecksums: Boolean = true
    ): Triple<File, List<DownloadChunkEntity>, Map<Int, String>> {
        val partsDir = DownloadPartStore.partsDirFor(baseDir, downloadId).apply { mkdirs() }
        val total = payload.size.toLong()
        val chunkSize = total / partCount
        val chunks = mutableListOf<DownloadChunkEntity>()
        val checksums = mutableMapOf<Int, String>()
        var offset = 0L
        for (i in 0 until partCount) {
            val end = if (i == partCount - 1) total - 1L else (offset + chunkSize - 1L)
            val slice = payload.copyOfRange(offset.toInt(), (end + 1L).toInt())
            val file = DownloadPartStore.partFileInDir(partsDir, i)
            file.writeBytes(slice)
            if (recordChecksums) {
                checksums[i] = DownloadPartStore.computeFileSha256(file)
            }
            chunks.add(
                DownloadChunkEntity(
                    downloadId = downloadId,
                    chunkIndex = i,
                    startByte = offset,
                    endByte = end,
                    currentByte = end + 1L,
                    completed = true
                )
            )
            offset = end + 1L
        }
        DownloadPartStore.saveManifest(partsDir, downloadId, total, chunks, checksums)
        return Triple(partsDir, chunks, checksums)
    }

    private fun startCountingServer(hitCounter: AtomicInteger): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/file.bin") { ex ->
            hitCounter.incrementAndGet()
            val body = "unexpected-network-hit".toByteArray()
            ex.sendResponseHeaders(500, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        servers.add(server)
        return "http://127.0.0.1:${server.address.port}/file.bin"
    }

    private fun readSavedBytes(item: DownloadEntity): ByteArray {
        if (item.localPath.isNotBlank()) {
            val f = File(item.localPath)
            if (f.exists()) return f.readBytes()
        }
        if (item.contentUri.startsWith("content://")) {
            context.contentResolver.openInputStream(Uri.parse(item.contentUri))?.use {
                return it.readBytes()
            }
        }
        throw AssertionError("Saved file not readable for ${item.id} (localPath='${item.localPath}', uri='${item.contentUri}')")
    }

    // ------------------------------------------------------------------
    // 17 Local Assembly Regression Scenarios
    // ------------------------------------------------------------------

    @Test
    fun `01 single-part assembly uses direct move and singular part label`() {
        val payload = makePayload(256 * 1024, seed = 11)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_single", payload, partCount = 1)
        val dest = File(tempDir, "single.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums,
            allowSinglePartMove = true
        )

        assertTrue(result.success)
        assertNull(result.errorType)
        assertTrue(result.usedDirectSinglePartMove)
        assertArrayEquals(payload, dest.readBytes())
        assertEquals("1/1 part", DownloadPartStore.formatPartCountLabel(1, 1))
    }

    @Test
    fun `02 six-part assembly produces exact bytes and records stage timings`() {
        val payload = makePayload(300 * 1024 + 17, seed = 13)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_six", payload, partCount = 6)
        val dest = File(tempDir, "six.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums,
            computeOutputSha256 = true
        )

        assertTrue(result.success)
        assertNull(result.errorType)
        assertFalse(result.usedDirectSinglePartMove)
        assertArrayEquals(payload, dest.readBytes())
        assertEquals(DownloadHelpers.computeSha256(dest), result.outputSha256)
        assertTrue(result.timings.totalMs >= 0L)
        assertEquals("6/6 parts", DownloadPartStore.formatPartCountLabel(6, 6))
    }

    @Test
    fun `03 missing part fails with MISSING_PART and preserves remaining parts`() {
        val payload = makePayload(120 * 1024, seed = 17)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_missing", payload, partCount = 4)
        val missingFile = DownloadPartStore.partFileInDir(partsDir, 2)
        assertTrue(missingFile.delete())
        val dest = File(tempDir, "missing.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums
        )

        assertFalse(result.success)
        assertEquals(AssemblyErrorType.MISSING_PART, result.errorType)
        assertTrue(result.affectedPartIndexes.contains(2))
        assertTrue(DownloadPartStore.partFileInDir(partsDir, 0).exists())
        assertTrue(DownloadPartStore.partFileInDir(partsDir, 1).exists())
        assertTrue(DownloadPartStore.partFileInDir(partsDir, 3).exists())
    }

    @Test
    fun `04 invalid negative chunk index fails with INVALID_PART`() {
        val payload = makePayload(64 * 1024)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_invalid_idx", payload, partCount = 2)
        val badChunks = chunks.mapIndexed { idx, c -> if (idx == 0) c.copy(chunkIndex = -1) else c }
        val dest = File(tempDir, "invalid.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = badChunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums
        )

        assertFalse(result.success)
        assertEquals(AssemblyErrorType.INVALID_PART, result.errorType)
    }

    @Test
    fun `05 duplicate chunk index fails with INVALID_PART`() {
        val payload = makePayload(64 * 1024)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_dup_idx", payload, partCount = 2)
        val dupChunks = listOf(chunks[0], chunks[1].copy(chunkIndex = 0))
        val dest = File(tempDir, "dup.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = dupChunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums
        )

        assertFalse(result.success)
        assertEquals(AssemblyErrorType.INVALID_PART, result.errorType)
    }

    @Test
    fun `06 incorrect byte range gap or overlap fails with INVALID_PART`() {
        val payload = makePayload(64 * 1024)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_bad_range", payload, partCount = 2)
        val gappedChunks = listOf(chunks[0].copy(endByte = chunks[0].endByte - 10L), chunks[1])
        val overlappedChunks = listOf(chunks[0].copy(endByte = chunks[0].endByte + 10L), chunks[1])
        val dest = File(tempDir, "range.bin")

        val gapRes = DownloadPartStore.assemblePartsDetailed(partsDir, gappedChunks, payload.size.toLong(), dest, checksums)
        val ovlRes = DownloadPartStore.assemblePartsDetailed(partsDir, overlappedChunks, payload.size.toLong(), dest, checksums)

        assertFalse(gapRes.success)
        assertEquals(AssemblyErrorType.INVALID_PART, gapRes.errorType)
        assertFalse(ovlRes.success)
        assertEquals(AssemblyErrorType.INVALID_PART, ovlRes.errorType)
    }

    @Test
    fun `07 incorrect part length fails with LENGTH_MISMATCH`() {
        val payload = makePayload(96 * 1024)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_len", payload, partCount = 3)
        val part1 = DownloadPartStore.partFileInDir(partsDir, 1)
        part1.writeBytes(part1.readBytes().copyOf(part1.length().toInt() - 128))
        val dest = File(tempDir, "len.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums
        )

        assertFalse(result.success)
        assertEquals(AssemblyErrorType.LENGTH_MISMATCH, result.errorType)
        assertTrue(result.affectedPartIndexes.contains(1))
    }

    @Test
    fun `08 corrupted manifest returns null without deleting valid parts`() {
        val payload = makePayload(64 * 1024)
        val (partsDir, chunks, _) = createPartsFixture("asm_corrupt_manifest", payload, partCount = 2)
        val manifest = File(partsDir, "parts.json")
        manifest.writeText("{corrupted-json!!!")

        val loaded = DownloadPartStore.loadManifestWithChecksums(partsDir, "asm_corrupt_manifest", payload.size.toLong())

        assertNull(loaded)
        assertTrue(DownloadPartStore.partFileInDir(partsDir, 0).exists())
        assertTrue(DownloadPartStore.partFileInDir(partsDir, 1).exists())
        // Parts remain fully valid and assemblable using DB chunks
        val dest = File(tempDir, "recovered_from_db.bin")
        val assembled = DownloadPartStore.assemblePartsDetailed(partsDir, chunks, payload.size.toLong(), dest)
        assertTrue(assembled.success)
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `09 checksum mismatch fails with CHECKSUM_MISMATCH and preserves parts`() {
        val payload = makePayload(128 * 1024, seed = 23)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_sha", payload, partCount = 4)
        val part2 = DownloadPartStore.partFileInDir(partsDir, 2)
        val bytes = part2.readBytes()
        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
        part2.writeBytes(bytes)
        val dest = File(tempDir, "sha.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums
        )

        assertFalse(result.success)
        assertEquals(AssemblyErrorType.CHECKSUM_MISMATCH, result.errorType)
        assertTrue(result.affectedPartIndexes.contains(2))
        assertTrue(part2.exists())
        assertTrue(DownloadPartStore.partFileInDir(partsDir, 0).exists())
    }

    @Test
    fun `10 large multi-MB streaming assembly completes accurately with monotonic stages`() {
        val size = 12 * 1024 * 1024 // 12 MB streaming test fixture
        val payload = makePayload(size, seed = 7)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_large", payload, partCount = 6)
        val dest = File(tempDir, "large.bin")
        val stagesSeen = mutableListOf<TransferStage>()
        var lastWritten = -1L

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = size.toLong(),
            destinationFile = dest,
            checksums = checksums,
            computeOutputSha256 = true,
            skipPreValidationChecksums = false,
            onStage = { stage, _ -> stagesSeen.add(stage) },
            onProgress = { written, total ->
                assertTrue("Progress went backwards: $written < $lastWritten", written >= lastWritten)
                assertTrue(written <= total)
                lastWritten = written
            }
        )

        assertTrue(result.success)
        assertEquals(size.toLong(), result.bytesWritten)
        assertEquals(size.toLong(), dest.length())
        assertEquals(DownloadHelpers.computeSha256(dest), result.outputSha256)
        assertTrue(stagesSeen.contains(TransferStage.ASSEMBLING))
        assertTrue(stagesSeen.contains(TransferStage.VERIFYING))
        assertTrue(stagesSeen.contains(TransferStage.SAVING))
        assertTrue(result.timings.totalMs >= 0L)
    }

    @Test
    fun `11 storage full fails immediately with STORAGE_FULL and preserves parts`() {
        val payload = makePayload(256 * 1024)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_enospc", payload, partCount = 4)
        val dest = File(tempDir, "enospc.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums,
            usableSpaceProvider = { 1024L } // Only 1 KB available
        )

        assertFalse(result.success)
        assertEquals(AssemblyErrorType.STORAGE_FULL, result.errorType)
        assertTrue(result.errorMessage.contains("Not enough storage space", ignoreCase = true))
        assertTrue(chunks.all { DownloadPartStore.partFileInDir(partsDir, it.chunkIndex).exists() })
        assertFalse(dest.exists())
    }

    @Test
    fun `12 file sync failure reports SYNC_FAILED and preserves parts`() {
        val payload = makePayload(128 * 1024)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_sync_fail", payload, partCount = 2)
        val dest = File(tempDir, "sync_fail.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums,
            syncAction = { throw SyncFailedException("simulated fsync error") }
        )

        assertFalse(result.success)
        assertEquals(AssemblyErrorType.SYNC_FAILED, result.errorType)
        assertTrue(result.errorMessage.contains("storage", ignoreCase = true) || result.errorMessage.contains("sync", ignoreCase = true))
        assertTrue(chunks.all { DownloadPartStore.partFileInDir(partsDir, it.chunkIndex).exists() })
    }

    @Test
    fun `13 destination replacement failure reports REPLACE_FAILED and preserves parts`() {
        val payload = makePayload(128 * 1024)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_replace_fail", payload, partCount = 2)
        val dest = File(tempDir, "replace_fail.bin")

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums,
            replaceAction = { _, _ -> false }
        )

        assertFalse(result.success)
        assertEquals(AssemblyErrorType.REPLACE_FAILED, result.errorType)
        assertTrue(chunks.all { DownloadPartStore.partFileInDir(partsDir, it.chunkIndex).exists() })
    }

    @Test
    fun `14 assembly cancellation returns CANCELLED cleans temp and preserves parts`() {
        val payload = makePayload(512 * 1024)
        val (partsDir, chunks, checksums) = createPartsFixture("asm_cancel", payload, partCount = 4)
        val dest = File(tempDir, "cancel.bin")
        val calls = AtomicInteger(0)

        val result = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = chunks,
            totalBytes = payload.size.toLong(),
            destinationFile = dest,
            checksums = checksums,
            isCancelled = { calls.incrementAndGet() >= 2 }
        )

        assertFalse(result.success)
        assertEquals(AssemblyErrorType.CANCELLED, result.errorType)
        assertFalse(File(tempDir, "cancel.bin.assembling").exists())
        assertTrue(chunks.all { DownloadPartStore.partFileInDir(partsDir, it.chunkIndex).exists() })
    }

    @Test
    fun `15 recovery after app restart finishes locally with stale assembling temp and zero HTTP calls`() = runBlocking {
        val hits = AtomicInteger(0)
        val url = startCountingServer(hits)
        val payload = makePayload(256 * 1024, seed = 41)
        val id = "asm_restart_recover"
        val (_, chunks, _) = createPartsFixture(id, payload, partCount = 4, baseDir = activeDir())
        // Simulate stale interrupted .assembling temp file from crashed process
        File(activeDir(), "$id.part.assembling").writeBytes(ByteArray(4096) { 0x55 })

        dao.upsert(
            DownloadEntity(
                id = id,
                url = url,
                fileName = "recovered_video.bin",
                saveFolder = "Download",
                totalBytes = payload.size.toLong(),
                downloadedBytes = payload.size.toLong(),
                partsCount = 4,
                status = DownloadStatus.PAUSED
            )
        )
        dao.upsertChunks(chunks)

        engine.resumeDownload(id)
        val finalItem = waitForStatus(id, DownloadStatus.FINISHED)

        assertEquals(0, hits.get())
        assertEquals(DownloadStatus.FINISHED, finalItem.status)
        assertArrayEquals(payload, readSavedBytes(finalItem))
    }

    @Test
    fun `16 retry assembly after failure completes locally with zero HTTP calls`() = runBlocking {
        val hits = AtomicInteger(0)
        val url = startCountingServer(hits)
        val payload = makePayload(192 * 1024, seed = 53)
        val id = "asm_retry_local"
        val (_, chunks, _) = createPartsFixture(id, payload, partCount = 1, baseDir = activeDir())

        dao.upsert(
            DownloadEntity(
                id = id,
                url = url,
                fileName = "single_retry.bin",
                saveFolder = "Download",
                totalBytes = payload.size.toLong(),
                downloadedBytes = payload.size.toLong(),
                partsCount = 1,
                status = DownloadStatus.ERROR,
                errorMessage = "Previous local error"
            )
        )
        dao.upsertChunks(chunks)

        engine.resumeDownload(id)
        val finalItem = waitForStatus(id, DownloadStatus.FINISHED, initialErrorToIgnore = "Previous local error")

        assertEquals(0, hits.get())
        assertEquals(DownloadStatus.FINISHED, finalItem.status)
        assertArrayEquals(payload, readSavedBytes(finalItem))
    }

    @Test
    fun `17 finalization commits FINISHED and freezes completed timer`() = runBlocking {
        val hits = AtomicInteger(0)
        val url = startCountingServer(hits)
        val payload = makePayload(128 * 1024, seed = 61)
        val id = "asm_finalize_timer"
        val (_, chunks, _) = createPartsFixture(id, payload, partCount = 2, baseDir = activeDir())
        engine.timerStore.startOrResumeActive(id)

        dao.upsert(
            DownloadEntity(
                id = id,
                url = url,
                fileName = "finalized_timer.bin",
                saveFolder = "Download",
                totalBytes = payload.size.toLong(),
                downloadedBytes = payload.size.toLong(),
                partsCount = 2,
                status = DownloadStatus.PAUSED
            )
        )
        dao.upsertChunks(chunks)

        engine.resumeDownload(id)
        val finalItem = waitForStatus(id, DownloadStatus.FINISHED)

        assertEquals(DownloadStatus.FINISHED, finalItem.status)
        assertEquals(0, hits.get())
        val snap = engine.getTimerSnapshot(id)
        assertNotNull(snap)
        assertNotNull(snap?.completedTotalElapsedMs)
        assertFalse(snap?.isRunning ?: true)
    }

    // ------------------------------------------------------------------
    // 6 Timer & Local ETA Scenarios
    // ------------------------------------------------------------------

    @Test
    fun `timer 01 stays continuous across downloading assembling verifying saving completed`() {
        val now = AtomicLong(1_000L)
        val store = DownloadTimerStore(prefs = null, clockMs = { now.get() })

        store.startOrResumeActive("dl1")
        now.addAndGet(15_000L) // 15s downloading
        assertEquals(15_000L, store.totalElapsedMs("dl1"))
        assertEquals(0L, store.assemblyElapsedMs("dl1"))

        store.startOrResumeAssembly("dl1")
        now.addAndGet(10_000L) // 10s assembling
        assertEquals(25_000L, store.totalElapsedMs("dl1"))
        assertEquals(10_000L, store.assemblyElapsedMs("dl1"))

        now.addAndGet(5_000L) // 5s verifying
        now.addAndGet(7_000L) // 7s saving
        assertEquals(37_000L, store.totalElapsedMs("dl1"))
        assertEquals(22_000L, store.assemblyElapsedMs("dl1"))

        store.markCompleted("dl1")
        now.addAndGet(60_000L) // time passing after completion must not inflate elapsed
        assertEquals(37_000L, store.totalElapsedMs("dl1"))
        assertEquals(22_000L, store.assemblyElapsedMs("dl1"))
    }

    @Test
    fun `timer 02 excludes queued and paused durations across pause and resume`() {
        val now = AtomicLong(5_000L)
        val store = DownloadTimerStore(prefs = null, clockMs = { now.get() })

        // Queued for 120s — timer not started yet
        now.addAndGet(120_000L)
        assertEquals(0L, store.totalElapsedMs("dl2"))

        store.startOrResumeActive("dl2")
        now.addAndGet(20_000L)
        store.pause("dl2")
        now.addAndGet(300_000L) // 5m paused — must be excluded
        assertEquals(20_000L, store.totalElapsedMs("dl2"))

        store.startOrResumeActive("dl2")
        now.addAndGet(25_000L)
        assertEquals(45_000L, store.totalElapsedMs("dl2"))
    }

    @Test
    fun `timer 03 persists across app restart and excludes offline gap`() {
        val prefs = context.getSharedPreferences("udm_timer_restart_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val now = AtomicLong(10_000L)

        val storeBefore = DownloadTimerStore(prefs = prefs, clockMs = { now.get() })
        storeBefore.startOrResumeActive("dl3")
        now.addAndGet(40_000L)
        storeBefore.checkpointActive("dl3")
        now.addAndGet(20_000L) // un-checkpointed crash gap -> excluded on restart

        // Simulate app closed for 1 hour
        now.addAndGet(3_600_000L)
        val storeAfter = DownloadTimerStore(prefs = prefs, clockMs = { now.get() })
        storeAfter.freezeOpenSegmentsOnStartup()

        assertEquals(40_000L, storeAfter.totalElapsedMs("dl3"))
        assertFalse(storeAfter.snapshot("dl3")?.isRunning ?: true)

        storeAfter.startOrResumeActive("dl3")
        now.addAndGet(5_000L)
        assertEquals(45_000L, storeAfter.totalElapsedMs("dl3"))
    }

    @Test
    fun `timer 04 preserves accumulated assembly time across interruption and recovery`() {
        val now = AtomicLong(1_000L)
        val store = DownloadTimerStore(prefs = null, clockMs = { now.get() })

        store.startOrResumeActive("dl4")
        now.addAndGet(30_000L)
        store.startOrResumeAssembly("dl4")
        now.addAndGet(12_000L)
        store.pause("dl4") // assembly interrupted

        now.addAndGet(90_000L) // idle while stopped
        assertEquals(42_000L, store.totalElapsedMs("dl4"))
        assertEquals(12_000L, store.assemblyElapsedMs("dl4"))

        store.startOrResumeAssembly("dl4") // assembly resumed
        now.addAndGet(8_000L)
        assertEquals(50_000L, store.totalElapsedMs("dl4"))
        assertEquals(20_000L, store.assemblyElapsedMs("dl4"))
    }

    @Test
    fun `timer 05 computes ETA from actual measured local processing speed`() = runBlocking {
        val now = AtomicLong(10_000L)
        val timerStore = DownloadTimerStore(prefs = null, clockMs = { now.get() })
        val tracker = DownloadProgressTracker(
            scope = this,
            clockMs = { now.get() },
            timerStore = timerStore
        )

        timerStore.startOrResumeActive("dl5")
        now.addAndGet(60_000L)
        timerStore.startOrResumeAssembly("dl5")

        val total = 1_000L * 1024L * 1024L // 1000 MB
        tracker.updateFinalizationProgress("dl5", TransferStage.ASSEMBLING, 0L, total, 0, "Assembling parts")
        now.addAndGet(1_000L)
        tracker.updateFinalizationProgress("dl5", TransferStage.ASSEMBLING, 100L * 1024L * 1024L, total, 10, "Assembling parts")

        val snap = tracker.telemetryById.value["dl5"]
        assertNotNull(snap)
        assertEquals(0L, snap!!.networkSpeedBps)
        assertTrue(snap.localSpeedBps > 90L * 1024L * 1024L)
        assertNotNull(snap.etaMs)
        // Remaining 900 MB at 100 MB/s -> ~9s
        assertTrue("Expected ~9s ETA, got ${snap.etaMs}ms", snap.etaMs!! in 8_000L..10_000L)
        assertEquals(61_000L, snap.totalElapsedMs)
        assertEquals(1_000L, snap.stageElapsedMs)
    }

    @Test
    fun `timer 06 returns null ETA for zero speed and formats compact durations accurately`() {
        assertNull(DownloadTimerStore.computeLocalEtaMs(remainingBytes = 100L * 1024L * 1024L, localSpeedBps = 0L))
        assertEquals(
            "Estimating remaining time...",
            DownloadTimerStore.formatLocalEta(remainingBytes = 100L * 1024L * 1024L, localSpeedBps = 0L)
        )
        assertEquals("45s", DownloadTimerStore.formatCompactDuration(45_000L))
        assertEquals("3m 20s", DownloadTimerStore.formatCompactDuration(200_000L))
        assertEquals("1h 12m", DownloadTimerStore.formatCompactDuration(4_320_000L))
    }

    private suspend fun waitForStatus(
        id: String,
        expected: DownloadStatus,
        initialErrorToIgnore: String? = null
    ): DownloadEntity =
        withTimeout(15_000L) {
            while (true) {
                val cur = dao.getById(id)
                if (cur != null && cur.status == expected) return@withTimeout cur
                if (cur != null && cur.status == DownloadStatus.ERROR && expected != DownloadStatus.ERROR &&
                    cur.errorMessage != initialErrorToIgnore
                ) {
                    throw AssertionError("Download $id unexpectedly failed with ERROR: ${cur.errorMessage}")
                }
                delay(50L)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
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
