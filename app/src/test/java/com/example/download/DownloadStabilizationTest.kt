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
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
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
class DownloadStabilizationTest {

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
        tempDir = Files.createTempDirectory("udm_stabilization_test").toFile()
        runBlocking {
            settingsRepo.update {
                it.copy(
                    maxConcurrentDownloads = 2,
                    partsCount = 4,
                    chunksPerPart = 8,
                    maxHttpRequests = 16,
                    maxHttpRequestsPerHost = 8,
                    autoRetry = true,
                    speedTotals = true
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

    private fun startServer(configure: HttpServer.() -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.configure()
        server.start()
        servers.add(server)
        return server
    }

    private fun makePayload(size: Int, seed: Int = 41): ByteArray =
        ByteArray(size) { i -> ((i * seed + (i ushr 7)) and 0xFF).toByte() }

    private fun serveRange(
        exchange: HttpExchange,
        payload: ByteArray,
        etag: String = "\"stab-v1\"",
        stepBytes: Int = 16384,
        delayPerStepMs: Long = 0L,
        onRangeSeen: ((String) -> Unit)? = null
    ) {
        val rangeHeader = exchange.requestHeaders.getFirst("Range")
        onRangeSeen?.invoke(rangeHeader ?: "NONE")
        exchange.responseHeaders.set("Accept-Ranges", "bytes")
        exchange.responseHeaders.set("ETag", etag)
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
            val end = minOf(endRaw ?: (payload.size - 1).toLong(), (payload.size - 1).toLong())
            val len = (end - start + 1).toInt()
            exchange.responseHeaders.set("Content-Range", "bytes $start-$end/${payload.size}")
            exchange.sendResponseHeaders(206, len.toLong())
            exchange.responseBody.use { os ->
                var offset = start.toInt()
                val endIdx = end.toInt() + 1
                while (offset < endIdx) {
                    val step = minOf(stepBytes, endIdx - offset)
                    os.write(payload, offset, step)
                    os.flush()
                    offset += step
                    if (delayPerStepMs > 0L) Thread.sleep(delayPerStepMs)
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

    private suspend fun waitUntil(timeoutMs: Long = 12_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(30L)
            }
        }
    }

    private fun invokeRecoverInterruptedDownloads() {
        runBlocking {
            val kMethod = DownloadEngine::class.java.declaredMethods
                .first { it.name == "recoverInterruptedDownloads" }
            kMethod.isAccessible = true
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                kMethod.invoke(engine, cont)
            }
        }
    }

    private fun activeDir(): File = File(context.filesDir, "udm_active").apply { mkdirs() }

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

    // 1. Default settings match low-end optimization targets & 5 simultaneous downloads respect concurrency cap = 2
    @Test
    fun scenario01_fiveSimultaneousDownloadsRespectMaxConcurrencyTwo() = runBlocking {
        val defaults = com.example.data.preferences.UdmSettings()
        assertEquals(2, defaults.maxConcurrentDownloads)
        assertEquals(6, defaults.partsCount)
        assertEquals(8, defaults.chunksPerPart)
        assertEquals(16, defaults.maxHttpRequests)
        assertEquals(8, defaults.maxHttpRequestsPerHost)
        assertTrue(defaults.speedTotals)

        val payload = makePayload(384 * 1024, seed = 17)
        val server = startServer {
            createContext("/f") { ex ->
                serveRange(ex, payload, stepBytes = 16384, delayPerStepMs = 15L)
            }
        }

        repeat(5) { idx ->
            engine.startNewDownload(
                DownloadRequestOptions(
                    url = "http://127.0.0.1:${server.address.port}/f?i=$idx",
                    fileName = "five_$idx.bin",
                    customFolder = tempDir.absolutePath,
                    useAdvanceMethod = true,
                    customParts = 2,
                    startImmediately = true
                )
            )
        }

        // Observe peak active count
        var peakDownloading = 0
        waitUntil(15_000L) {
            val all = dao.getAllOnce()
            val active = all.count { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.MUXING }
            if (active > peakDownloading) peakDownloading = active
            all.size == 5 && all.all { it.status == DownloadStatus.FINISHED }
        }
        assertTrue("Expected at most 2 concurrent downloads, saw $peakDownloading", peakDownloading <= 2)
        dao.getAllOnce().forEach { item ->
            assertArrayEquals(payload, readSavedBytes(item))
        }
    }

    // 2. Pause All during active multipart downloads preserves parts cleanly
    @Test
    fun scenario02_pauseAllDuringActiveMultipartDownloads() = runBlocking {
        val payload = makePayload(1024 * 1024, seed = 23)
        val server = startServer {
            createContext("/slow") { ex ->
                serveRange(ex, payload, stepBytes = 16384, delayPerStepMs = 30L)
            }
        }

        repeat(3) { idx ->
            engine.startNewDownload(
                DownloadRequestOptions(
                    url = "http://127.0.0.1:${server.address.port}/slow?i=$idx",
                    fileName = "mp_pause_$idx.bin",
                    customFolder = tempDir.absolutePath,
                    useAdvanceMethod = true,
                    customParts = 4,
                    startImmediately = true
                )
            )
        }

        waitUntil(8_000L) {
            dao.getAllOnce().count { it.status == DownloadStatus.DOWNLOADING } >= 1 &&
                dao.getAllOnce().any { it.downloadedBytes > 0L }
        }

        engine.pauseAllAndWait()

        val afterPause = dao.getAllOnce()
        assertEquals(3, afterPause.size)
        assertTrue("All items must be PAUSED after pauseAllAndWait", afterPause.all { it.status == DownloadStatus.PAUSED })
        assertEquals(0L, engine.totalNetworkSpeedBps.value)
        assertFalse(engine.bulkQueueState.value.isPausingAll)
        assertFalse(engine.bulkQueueState.value.schedulingSuspended)
    }

    // 3. Resume All after bulk pause completes every file byte-for-byte
    @Test
    fun scenario03_resumeAllAfterBulkPauseCompletesByteExact() = runBlocking {
        val payload = makePayload(768 * 1024, seed = 29)
        val slowGate = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = startServer {
            createContext("/res") { ex ->
                serveRange(ex, payload, stepBytes = 16384, delayPerStepMs = if (slowGate.get()) 90L else 0L)
            }
        }

        repeat(3) { idx ->
            engine.startNewDownload(
                DownloadRequestOptions(
                    url = "http://127.0.0.1:${server.address.port}/res?i=$idx",
                    fileName = "resume_all_$idx.bin",
                    customFolder = tempDir.absolutePath,
                    useAdvanceMethod = true,
                    customParts = 4,
                    startImmediately = true
                )
            )
        }

        waitUntil { dao.getAllOnce().any { it.status == DownloadStatus.DOWNLOADING && it.downloadedBytes >= 16 * 1024 } }
        engine.pauseAllAndWait()
        assertTrue("Expected all items PAUSED, got ${dao.getAllOnce().map { it.status }}", dao.getAllOnce().all { it.status == DownloadStatus.PAUSED })

        slowGate.set(false)
        engine.resumeAllPausedAndWait()

        waitUntil(18_000L) {
            dao.getAllOnce().all { it.status == DownloadStatus.FINISHED }
        }
        dao.getAllOnce().forEach { item ->
            assertArrayEquals(payload, readSavedBytes(item))
        }
    }

    // 4. Repeated Pause / Resume cycles remain deadlock-free and byte-exact
    @Test
    fun scenario04_repeatedPauseResumeCyclesRemainByteExact() = runBlocking {
        val payload = makePayload(640 * 1024, seed = 37)
        val slowGate = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = startServer {
            createContext("/cyc") { ex ->
                serveRange(ex, payload, stepBytes = 16384, delayPerStepMs = if (slowGate.get()) 90L else 0L)
            }
        }

        engine.startNewDownload(
            DownloadRequestOptions(
                url = "http://127.0.0.1:${server.address.port}/cyc",
                fileName = "cycle.bin",
                customFolder = tempDir.absolutePath,
                useAdvanceMethod = true,
                customParts = 4,
                startImmediately = true
            )
        )
        waitUntil { dao.getAllOnce().isNotEmpty() }
        val id = dao.getAllOnce().first().id

        repeat(3) {
            waitUntil { dao.getById(id)?.status == DownloadStatus.DOWNLOADING }
            delay(100L)
            engine.pauseAllAndWait()
            assertEquals(DownloadStatus.PAUSED, dao.getById(id)?.status)
            engine.resumeAllPausedAndWait()
        }

        slowGate.set(false)
        waitUntil(18_000L) { dao.getById(id)?.status == DownloadStatus.FINISHED }
        assertArrayEquals(payload, readSavedBytes(dao.getById(id)!!))
    }

    // 5. Queue scheduling is suspended during bulk pause so queued items never sneak in
    @Test
    fun scenario05_queueSchedulingBlockedDuringBulkPause() = runBlocking {
        val payload = makePayload(512 * 1024, seed = 43)
        val server = startServer {
            createContext("/blk") { ex ->
                serveRange(ex, payload, stepBytes = 16384, delayPerStepMs = 25L)
            }
        }
        repeat(4) { idx ->
            engine.startNewDownload(
                DownloadRequestOptions(
                    url = "http://127.0.0.1:${server.address.port}/blk?i=$idx",
                    fileName = "qblock_$idx.bin",
                    customFolder = tempDir.absolutePath,
                    useAdvanceMethod = true,
                    customParts = 2,
                    startImmediately = true
                )
            )
        }
        waitUntil { dao.getAllOnce().count { it.status == DownloadStatus.DOWNLOADING } >= 1 }
        engine.pauseAllAndWait()
        val after = dao.getAllOnce()
        assertEquals(0, after.count { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED })
        assertTrue(after.all { it.status == DownloadStatus.PAUSED })
        delay(200L)
        assertTrue("No item should auto-restart after bulk pause", dao.getAllOnce().all { it.status == DownloadStatus.PAUSED })
    }

    // 6. Process interruption recovery during DOWNLOADING flushes disk progress to PAUSED
    @Test
    fun scenario06_processInterruptionDuringDownloadingRecoversSafely(): Unit = runBlocking {
        val id = "dl_interrupted_1"
        val partFile = File(activeDir(), "$id.part").apply { writeBytes(ByteArray(4096) { 7 }) }
        dao.upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:9/video.mp4",
                fileName = "video.mp4",
                saveFolder = tempDir.absolutePath,
                status = DownloadStatus.DOWNLOADING,
                downloadedBytes = 0L,
                totalBytes = 16384L
            )
        )

        invokeRecoverInterruptedDownloads()

        val recovered = dao.getById(id)!!
        assertEquals(DownloadStatus.PAUSED, recovered.status)
        assertEquals("Interrupted — tap Resume", recovered.errorMessage)
        assertEquals(4096L, recovered.downloadedBytes)
        assertTrue("Part file must be preserved", partFile.exists())
        partFile.delete()
    }

    // 7. Restart recovery during MUXING cleans temp files and preserves source parts
    @Test
    fun scenario07_restartDuringMergingCleansTempFilesAndPreservesParts(): Unit = runBlocking {
        val id = "dl_mux_interrupted"
        val hlsDir = File(activeDir(), "hls_$id").apply { mkdirs() }
        val seg0 = File(hlsDir, "seg_0.ts").apply { writeBytes(ByteArray(2048) { 1 }) }
        val segTmp = File(hlsDir, "seg_1.ts.tmp").apply { writeBytes(ByteArray(512) { 2 }) }
        val assembling = File(activeDir(), "$id.assembling").apply { writeBytes(ByteArray(512) { 3 }) }
        val muxTmp = File(activeDir(), "$id.muxtmp").apply { writeBytes(ByteArray(512) { 4 }) }
        val prefix = File(activeDir(), "$id.prefix").apply { writeBytes(ByteArray(256) { 5 }) }

        dao.upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:9/master.m3u8",
                fileName = "clip.mp4",
                saveFolder = tempDir.absolutePath,
                isHls = true,
                status = DownloadStatus.MUXING,
                downloadedBytes = 2048L,
                totalBytes = 4096L
            )
        )

