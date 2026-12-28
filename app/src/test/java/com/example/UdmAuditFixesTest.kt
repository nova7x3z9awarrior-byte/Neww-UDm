package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.browser.AdBlockEngine
import com.example.browser.DetectedMediaItem
import com.example.browser.MediaCategory
import com.example.browser.MediaMetadataResolver
import com.example.browser.NavigationInitiation
import com.example.browser.PageMediaMetadata
import com.example.browser.RedirectAction
import com.example.browser.RedirectNavigationContext
import com.example.browser.RedirectProtectionEngine
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.SettingsRepository
import com.example.download.DownloadFinalizer
import com.example.download.DownloadHelpers
import com.example.download.DownloadMediaStore
import com.example.download.DownloadNetworkProber
import com.example.download.DownloadPartStore
import com.example.download.DownloadProgressTracker
import com.example.download.DownloadTransferRunner
import com.example.download.FfmpegMediaEngine
import com.example.download.MediaMergeCoordinator
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class UdmAuditFixesTest {

    private lateinit var tempDir: File
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = Files.createTempDirectory("udm_audit_fixes_").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    // --- R1: Media Detection & File Naming ---

    @Test
    fun r1_resolveSmartFileName_prefersDispositionAndMediaUrlOverUnrelatedPageTitle() {
        val dispName = MediaMetadataResolver.resolveSmartFileName(
            url = "https://cdn.example.com/hls/index.m3u8",
            metadata = PageMediaMetadata(
                responseDispositionName = "Actual_Lecture_01.mp4",
                ogTitle = "Breaking News Article Title",
                pageTitle = "I'm Not a Robot - Sponsored"
            ),
            fallbackExt = "mp4"
        )
        assertEquals("Actual_Lecture_01.mp4", dispName)

        val urlName = MediaMetadataResolver.resolveSmartFileName(
            url = "https://cdn.example.com/media/Nature_Documentary_2026.mp4",
            metadata = PageMediaMetadata(
                pageTitle = "Generate link - Click here to claim prize"
            ),
            fallbackExt = "mp4"
        )
        assertEquals("Nature_Documentary_2026.mp4", urlName)

        // Unrelated ad/interstitial page title must never be selected even when URL is generic
        val fallbackName = MediaMetadataResolver.resolveSmartFileName(
            url = "https://cdn.example.com/v/index.m3u8",
            metadata = PageMediaMetadata(
                pageTitle = "Sponsored Advertisement - Buy Now"
            ),
            fallbackExt = "mp4"
        )
        assertFalse(fallbackName.contains("Sponsored", ignoreCase = true))
        assertFalse(fallbackName.contains("Advertisement", ignoreCase = true))
        assertTrue(fallbackName.startsWith("media_") && fallbackName.endsWith(".mp4"))
    }

    // --- R2: URL Path Percent-Decoding ---

    @Test
    fun r2_percentDecodePathSegment_preservesLiteralPlusAndHandlesUnicodeAndMalformed() {
        assertEquals("C++ Tutorial 1+1=2.mp4", MediaMetadataResolver.percentDecodePathSegment("C++%20Tutorial%201+1=2.mp4"))
        assertEquals("a+b c", MediaMetadataResolver.percentDecodePathSegment("a%2Bb%20c"))
        assertEquals("Café_विडिओ_🎬.mp4", MediaMetadataResolver.percentDecodePathSegment("Caf%C3%A9_%E0%A4%B5%E0%A4%BF%E0%A4%A1%E0%A4%BF%E0%A4%93_%F0%9F%8E%AC.mp4"))
        assertEquals("100%_raw%2%ZZ%", MediaMetadataResolver.percentDecodePathSegment("100%_raw%2%ZZ%"))

        val extracted = MediaMetadataResolver.extractFileNameFromUrl(
            "https://cdn.example.com/files/Lesson+2%20C%2B%2B%20Intro.mp4?token=abc"
        )
        assertEquals("Lesson+2 C++ Intro.mp4", extracted)

        val inferred = DownloadHelpers.inferFileName(
            url = "https://cdn.example.com/files/Math+101%20Basics.mp4",
            isHls = false
        )
        assertEquals("Math+101 Basics.mp4", inferred)

        val rfc5987 = MediaMetadataResolver.parseContentDispositionFileName(
            "attachment; filename*=UTF-8''Rock+Roll%20Live%2BEncore.mp3"
        )
        assertEquals("Rock+Roll Live+Encore.mp3", rfc5987)
    }

    // --- R3: Media Deduplication ---

    @Test
    fun r3_areDuplicates_doesNotMergeDifferentHostsOrDurationsOrAudioCodecs() {
        val videoA = DetectedMediaItem(
            id = "a",
            name = "movie_alpha.mp4",
            url = "https://host-one.com/videos/movie_alpha.mp4",
            pageUrl = "https://host-one.com/watch/1",
            category = MediaCategory.VIDEO,
            format = "MP4",
            sizeBytes = 5_000_000L,
            durationSec = 120.0,
            videoCodec = "avc1",
            audioCodec = "mp4a"
        )
        val videoOtherHost = videoA.copy(
            id = "b",
            url = "https://host-two.org/videos/movie_alpha.mp4",
            pageUrl = "https://host-two.org/watch/1"
        )
        assertFalse(
            "Independent hosts must not be merged purely on path and size",
            MediaMetadataResolver.areDuplicates(videoA, videoOtherHost)
        )

        val videoSameBaseCdn = videoA.copy(
            id = "c",
            url = "https://cdn2.host-one.com/videos/movie_alpha.mp4"
        )
        assertTrue(
            "Same base-domain CDN edge shards with matching path/size/page should merge",
            MediaMetadataResolver.areDuplicates(videoA, videoSameBaseCdn)
        )

        val diffDuration = videoA.copy(id = "d", url = "https://host-one.com/videos/movie_alpha.mp4?t=1", durationSec = 240.0)
        assertFalse(MediaMetadataResolver.areDuplicates(videoA, diffDuration))

        val diffAudio = videoA.copy(id = "e", url = "https://host-one.com/videos/movie_alpha.mp4?t=2", audioCodec = "opus")
        assertFalse(MediaMetadataResolver.areDuplicates(videoA, diffAudio))
    }

    // --- R4, R5, R6, R7, R10: DownloadPartStore ---

    @Test
    fun r4_isValidPartition_rejectsDuplicateOrNegativeIndexesAndBadCounts() {
        val dupIndex = listOf(
            DownloadChunkEntity("dl1", 0, 0L, 49L, 0L, false),
            DownloadChunkEntity("dl1", 0, 50L, 99L, 50L, false)
        )
        assertFalse(DownloadPartStore.isValidPartition(dupIndex, 100L))

        val negIndex = listOf(
            DownloadChunkEntity("dl1", -1, 0L, 99L, 0L, false)
        )
        assertFalse(DownloadPartStore.isValidPartition(negIndex, 100L))

        val valid = listOf(
            DownloadChunkEntity("dl1", 0, 0L, 49L, 50L, true),
            DownloadChunkEntity("dl1", 1, 50L, 99L, 100L, true)
        )
        assertTrue(DownloadPartStore.isValidPartition(valid, 100L, expectedChunkCount = 2))
        assertFalse(DownloadPartStore.isValidPartition(valid, 100L, expectedChunkCount = 3))
    }

    @Test
    fun r5_saveManifest_preservesOldValidManifestWhenNewPartitionIsInvalid() {
        val partsDir = File(tempDir, "parts_r5").apply { mkdirs() }
        val valid = DownloadPartStore.createInitialChunks("dl_r5", 1000L, 2)
        assertTrue(DownloadPartStore.saveManifest(partsDir, "dl_r5", 1000L, valid))

        val manifestFile = File(partsDir, DownloadPartStore.MANIFEST_FILE_NAME)
        val originalJson = manifestFile.readText(Charsets.UTF_8)

        val invalid = listOf(
            DownloadChunkEntity("dl_r5", 0, 0L, 400L, 0L, false),
            DownloadChunkEntity("dl_r5", 0, 401L, 999L, 401L, false)
        )
        assertFalse(DownloadPartStore.saveManifest(partsDir, "dl_r5", 1000L, invalid))
        assertTrue(manifestFile.exists())
        assertEquals(originalJson, manifestFile.readText(Charsets.UTF_8))
    }

    @Test
    fun r6_r7_reconcileAndChecksums_verifyTruncateAndDetectCorruptPartAndLegacyV1() {
        val partsDir = File(tempDir, "parts_r7").apply { mkdirs() }
        val part0 = DownloadPartStore.partFileInDir(partsDir, 0)
        val part1 = DownloadPartStore.partFileInDir(partsDir, 1)
        part0.writeBytes(ByteArray(100) { 0x11 })
        part1.writeBytes(ByteArray(120) { 0x22 }) // over-length by 20 bytes

        val chunks = listOf(
            DownloadChunkEntity("dl_r7", 0, 0L, 99L, 100L, true),
            DownloadChunkEntity("dl_r7", 1, 100L, 199L, 200L, true)
        )
        val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, chunks)
        assertEquals(100L, part1.length())
        assertTrue(reconciled.all { it.completed })

        val sha0 = DownloadPartStore.computeFileSha256(part0)
        val sha1 = DownloadPartStore.computeFileSha256(part1)
        assertTrue(DownloadPartStore.saveManifest(partsDir, "dl_r7", 200L, reconciled, mapOf(0 to sha0, 1 to sha1)))

        val loaded = DownloadPartStore.loadManifestWithChecksums(partsDir, "dl_r7", 200L)
        assertNotNull(loaded)
        assertEquals(sha0, loaded!!.checksums[0])
        assertEquals(sha1, loaded.checksums[1])

        // Corrupt part 0 (same length, flipped byte)
        part0.writeBytes(ByteArray(100) { 0x33 })
        assertFalse(DownloadPartStore.validatePartsForAssembly(partsDir, reconciled, 200L, loaded.checksums))
        val afterCorrupt = DownloadPartStore.reconcileChunksWithDisk(partsDir, reconciled, loaded.checksums)
        assertFalse(afterCorrupt.first { it.chunkIndex == 0 }.completed)
        assertEquals(0L, afterCorrupt.first { it.chunkIndex == 0 }.currentByte)
        assertTrue(afterCorrupt.first { it.chunkIndex == 1 }.completed)

        // Legacy v1 manifest (no checksums / chunkCount) must still load cleanly
        File(partsDir, DownloadPartStore.MANIFEST_FILE_NAME).writeText(
            """{"version":1,"downloadId":"dl_r7","totalBytes":200,"chunks":[{"chunkIndex":0,"startByte":0,"endByte":99,"currentByte":0,"completed":false},{"chunkIndex":1,"startByte":100,"endByte":199,"currentByte":200,"completed":true}]}"""
        )
        val legacy = DownloadPartStore.loadManifestWithChecksums(partsDir, "dl_r7", 200L)
        assertNotNull(legacy)
        assertTrue(legacy!!.checksums.isEmpty())
        assertEquals(2, legacy.chunks.size)
    }

    @Test
    fun r10_adaptivePartCount_capsAt16AndRespectsProfiles() {
        assertEquals(4, DownloadPartStore.BALANCED_MAX_PARTS)
        assertEquals(8, DownloadPartStore.PERFORMANCE_MAX_PARTS)
        assertEquals(16, DownloadPartStore.ADVANCED_MAX_PARTS)
        assertEquals(16, DownloadPartStore.MAX_TOTAL_PARTS)
        assertEquals(16, DownloadPartStore.computeAdaptivePartCount(500L * 1024L * 1024L, 32))
        assertEquals(4, DownloadPartStore.computeAdaptivePartCount(500L * 1024L * 1024L, DownloadPartStore.BALANCED_MAX_PARTS))
        assertEquals(8, DownloadPartStore.computeAdaptivePartCount(500L * 1024L * 1024L, DownloadPartStore.PERFORMANCE_MAX_PARTS))
        assertTrue(MediaMergeCoordinator.computeRecommendedHttpPartCap(context, 32) <= DownloadPartStore.PERFORMANCE_MAX_PARTS)
    }

    // --- R8 & R9: HTTP Resume & Content-Range Validation ---

    @Test
    fun r8_validateResumeValidators_rejectsMismatchedEtagAndLastModified() {
        assertNull(
            DownloadTransferRunner.validateResumeValidators("\"abc\"", "", "\"abc\"", "")
        )
        assertNotNull(
            DownloadTransferRunner.validateResumeValidators("\"abc\"", "", "\"xyz\"", "")
        )
        assertNotNull(
            DownloadTransferRunner.validateResumeValidators("", "Mon, 01 Jan 2024 00:00:00 GMT", "", "Tue, 02 Jan 2024 00:00:00 GMT")
        )
        assertNotNull(
            DownloadTransferRunner.validateResumeValidators("W/\"weak1\"", "Mon, 01 Jan 2024 00:00:00 GMT", "W/\"weak2\"", "Tue, 02 Jan 2024 00:00:00 GMT")
        )
    }

    @Test
    fun r9_validatePartialContentRange_checksBoundsTotalAndBodyLength() {
        assertNull(
            DownloadTransferRunner.validatePartialContentRange("bytes 100-199/1000", 100L, 199L, 1000L, 100L)
        )
        assertNotNull(DownloadTransferRunner.validatePartialContentRange(null, 100L, 199L, 1000L, 100L))
        assertNotNull(DownloadTransferRunner.validatePartialContentRange("bytes 100-*/1000", 100L, 199L, 1000L, 100L))
        assertNotNull(DownloadTransferRunner.validatePartialContentRange("bytes 99-199/1000", 100L, 199L, 1000L, 101L))
        assertNotNull(DownloadTransferRunner.validatePartialContentRange("bytes 199-100/1000", 100L, 199L, 1000L, 100L))
        assertNotNull(DownloadTransferRunner.validatePartialContentRange("bytes 100-199/2000", 100L, 199L, 1000L, 100L))
        assertNotNull(DownloadTransferRunner.validatePartialContentRange("bytes 100-250/1000", 100L, 199L, 1000L, 151L))
        assertNotNull(DownloadTransferRunner.validatePartialContentRange("bytes 100-199/1000", 100L, 199L, 1000L, 50L))
    }

    // --- R11, R12, R13: RedirectProtectionEngine ---

    @Test
    fun r11_r12_r13_redirectProtection_tightensCdnTrustDangerousExtsAndPrunesState() {
        val adBlock = AdBlockEngine()
        val engine = RedirectProtectionEngine(adBlock)

        // R11: generic subdomain prefix alone must NOT be auto-trusted
        assertFalse(engine.isCdnOrDownloadDestination("https://cdn.evil-tracker.example/landing", "cdn.evil-tracker.example"))
        assertFalse(engine.isCdnOrDownloadDestination("https://dl.random-site.example/go", "dl.random-site.example"))
        assertTrue(engine.hasWeakCdnSubdomainHint("cdn.evil-tracker.example"))
        assertTrue(engine.isCdnOrDownloadDestination("https://objects.githubusercontent.com/org/repo/file", "objects.githubusercontent.com"))

        // R12: APK & executables are not auto-bypassed
        assertEquals(RedirectProtectionEngine.DownloadFileRisk.MEDIA, engine.classifyDownloadExtension("https://example.com/v.mp4"))
        assertEquals(RedirectProtectionEngine.DownloadFileRisk.APK_PACKAGE, engine.classifyDownloadExtension("https://example.com/app.apk"))
        assertEquals(RedirectProtectionEngine.DownloadFileRisk.EXECUTABLE, engine.classifyDownloadExtension("https://example.com/setup.exe"))
        assertFalse(engine.isCdnOrDownloadDestination("https://unknown.example/app.apk", "unknown.example"))
        assertFalse(engine.isCdnOrDownloadDestination("https://unknown.example/setup.exe", "unknown.example"))

        val apkNoGesture = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "t1",
                sourceUrl = "https://blog.example.com/post",
                destinationUrl = "https://dl.other.example/installer.apk",
                isMainFrame = true,
                isNewWindow = true,
                hasUserGesture = false,
                initiationMethod = NavigationInitiation.JS_OPEN
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = emptySet()
        )
        assertEquals(RedirectAction.BLOCK, apkNoGesture.action)

        val exeWithGesture = engine.evaluate(
            context = RedirectNavigationContext(
                tabId = "t1",
                sourceUrl = "https://blog.example.com/post",
                destinationUrl = "https://unknown.example/setup.exe",
                isMainFrame = true,
                isNewWindow = false,
                hasUserGesture = true,
                initiationMethod = NavigationInitiation.LINK_CLICK
            ),
            redirectMode = RedirectProtectionMode.STANDARD,
            adProtectionMode = ProtectionMode.STANDARD,
            adBlockingEnabled = true,
            siteDisabled = false,
            allowedSites = emptyList(),
            allowedRedirectPairs = emptyMap(),
            popupPolicy = PopupPolicy.ASK_ME,
            enabledLists = emptySet()
        )
        assertEquals(RedirectAction.CONFIRM, exeWithGesture.action)

        // R13: prune expired tokens, hints, and cooldowns
        val baseTime = 1_000_000L
        engine.issueOneTimeApproval("tab_old", "https://a.example/1", nowMs = baseTime)
        engine.recordJsNavigationHint("tab_old", "https://a.example/1", "js_open", false, nowMs = baseTime)
        engine.recordBlockedCooldown("tab_old", "https://a.example/1", nowMs = baseTime, durationMs = 5_000L)

        engine.issueOneTimeApproval("tab_live", "https://b.example/2", nowMs = baseTime + 20_000L)
        engine.pruneExpiredState(nowMs = baseTime + 25_000L)

        val (tokens, hints, cooldownTabs) = engine.debugStateSizes()
        assertEquals(1, tokens)
        assertEquals(0, hints)
        assertEquals(0, cooldownTabs)
    }

    // --- R14 & R15: FFmpeg Orphan Cleanup ---

    @Test
    fun r15_cleanupOrphanedTempFiles_removesAbandonedButPreservesActiveDownloads() {
        val activeDir = File(tempDir, "active_r15").apply { mkdirs() }
        val orphanRemux = File(activeDir, "old123_remux.mp4").apply { writeText("x") }
        val orphanMuxTmp = File(activeDir, "old456.mp4.muxtmp").apply { writeText("x") }
        val orphanFfmpeg = File(activeDir, "old789_ffmpeg.mkv").apply { writeText("x") }
        val activeRemux = File(activeDir, "keep1_remux.mp4").apply { writeText("x") }
        val activePart = File(activeDir, "keep1.part").apply { writeText("x") }

        val deleted = FfmpegMediaEngine.cleanupOrphanedTempFiles(activeDir, setOf("keep1"))
        assertEquals(3, deleted)
        assertFalse(orphanRemux.exists())
        assertFalse(orphanMuxTmp.exists())
        assertFalse(orphanFfmpeg.exists())
        assertTrue(activeRemux.exists())
        assertTrue(activePart.exists())
    }

    // --- R16, R17, R18: Safe & Idempotent Finalization ---

    @Test
    fun r16_r17_r18_finalizer_preservesSourceOnFailureVerifiesCopyAndIsIdempotent() = runBlocking {
        val activeDir = File(tempDir, "active_fin").apply { mkdirs() }
        val hiddenDir = File(tempDir, "hidden_fin").apply { mkdirs() }
        val fallbackDir = File(tempDir, "fallback_fin").apply { mkdirs() }
        val dao = FakeDownloadDao()
        val settingsRepo = SettingsRepository(context)
        val tracker = DownloadProgressTracker(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val mediaStore = DownloadMediaStore(context, { activeDir }, { hiddenDir }, { fallbackDir })
        var finishCallbacks = 0
        val finalizer = DownloadFinalizer(
            context = context,
            downloadDao = dao,
            settingsRepository = settingsRepo,
            mediaStore = mediaStore,
            progressTracker = tracker,
            activeDirProvider = { activeDir },
            onDownloadFinished = { finishCallbacks++ }
        )

        // R16: bad checksum failure must keep sourcePartFile intact
        val srcBad = File(activeDir, "bad.part").apply { writeBytes(ByteArray(2048) { 0x42 }) }
        val badItem = DownloadEntity(
            id = "dl_bad",
            url = "https://example.com/bad.bin",
            fileName = "bad.bin",
            mimeType = "application/octet-stream",
            totalBytes = 2048L,
            downloadedBytes = 2048L,
            hiddenFile = true,
            expectedChecksum = "0000000000000000000000000000000000000000000000000000000000000000"
        )
        dao.upsert(badItem)
        val failed = runCatching { finalizer.finalizeCompletedFile(badItem, srcBad) }.isFailure
        assertTrue(failed)
        assertTrue("Source part must be preserved when verification fails", srcBad.exists())

        // R17 + R18: valid hidden download finalizes cleanly; second call is idempotent
        val payload = ByteArray(4096) { (it % 127).toByte() }
        val srcOk = File(activeDir, "ok.part").apply { writeBytes(payload) }
        val okSha = DownloadHelpers.computeSha256(srcOk)
        val beforeBytes = settingsRepo.getCurrent().totalDownloadedBytes
        val beforeCount = settingsRepo.getCurrent().completedCount

        val okItem = DownloadEntity(
            id = "dl_ok",
            url = "https://example.com/ok.bin",
            fileName = "ok.bin",
            mimeType = "application/octet-stream",
            totalBytes = payload.size.toLong(),
            downloadedBytes = payload.size.toLong(),
            hiddenFile = true,
            expectedChecksum = okSha
        )
        dao.upsert(okItem)

        finalizer.finalizeCompletedFile(okItem, srcOk)
        val saved = dao.getById("dl_ok")!!
        assertEquals(DownloadStatus.FINISHED, saved.status)
        assertTrue(File(saved.localPath).exists())
        assertEquals(payload.size.toLong(), File(saved.localPath).length())
        assertEquals(beforeBytes + payload.size, settingsRepo.getCurrent().totalDownloadedBytes)
        assertEquals(beforeCount + 1, settingsRepo.getCurrent().completedCount)
        assertEquals(1, finishCallbacks)

        // Second call must be a no-op (idempotent)
        val duplicateSrc = File(activeDir, "ok_retry.part").apply { writeBytes(payload) }
        finalizer.finalizeCompletedFile(okItem, duplicateSrc)
        assertEquals(beforeBytes + payload.size, settingsRepo.getCurrent().totalDownloadedBytes)
        assertEquals(beforeCount + 1, settingsRepo.getCurrent().completedCount)
        assertEquals(1, finishCallbacks)
    }

    // --- Bug A: HEAD 403 -> GET Range: bytes=0-0 fallback ---

    @Test
    fun bugA_probeServer_fallsBackToGetRangeWhenHeadReturns403() {
        val methodsSeen = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                methodsSeen.add(req.method)
                if (req.method == "HEAD") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(403)
                        .message("Forbidden")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes 0-0/10240")
                        .header("Content-Length", "1")
                        .header("ETag", "\"cdn-etag-1\"")
                        .body(ByteArray(1).toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                }
            }
            .build()

        val result = DownloadNetworkProber.probeServer(
            url = "https://signed.cdn.example/video.mp4?sig=abc",
            headers = emptyMap(),
            httpClient = client
        )
        assertEquals(listOf("HEAD", "GET"), methodsSeen)
        assertFalse(result.probeFailed)
        assertTrue(result.acceptRanges)
        assertEquals(10240L, result.contentLength)
        assertEquals("\"cdn-etag-1\"", result.etag)
    }

    private class FakeDownloadDao : DownloadDao {
        private val items = ConcurrentHashMap<String, DownloadEntity>()
        private val chunks = ConcurrentHashMap<String, MutableList<DownloadChunkEntity>>()
        private val flow = MutableStateFlow<List<DownloadEntity>>(emptyList())

        private fun emit() {
            flow.value = items.values.toList()
        }

        override fun observeAll(): Flow<List<DownloadEntity>> = flow
        override suspend fun getAllOnce(): List<DownloadEntity> = items.values.toList()
        override suspend fun getPausedDownloads(): List<DownloadEntity> =
            items.values.filter { it.status == DownloadStatus.PAUSED }
        override suspend fun countScheduledPaused(): Int =
            items.values.count { it.status == DownloadStatus.PAUSED && it.errorMessage.startsWith("Scheduled for", ignoreCase = true) }
        override suspend fun getActiveAndQueuedIds(): List<String> =
            items.values.filter {
                it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.MUXING
            }.map { it.id }
        override suspend fun getFinishedIds(): List<String> =
            items.values.filter { it.status == DownloadStatus.FINISHED }.map { it.id }
        override suspend fun getPerItemSpeedLimit(id: String): Long? = items[id]?.perItemSpeedLimitBytesPerSec
        override suspend fun findByFileNameAndHidden(fileName: String, hiddenFile: Boolean): List<DownloadEntity> =
            items.values.filter { it.fileName.equals(fileName, ignoreCase = true) && it.hiddenFile == hiddenFile }
        override suspend fun getQueuedDownloads(): List<DownloadEntity> =
            items.values.filter { it.status == DownloadStatus.QUEUED }
        override suspend fun getFileNamesInFolder(saveFolder: String, hiddenFile: Boolean): List<String> =
            items.values.filter { it.saveFolder.equals(saveFolder, ignoreCase = true) && it.hiddenFile == hiddenFile }.map { it.fileName }
        override suspend fun getById(id: String): DownloadEntity? = items[id]
        override suspend fun upsert(item: DownloadEntity) {
            items[item.id] = item
            emit()
        }
        override suspend fun updateProgress(
            id: String,
            downloadedBytes: Long,
            totalBytes: Long,
            speed: Long,
            status: DownloadStatus,
            error: String
        ) {
            items[id]?.let {
                items[id] = it.copy(
                    downloadedBytes = downloadedBytes,
                    totalBytes = totalBytes,
                    speedBytesPerSec = speed,
                    status = status,
                    errorMessage = error
                )
                emit()
            }
        }
        override suspend fun updateStatus(id: String, status: DownloadStatus, error: String) {
            items[id]?.let {
                items[id] = it.copy(status = status, speedBytesPerSec = 0L, errorMessage = error)
                emit()
            }
        }
        override suspend fun updateDownloadedBytesOnly(id: String, downloadedBytes: Long) {
            items[id]?.let {
                items[id] = it.copy(downloadedBytes = downloadedBytes, speedBytesPerSec = 0L)
                emit()
            }
        }
        override suspend fun updateValidators(id: String, etag: String, lastModified: String) {
            items[id]?.let {
                items[id] = it.copy(etag = etag, lastModified = lastModified)
                emit()
            }
        }
        override suspend fun updateRetryCount(id: String, retryCount: Int) {
            items[id]?.let {
                items[id] = it.copy(retryCount = retryCount)
                emit()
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
        ) {
            items[id]?.let {
                items[id] = it.copy(
                    url = newUrl,
                    headersJson = headersJson,
                    isHls = isHls,
                    mimeType = mimeType,
                    pageUrl = if (newPageUrl.isNotEmpty()) newPageUrl else it.pageUrl,
                    retryCount = 0,
                    speedBytesPerSec = 0L,
                    status = status,
                    errorMessage = ""
                )
                emit()
            }
        }
        override suspend fun updateFileLocation(id: String, fileName: String, localPath: String, contentUri: String) {
            items[id]?.let {
                items[id] = it.copy(fileName = fileName, localPath = localPath, contentUri = contentUri)
                emit()
            }
        }
        override suspend fun updateQueuePriority(id: String, priority: Int) {
            items[id]?.let {
                items[id] = it.copy(queuePriority = priority)
                emit()
            }
        }
        override suspend fun getMaxQueuePriority(): Int = items.values.maxOfOrNull { it.queuePriority } ?: 0
        override suspend fun updatePerItemSpeedLimit(id: String, bytesPerSec: Long) {
            items[id]?.let {
                items[id] = it.copy(perItemSpeedLimitBytesPerSec = bytesPerSec)
                emit()
            }
        }
        override suspend fun updateOutputContainer(id: String, container: String) {
            items[id]?.let {
                items[id] = it.copy(outputContainer = container)
                emit()
            }
        }
        override suspend fun resumeAllPaused() {
            items.entries.forEach { (k, v) ->
                if (v.status == DownloadStatus.PAUSED) {
                    items[k] = v.copy(status = DownloadStatus.QUEUED, speedBytesPerSec = 0L, errorMessage = "")
                }
            }
            emit()
        }
        override suspend fun deleteFinished() {
            items.entries.removeIf { it.value.status == DownloadStatus.FINISHED }
            emit()
        }
        override suspend fun deleteById(id: String) {
            items.remove(id)
            emit()
        }
        override suspend fun getChunks(downloadId: String): List<DownloadChunkEntity> =
            chunks[downloadId]?.sortedBy { it.startByte }.orEmpty()
        override fun observeChunks(downloadId: String): Flow<List<DownloadChunkEntity>> =
            flow.map { chunks[downloadId]?.sortedBy { it.startByte }.orEmpty() }
        override suspend fun upsertChunks(chunks: List<DownloadChunkEntity>) {
            chunks.groupBy { it.downloadId }.forEach { (id, list) ->
                val cur = this.chunks.getOrPut(id) { mutableListOf() }
                list.forEach { ch ->
                    cur.removeAll { it.chunkIndex == ch.chunkIndex }
                    cur.add(ch)
                }
            }
        }
        override suspend fun updateChunk(downloadId: String, chunkIndex: Int, currentByte: Long, completed: Boolean) {
            val list = chunks[downloadId] ?: return
            val idx = list.indexOfFirst { it.chunkIndex == chunkIndex }
            if (idx >= 0) list[idx] = list[idx].copy(currentByte = currentByte, completed = completed)
        }
        override suspend fun deleteChunks(downloadId: String) {
            chunks.remove(downloadId)
        }
    }
}