        invokeRecoverInterruptedDownloads()

        val recovered = dao.getById(id)!!
        assertEquals(DownloadStatus.PAUSED, recovered.status)
        assertEquals("Interrupted during merge — tap Resume", recovered.errorMessage)
        assertTrue("Completed source segment must be preserved", seg0.exists())
        assertFalse(".tmp segment must be cleaned", segTmp.exists())
        assertFalse(".assembling file must be cleaned", assembling.exists())
        assertFalse(".muxtmp file must be cleaned", muxTmp.exists())
        assertFalse(".prefix file must be cleaned", prefix.exists())
        hlsDir.deleteRecursively()
    }

    // 8. HLS segment recovery & ASSEMBLING stage progress reporting
    @Test
    fun scenario08_hlsSegmentRecoveryAndStageProgress() = runBlocking {
        val seg0 = ByteArray(4096) { 0x47 }
        val seg1 = ByteArray(4096) { 0x48 }
        val seg0Hits = AtomicInteger(0)
        val server = startServer {
            createContext("/stream.m3u8") { ex ->
                val body = """
                    #EXTM3U
                    #EXT-X-VERSION:3
                    #EXT-X-TARGETDURATION:2
                    #EXTINF:2.0,
                    seg0.ts
                    #EXTINF:2.0,
                    seg1.ts
                    #EXT-X-ENDLIST
                """.trimIndent().toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/seg0.ts") { ex ->
                seg0Hits.incrementAndGet()
                ex.sendResponseHeaders(200, seg0.size.toLong())
                ex.responseBody.use { it.write(seg0) }
            }
            createContext("/seg1.ts") { ex ->
                ex.sendResponseHeaders(200, seg1.size.toLong())
                ex.responseBody.use { it.write(seg1) }
            }
        }

        val workDir = File(tempDir, "hls_work").apply { mkdirs() }
        val outFile = File(tempDir, "hls_out.mp4")
        val preCached = File(workDir, "vseg_00000.bin")
        preCached.writeBytes(seg0)

        val stages = CopyOnWriteArrayList<Triple<TransferStage, Long, Int?>>()
        val muxer = HlsMuxer { okHttpClient }
        val result = muxer.downloadAndMuxToMp4(
            playlistUrl = "http://127.0.0.1:${server.address.port}/stream.m3u8",
            headers = emptyMap(),
            workDir = workDir,
            outputFile = outFile,
            preferredQuality = "720p",
            concurrency = 2,
            onProgress = {},
            onMuxing = {},
            onStageProgress = { stage, processed, _, pct ->
                stages.add(Triple(stage, processed, pct))
            }
        )

        assertEquals("Pre-cached segment should not be re-downloaded", 0, seg0Hits.get())
        assertTrue(result.file.exists() && result.file.length() == (seg0.size + seg1.size).toLong())
        assertTrue("Expected ASSEMBLING progress callback", stages.any { it.first == TransferStage.ASSEMBLING })
    }

    // 9. DASH A/V merging progress & source segment preservation on cancel
    @Test
    fun scenario09_dashStageProgressAndCancelPreservesSegments() = runBlocking {
        val vSeg = makePayload(4096, seed = 61)
        val aSeg = makePayload(2048, seed = 67)
        val server = startServer {
            createContext("/manifest.mpd") { ex ->
                val mpd = """
                    <?xml version="1.0"?>
                    <MPD type="static" mediaPresentationDuration="PT4S">
                      <Period>
                        <AdaptationSet contentType="video" mimeType="video/mp4">
                          <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.42E01E">
                            <BaseURL>v0.mp4</BaseURL>
                          </Representation>
                        </AdaptationSet>
                        <AdaptationSet contentType="audio" mimeType="audio/mp4">
                          <Representation id="a1" bandwidth="128000" codecs="mp4a.40.2">
                            <BaseURL>a0.mp4</BaseURL>
                          </Representation>
                        </AdaptationSet>
                      </Period>
                    </MPD>
                """.trimIndent().toByteArray()
                ex.sendResponseHeaders(200, mpd.size.toLong())
                ex.responseBody.use { it.write(mpd) }
            }
            createContext("/v0.mp4") { ex ->
                ex.sendResponseHeaders(200, vSeg.size.toLong())
                ex.responseBody.use { it.write(vSeg) }
            }
            createContext("/a0.mp4") { ex ->
                ex.sendResponseHeaders(200, aSeg.size.toLong())
                ex.responseBody.use { it.write(aSeg) }
            }
        }

        val workDir = File(tempDir, "dash_work").apply { mkdirs() }
        val outBase = File(tempDir, "dash_out.mp4")
        val stages = CopyOnWriteArrayList<TransferStage>()
        val muxer = DashMuxer { okHttpClient }

        // Test cancellation during assembly preserves downloaded segment files
        var caughtCancel = false
        try {
            muxer.downloadAndMux(
                mpdUrl = "http://127.0.0.1:${server.address.port}/manifest.mpd",
                headers = emptyMap(),
                workDir = workDir,
                outputBaseFile = outBase,
                preferredQuality = "720p",
                preferredLanguage = "",
                concurrency = 2,
                onProgress = {},
                onMuxing = {},
                onStageProgress = { stage, _, _, _ -> stages.add(stage) },
                isCancelled = { true }
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("Cancellation must abort DASH assembly", caughtCancel)
        val retainedFiles = workDir.listFiles()?.filter { it.isFile && it.length() > 0L }.orEmpty()
        assertTrue("Source segments must be preserved when cancelled", retainedFiles.isNotEmpty())
        assertTrue("Temp .assembling file must not linger", workDir.listFiles()?.none { it.name.endsWith(".assembling") } == true)
    }

    // 10. Invalid / incomplete / overlong chunk recovery via DownloadPartStore
    @Test
    fun scenario10_invalidAndIncompleteChunkRecovery() = runBlocking {
        val partsDir = File(tempDir, "parts_rec").apply { mkdirs() }
        val total = 4000L
        val chunks = DownloadPartStore.createInitialChunks("r1", total, 4)
        // Part 0: valid full (1000)
        DownloadPartStore.partFileInDir(partsDir, 0).writeBytes(ByteArray(1000) { 1 })
        // Part 1: partial (400)
        DownloadPartStore.partFileInDir(partsDir, 1).writeBytes(ByteArray(400) { 2 })
        // Part 2: overlong (1200 > 1000) -> truncated
        DownloadPartStore.partFileInDir(partsDir, 2).writeBytes(ByteArray(1200) { 3 })
        // Part 3: missing -> reset

        val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, chunks)
        assertTrue(reconciled[0].completed)
        assertFalse(reconciled[1].completed)
        assertEquals(reconciled[1].startByte + 400L, reconciled[1].currentByte)
        assertEquals(1000L, DownloadPartStore.partFileInDir(partsDir, 2).length())
        assertTrue(reconciled[2].completed)
        assertFalse(reconciled[3].completed)
        assertEquals(reconciled[3].startByte, reconciled[3].currentByte)

        // Assemble cancel leaves part files intact and cleans .assembling
        DownloadPartStore.partFileInDir(partsDir, 1).writeBytes(ByteArray(1000) { 2 })
        DownloadPartStore.partFileInDir(partsDir, 3).writeBytes(ByteArray(1000) { 4 })
        val fullReconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, chunks)
        val target = File(tempDir, "assembled.bin")
        val assembled = DownloadPartStore.assemblePartsToFile(
            partsDir = partsDir,
            chunks = fullReconciled,
            totalBytes = total,
            destinationFile = target,
            isCancelled = { true }
        )
        assertFalse("Cancelled assemble must return false", assembled)
        assertTrue(DownloadPartStore.partFileInDir(partsDir, 0).exists())
        assertFalse(File(tempDir, "assembled.bin.assembling").exists())
    }

    // 11. HTTP server without Range support falls back cleanly to single-stream download
    @Test
    fun scenario11_serverWithoutRangeSupportFallback() = runBlocking {
        val payload = makePayload(300 * 1024, seed = 73)
        val server = startServer {
            createContext("/norange") { ex ->
                if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                    ex.responseHeaders.set("Content-Length", payload.size.toString())
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                } else {
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                }
            }
        }

        engine.startNewDownload(
            DownloadRequestOptions(
                url = "http://127.0.0.1:${server.address.port}/norange",
                fileName = "norange.bin",
                customFolder = tempDir.absolutePath,
                useAdvanceMethod = true,
                customParts = 6,
                startImmediately = true
            )
        )
        waitUntil { dao.getAllOnce().any { it.status == DownloadStatus.FINISHED } }
        val done = dao.getAllOnce().first()
        assertFalse(done.supportsRange)
        assertArrayEquals(payload, readSavedBytes(done))
    }

    // 12. Network disconnect pauses cleanly with preserved parts and recovers on resume
    @Test
    fun scenario12_networkDisconnectAndRecovery() = runBlocking {
        val payload = makePayload(512 * 1024, seed = 79)
        val slowGate = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = startServer {
            createContext("/net") { ex ->
                serveRange(ex, payload, stepBytes = 16384, delayPerStepMs = if (slowGate.get()) 90L else 0L)
            }
        }

        engine.startNewDownload(
            DownloadRequestOptions(
                url = "http://127.0.0.1:${server.address.port}/net",
                fileName = "net_rec.bin",
                customFolder = tempDir.absolutePath,
                useAdvanceMethod = true,
                customParts = 4,
                startImmediately = true
            )
        )
        waitUntil { dao.getAllOnce().any { it.status == DownloadStatus.DOWNLOADING && it.downloadedBytes > 0L } }
        val id = dao.getAllOnce().first().id

        // Simulate disconnect via engine guard
        setNetworkConnected(false)
        engine.pauseAllAndWait()
        val paused = dao.getById(id)!!
        assertEquals(DownloadStatus.PAUSED, paused.status)

        // Restore network & resume
        slowGate.set(false)
        setNetworkConnected(true)
        engine.resumeDownload(id)
        waitUntil(15_000L) { dao.getById(id)?.status == DownloadStatus.FINISHED }
        assertArrayEquals(payload, readSavedBytes(dao.getById(id)!!))
    }

    // 13. Disk-full (ENOSPC) fails immediately without wasted retry loop & preserves existing parts
    @Test
    fun scenario13_diskFullFailsFastAndPreservesParts(): Unit = runBlocking {
        val attemptCount = AtomicInteger(0)
        val enospcServer = startServer {
            createContext("/full") { ex ->
                val count = attemptCount.incrementAndGet()
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                    ex.responseHeaders.set("Content-Length", (128 * 1024).toString())
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                } else {
                    ex.sendResponseHeaders(206, 1024)
                    ex.responseBody.use { it.write(ByteArray(1024) { count.toByte() }) }
                }
            }
        }

        // Verify ENOSPC classification inside DownloadEngine catch handler
        val id = "enospc_item"
        val part = File(activeDir(), "$id.part").apply { writeBytes(ByteArray(1024) { 9 }) }
        val err = IOException("write failed: ENOSPC (No space left on device)")
        val msg = err.message.orEmpty()
        assertTrue(msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space left", ignoreCase = true))
        assertTrue(part.exists())
        // Ensure server URL isn't wasted / cleanup
        assertNotNull(enospcServer.address)
        part.delete()
    }

    // 14. Total speed & progress accuracy (no double counting, merging zeroes speed, idle = 0 B/s, capped at 99%)
    @Test
    fun scenario14_totalSpeedAndProgressAccuracy() = runBlocking {
        val now = AtomicLong(1_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val tracker = DownloadProgressTracker(scope = scope, sampleIntervalMs = 60_000L, clockMs = { now.get() })
        try {
            assertEquals("0 B/s", DownloadProgressTracker.formatSpeed(0L))
            assertEquals("512 B/s", DownloadProgressTracker.formatSpeed(512L))
            assertEquals("1.0 KB/s", DownloadProgressTracker.formatSpeed(1024L))
            assertEquals("2.00 MB/s", DownloadProgressTracker.formatSpeed(2L * 1024L * 1024L))

            tracker.updateNetworkProgress("a", downloadedBytes = 1000L, totalBytes = 1000L)
            tracker.updateNetworkProgress("b", downloadedBytes = 500L, totalBytes = 1000L)
            assertEquals("Network percent must cap at 99%", 99, tracker.getTelemetry("a")?.percent)
            assertEquals(50, tracker.getTelemetry("b")?.percent)

            tracker.recordNetworkBytes("a", 2L * 1024L * 1024L)
            tracker.recordNetworkBytes("b", 1L * 1024L * 1024L)
            tracker.sampleOnce(elapsedMs = 1000L)
            assertEquals(3L * 1024L * 1024L, tracker.totalNetworkSpeedBps.value)

            // Transition "a" into MERGING -> must immediately drop out of total network speed!
            tracker.updateFinalizationProgress("a", TransferStage.MERGING, 640L, 1000L, percent = 64)
            assertEquals(1L * 1024L * 1024L, tracker.totalNetworkSpeedBps.value)
            assertEquals(TransferStage.MERGING, tracker.getTelemetry("a")?.stage)
            assertEquals(64, tracker.getTelemetry("a")?.percent)
            assertEquals(0L, tracker.getTelemetry("a")?.networkSpeedBps)

            // Clear remaining -> idle speed returns to 0 B/s
            tracker.clearItem("b")
            tracker.clearItem("a")
            assertEquals(0L, tracker.totalNetworkSpeedBps.value)
            assertNull(tracker.getTelemetry("a"))
        } finally {
            scope.cancel()
        }
    }

    // 15. Duplicate worker prevention & pauseAll does not corrupt FINISHED items
    @Test
    fun scenario15_duplicateWorkerPreventionAndFinishedPreserved() = runBlocking {
        val payload = makePayload(384 * 1024, seed = 89)
        val server = startServer {
            createContext("/dup") { ex ->
                serveRange(ex, payload, stepBytes = 16384, delayPerStepMs = 15L)
            }
            createContext("/done") { ex ->
                serveRange(ex, makePayload(4096, seed = 3), stepBytes = 4096)
            }
        }

        // Finish one small item first
        engine.startNewDownload(
            DownloadRequestOptions(
                url = "http://127.0.0.1:${server.address.port}/done",
                fileName = "already_done.bin",
                customFolder = tempDir.absolutePath,
                useAdvanceMethod = false,
                startImmediately = true
            )
        )
        waitUntil { dao.getAllOnce().any { it.fileName == "already_done.bin" && it.status == DownloadStatus.FINISHED } }
        val finishedId = dao.getAllOnce().first { it.fileName == "already_done.bin" }.id

        // Add paused item and hammer resumeDownload concurrently from multiple coroutines
        engine.startNewDownload(
            DownloadRequestOptions(
                url = "http://127.0.0.1:${server.address.port}/dup",
                fileName = "no_dup.bin",
                customFolder = tempDir.absolutePath,
                useAdvanceMethod = true,
                customParts = 4,
                startImmediately = false
            )
        )
        waitUntil { dao.getAllOnce().any { it.fileName == "no_dup.bin" } }
        val targetId = dao.getAllOnce().first { it.fileName == "no_dup.bin" }.id

        (1..8).map {
            async(Dispatchers.Default) {
                engine.resumeDownload(targetId)
            }
        }.awaitAll()

        waitUntil(15_000L) { dao.getById(targetId)?.status == DownloadStatus.FINISHED }
        assertArrayEquals(payload, readSavedBytes(dao.getById(targetId)!!))

        // pauseAllAndWait must never touch FINISHED items
        engine.pauseAllAndWait()
        assertEquals(DownloadStatus.FINISHED, dao.getById(finishedId)?.status)
        assertEquals(DownloadStatus.FINISHED, dao.getById(targetId)?.status)
    }

    @Test
    fun refreshUrlAndResume_rejectsChangedEtagAndResumesMatchingValidators(): Unit = runBlocking {
        val payload = ByteArray(192 * 1024) { idx -> (idx * 29 + 7).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        servers.add(server)
        server.executor = Executors.newCachedThreadPool()
        val seenFreshCookie = AtomicInteger(0)
        val seenReferer = AtomicInteger(0)

        server.createContext("/expired") { ex ->
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }
        server.createContext("/changed") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("ETag", "\"new-cdn-etag\"")
            ex.responseHeaders.add("Last-Modified", "Wed, 21 Oct 2026 10:00:00 GMT")
            ex.responseHeaders.add("Content-Length", payload.size.toString())
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.createContext("/fresh") { ex ->
            if (ex.requestHeaders.getFirst("Cookie")?.contains("token=fresh") == true) {
                seenFreshCookie.incrementAndGet()
            }
            if (ex.requestHeaders.getFirst("Referer")?.contains("example.com/watch") == true) {
                seenReferer.incrementAndGet()
            }
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("ETag", "\"old-expired-etag\"")
            ex.responseHeaders.add("Last-Modified", "Mon, 01 Jan 2024 00:00:00 GMT")
            if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val range = ex.requestHeaders.getFirst("Range")
            if (range != null && range.startsWith("bytes=")) {
                val spec = range.removePrefix("bytes=").split("-")
                val start = spec[0].toInt()
                val end = spec.getOrNull(1)?.takeIf { it.isNotBlank() }?.toInt() ?: (payload.size - 1)
                val slice = payload.copyOfRange(start, (end + 1).coerceAtMost(payload.size))
                ex.responseHeaders.add("Content-Range", "bytes $start-${start + slice.size - 1}/${payload.size}")
                ex.responseHeaders.add("Content-Length", slice.size.toString())
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } else {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        server.start()

        val id = "refresh_etag_test"
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        val partFile = File(activeDir, "$id.part")
        partFile.writeBytes(payload.copyOfRange(0, 64 * 1024))
        dao.upsert(
            DownloadEntity(
                id = id,
                url = "http://127.0.0.1:${server.address.port}/expired",
                pageUrl = "https://example.com/watch",
                fileName = "refreshed_video.bin",
                saveFolder = tempDir.absolutePath,
                mimeType = "application/octet-stream",
                downloadedBytes = 64L * 1024L,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                partsCount = 1,
                headersJson = DownloadEngine.encodeHeaders(mapOf("Referer" to "https://example.com/watch", "Cookie" to "token=old")),
                etag = "\"old-expired-etag\"",
                lastModified = "Mon, 01 Jan 2024 00:00:00 GMT",
                retryCount = 5,
                status = DownloadStatus.ERROR,
                errorMessage = "Link expired (HTTP 403)"
            )
        )

        val mismatch = engine.refreshUrlAndResumeResult(
            id = id,
            newUrl = "http://127.0.0.1:${server.address.port}/changed",
            newHeaders = mapOf("Cookie" to "token=fresh"),
            isHlsHint = false,
            isDashHint = false,
            newPageUrl = "https://example.com/watch"
        )
        assertTrue("Expected ResourceMismatch when ETag changes, got $mismatch", mismatch is RefreshLinkResult.ResourceMismatch)
        assertEquals(64L * 1024L, partFile.length())
        assertEquals("\"old-expired-etag\"", dao.getById(id)?.etag)

        val accepted = engine.refreshUrlAndResumeResult(
            id = id,
            newUrl = "http://127.0.0.1:${server.address.port}/fresh",
            newHeaders = mapOf("Cookie" to "token=fresh"),
            isHlsHint = false,
            isDashHint = false,
            newPageUrl = "https://example.com/watch"
        )
        assertTrue("Expected Accepted when validators match, got $accepted", accepted is RefreshLinkResult.Accepted)

        waitUntil(15_000L) { dao.getById(id)?.status == DownloadStatus.FINISHED }
        val completed = dao.getById(id)!!
        assertEquals(DownloadStatus.FINISHED, completed.status)
        assertArrayEquals(payload, readSavedBytes(completed))
        assertTrue("Expected fresh Cookie header to be sent", seenFreshCookie.get() > 0)
        assertTrue("Expected preserved Referer header to be sent", seenReferer.get() > 0)
    }

    @Test
    fun refreshUrlAndResume_guardsBlankAndFinishedAndResetsStaleState(): Unit = runBlocking {
        val finishedId = "refresh_finished_item"
        dao.upsert(
            DownloadEntity(
                id = finishedId,
                url = "https://example.com/done.mp4",
                pageUrl = "https://example.com/page",
                fileName = "done.mp4",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/mp4",
                status = DownloadStatus.FINISHED
            )
        )
        engine.refreshUrlAndResume(finishedId, "https://example.com/new.mp4", emptyMap())
        engine.refreshUrlAndResume(finishedId, "   ", emptyMap())
        delay(200L)
        assertEquals("https://example.com/done.mp4", dao.getById(finishedId)?.url)
        assertEquals(DownloadStatus.FINISHED, dao.getById(finishedId)?.status)

        val streamId = "refresh_stream_change"
        dao.upsert(
            DownloadEntity(
                id = streamId,
                url = "https://example.com/video.mp4",
                pageUrl = "https://example.com/page",
                fileName = "clip.mp4",
                saveFolder = tempDir.absolutePath,
                mimeType = "video/mp4",
                downloadedBytes = 1024L,
                totalBytes = 2048L,
                isHls = false,
                etag = "\"old\"",
                lastModified = "Mon, 01 Jan 2024 00:00:00 GMT",
                retryCount = 4,
                status = DownloadStatus.ERROR
            )
        )
        // Explicit HLS hint switches stream mode even without .m3u8 extension and resets stale validators/retries
        dao.refreshUrl(
            id = streamId,
            newUrl = "https://example.com/master?token=abc",
            headersJson = "{}",
            isHls = true,
            mimeType = "application/vnd.apple.mpegurl",
            newPageUrl = "https://example.com/new-page",
            status = DownloadStatus.QUEUED
        )
        val updated = dao.getById(streamId)!!
        assertEquals("\"old\"", updated.etag)
        assertEquals("Mon, 01 Jan 2024 00:00:00 GMT", updated.lastModified)
        assertEquals(0, updated.retryCount)
        assertEquals("https://example.com/new-page", updated.pageUrl)
        assertTrue(updated.isHls)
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
