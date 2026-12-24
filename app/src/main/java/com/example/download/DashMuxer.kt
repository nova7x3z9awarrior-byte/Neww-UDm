package com.example.download

import android.os.StatFs
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Complete MPEG-DASH (MPD) VOD downloader and live stream recorder.
 *
 * - Supports static (VOD) and dynamic (live) manifests
 * - Supports SegmentTemplate, SegmentTimeline, SegmentList, SegmentBase
 * - Supports M4S and WebM initialization + media segments
 * - Supports separate video and audio downloading & automatic zero-transcode merging
 * - Pins chosen quality, audio language, and representation IDs across pause/resume
 * - Streams directly to disk with bounded concurrency (low-RAM friendly)
 */
class DashMuxer(
    private val clientProvider: () -> OkHttpClient
) {
    data class DashProgress(
        val completedSegments: Int,
        val totalSegments: Int,
        val downloadedBytes: Long,
        val estimatedTotalBytes: Long,
        val isLive: Boolean = false,
        val recordedDurationSec: Double = 0.0
    )

    data class DashMuxResult(
        val file: File,
        val extension: String,
        val mimeType: String,
        val isLiveRecording: Boolean = false,
        val recordedDurationSec: Double = 0.0
    )

    private data class PinnedDashManifest(
        val mpdUrl: String,
        val preferredQuality: String,
        val preferredLanguage: String,
        val audioOnly: Boolean,
        val videoRepId: String,
        val audioRepId: String,
        val videoKeys: List<String>,
        val audioKeys: List<String>
    )

    suspend fun downloadAndMux(
        mpdUrl: String,
        headers: Map<String, String>,
        workDir: File,
        outputBaseFile: File,
        preferredQuality: String,
        preferredLanguage: String,
        concurrency: Int,
        httpClient: OkHttpClient = clientProvider(),
        audioOnly: Boolean = false,
        onLiveDetected: suspend () -> Unit = {},
        shouldStopLive: () -> Boolean = { false },
        onProgress: suspend (DashProgress) -> Unit,
        onMuxing: suspend () -> Unit,
        onStageProgress: ((stage: TransferStage, processedBytes: Long, totalBytes: Long, percent: Int?) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): DashMuxResult = withContext(Dispatchers.IO) {
        if (!workDir.exists()) workDir.mkdirs()

        val cleanHeaders = sanitizeHeaders(headers)
        val existingManifest = readManifest(workDir)
        val effectiveQuality = existingManifest?.preferredQuality?.takeIf { it.isNotBlank() } ?: preferredQuality
        val effectiveLanguage = existingManifest?.preferredLanguage?.takeIf { it.isNotBlank() } ?: preferredLanguage
        val effectiveAudioOnly = existingManifest?.audioOnly ?: audioOnly

        val initialXml = fetchText(mpdUrl, cleanHeaders, httpClient)
            ?: throw IllegalStateException("Failed to fetch DASH MPD manifest")
        if (!initialXml.contains("<MPD", ignoreCase = true)) {
            throw IllegalStateException("Server did not return a valid MPEG-DASH MPD manifest")
        }
        val initialParsed = DashManifestParser.parse(mpdUrl, initialXml)

        val defaultPair = if (effectiveAudioOnly && initialParsed.audioRepresentations.isNotEmpty()) {
            null to DashManifestParser.selectAudioRepresentation(initialParsed.audioRepresentations, effectiveLanguage)
        } else {
            DashManifestParser.selectCompatibleVideoAudioPair(
                videoReps = initialParsed.videoRepresentations,
                audioReps = initialParsed.audioRepresentations,
                preferredQuality = effectiveQuality,
                preferredLanguage = effectiveLanguage
            )
        }
        val pickedVideo = if (effectiveAudioOnly && initialParsed.audioRepresentations.isNotEmpty()) {
            null
        } else {
            val byPinned = existingManifest?.videoRepId?.takeIf { it.isNotBlank() }?.let { pinnedId ->
                initialParsed.videoRepresentations.firstOrNull { it.id == pinnedId }
            }
            byPinned ?: defaultPair.first
        }
        val pickedAudio = run {
            val byPinned = existingManifest?.audioRepId?.takeIf { it.isNotBlank() }?.let { pinnedId ->
                initialParsed.audioRepresentations.firstOrNull { it.id == pinnedId }
            }
            byPinned ?: defaultPair.second
        }

        if (pickedVideo == null && pickedAudio == null) {
            throw IllegalStateException("No compatible video or audio streams found in DASH manifest.")
        }
        if ((pickedVideo?.isDrmProtected == true) && (pickedAudio == null || pickedAudio.isDrmProtected)) {
            throw IllegalStateException("This DASH stream is DRM-protected and cannot be downloaded without authorized keys.")
        }
        if (pickedVideo?.isDrmProtected == true || pickedAudio?.isDrmProtected == true) {
            throw IllegalStateException("Selected DASH track is DRM-protected (CENC/Widevine).")
        }

        if (initialParsed.isLive) {
            onLiveDetected()
            return@withContext recordLiveDash(
                mpdUrl = mpdUrl,
                headers = cleanHeaders,
                workDir = workDir,
                outputBaseFile = outputBaseFile,
                initialParsed = initialParsed,
                videoRepId = pickedVideo?.id.orEmpty(),
                audioRepId = pickedAudio?.id.orEmpty(),
                effectiveQuality = effectiveQuality,
                effectiveLanguage = effectiveLanguage,
                effectiveAudioOnly = effectiveAudioOnly,
                httpClient = httpClient,
                shouldStopLive = shouldStopLive,
                onProgress = onProgress,
                onMuxing = onMuxing,
                onStageProgress = onStageProgress,
                isCancelled = isCancelled
            )
        }

        val videoSegments = pickedVideo?.segments.orEmpty()
        val audioSegments = pickedAudio?.segments.orEmpty()
        if (videoSegments.isEmpty() && audioSegments.isEmpty()) {
            throw IllegalStateException("No downloadable segments found in DASH manifest.")
        }

        val videoKeys = videoSegments.map { canonicalSegmentKey(it.url, it.byteRangeHeader) }
        val audioKeys = audioSegments.map { canonicalSegmentKey(it.url, it.byteRangeHeader) }
        val mismatch = existingManifest != null && (
            existingManifest.audioOnly != effectiveAudioOnly ||
                (existingManifest.videoKeys.isNotEmpty() && existingManifest.videoKeys != videoKeys) ||
                (existingManifest.audioKeys.isNotEmpty() && existingManifest.audioKeys != audioKeys)
            )
        if (mismatch) {
            workDir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".bin") || f.name.endsWith(".tmp") || f.name.startsWith("init_"))) {
                    runCatching { f.delete() }
                }
            }
        }
        writeManifest(
            workDir,
            PinnedDashManifest(
                mpdUrl = mpdUrl,
                preferredQuality = effectiveQuality,
                preferredLanguage = effectiveLanguage,
                audioOnly = effectiveAudioOnly,
                videoRepId = pickedVideo?.id.orEmpty(),
                audioRepId = pickedAudio?.id.orEmpty(),
                videoKeys = videoKeys,
                audioKeys = audioKeys
            )
        )

        // Clean up any orphaned .tmp files from interrupted runs
        workDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".tmp")) runCatching { f.delete() }
        }

        val initVideoFile = if (pickedVideo?.initUrl != null) {
            downloadInitSegment(
                url = pickedVideo.initUrl,
                rangeHeader = pickedVideo.initRangeHeader,
                headers = cleanHeaders,
                dest = File(workDir, "init_video.bin"),
                httpClient = httpClient
            )
        } else null

        val initAudioFile = if (pickedAudio?.initUrl != null) {
            downloadInitSegment(
                url = pickedAudio.initUrl,
                rangeHeader = pickedAudio.initRangeHeader,
                headers = cleanHeaders,
                dest = File(workDir, "init_audio.bin"),
                httpClient = httpClient
            )
        } else null

        val totalCount = videoSegments.size + audioSegments.size
        val completedCount = AtomicLong(0L)
        val downloadedBytes = AtomicLong(0L)

        // Pre-account already completed segments for crash-safe pause/resume
        initVideoFile?.let { downloadedBytes.addAndGet(it.length()) }
        initAudioFile?.let { downloadedBytes.addAndGet(it.length()) }
        videoSegments.forEachIndexed { idx, _ ->
            val f = File(workDir, "vseg_%05d.bin".format(idx))
            if (f.exists() && f.length() > 0L) {
                completedCount.incrementAndGet()
                downloadedBytes.addAndGet(f.length())
            }
        }
        audioSegments.forEachIndexed { idx, _ ->
            val f = File(workDir, "aseg_%05d.bin".format(idx))
            if (f.exists() && f.length() > 0L) {
                completedCount.incrementAndGet()
                downloadedBytes.addAndGet(f.length())
            }
        }

        val initDone = completedCount.get().toInt()
        val initBytes = downloadedBytes.get()
        val estInitial = initialParsed.estimatedTotalBytes.takeIf { it > 0L }
            ?: (if (initDone > 0) (initBytes / initDone) * totalCount else 450_000L * totalCount)
        onProgress(DashProgress(initDone, totalCount, initBytes, estInitial.coerceAtLeast(initBytes)))

        val maxWorkers = concurrency.coerceIn(1, 8)
        val lastEmitMs = AtomicLong(0L)

        suspend fun downloadSegmentList(segments: List<DashManifestParser.DashSegment>, prefix: String) = coroutineScope {
            val pending = segments.withIndex().filter { (idx, _) ->
                val segFile = File(workDir, "${prefix}_%05d.bin".format(idx))
                !(segFile.exists() && segFile.length() > 0L)
            }
            if (pending.isEmpty()) return@coroutineScope
            val workerCount = minOf(maxWorkers, pending.size)
            val nextPos = AtomicInteger(0)
            val workers = (0 until workerCount).map {
                launch {
                    while (true) {
                        coroutineContext.ensureActive()
                        if (isCancelled()) throw CancellationException("DASH download cancelled")
                        val pos = nextPos.getAndIncrement()
                        if (pos >= pending.size) break
                        val (idx, seg) = pending[pos]
                        val segFile = File(workDir, "${prefix}_%05d.bin".format(idx))
                        if (segFile.exists() && segFile.length() > 0L) continue
                        if (DownloadHelpers.isDisallowedPlaylistSubUrl(seg.url, mpdUrl)) {
                            throw IllegalStateException("Blocked unsafe DASH segment URL")
                        }
                        val tmp = File(workDir, "${prefix}_%05d.tmp".format(idx))
                        val written = streamSegmentWithRetry(
                            url = seg.url,
                            headers = cleanHeaders,
                            byteRangeHeader = seg.byteRangeHeader,
                            destTmp = tmp,
                            retries = 4,
                            httpClient = httpClient
                        ) ?: throw IllegalStateException("Failed downloading DASH $prefix segment $idx")

                        if (!StreamContainerMuxer.replaceFileSafely(tmp, segFile)) {
                            runCatching { tmp.delete() }
                            throw IllegalStateException("Failed finalizing DASH $prefix segment $idx")
                        }
                        val done = completedCount.incrementAndGet().toInt()
                        val bytes = downloadedBytes.addAndGet(written)
                        if (done % 10 == 0) {
                            ensureEnoughDiskSpace(workDir, maxOf(32L * 1024L * 1024L, written * 8L))
                        }
                        val now = System.currentTimeMillis()
                        val prev = lastEmitMs.get()
                        if (done == totalCount || (now - prev > 300L && lastEmitMs.compareAndSet(prev, now))) {
                            val est = initialParsed.estimatedTotalBytes.takeIf { it > 0L }
                                ?: ((bytes / done.coerceAtLeast(1)) * totalCount)
                            onProgress(DashProgress(done, totalCount, bytes, est.coerceAtLeast(bytes)))
                        }
                    }
                }
            }
            workers.forEach { it.join() }
        }

        if (videoSegments.isNotEmpty()) downloadSegmentList(videoSegments, "vseg")
        if (audioSegments.isNotEmpty()) downloadSegmentList(audioSegments, "aseg")

        coroutineContext.ensureActive()
        ensureEnoughDiskSpace(workDir, downloadedBytes.get() * 2L + 16L * 1024L * 1024L)
        onMuxing()

        val videoFiles = videoSegments.indices.map { File(workDir, "vseg_%05d.bin".format(it)) }
        val audioFiles = audioSegments.indices.map { File(workDir, "aseg_%05d.bin".format(it)) }

        finalizeTracks(
            workDir = workDir,
            outputBaseFile = outputBaseFile,
            initVideoFile = initVideoFile,
            videoFiles = videoFiles,
            videoMime = pickedVideo?.mimeType.orEmpty(),
            initAudioFile = initAudioFile,
            audioFiles = audioFiles,
            audioMime = pickedAudio?.mimeType.orEmpty(),
            audioOnly = effectiveAudioOnly,
            isLiveRecording = false,
            recordedDurationSec = initialParsed.durationSec,
            onStageProgress = onStageProgress,
            isCancelled = isCancelled
        )
    }

    private suspend fun recordLiveDash(
        mpdUrl: String,
        headers: Map<String, String>,
        workDir: File,
        outputBaseFile: File,
        initialParsed: DashManifestParser.ParsedMpd,
        videoRepId: String,
        audioRepId: String,
        effectiveQuality: String,
        effectiveLanguage: String,
        effectiveAudioOnly: Boolean,
        httpClient: OkHttpClient,
        shouldStopLive: () -> Boolean,
        onProgress: suspend (DashProgress) -> Unit,
        onMuxing: suspend () -> Unit,
        onStageProgress: ((stage: TransferStage, processedBytes: Long, totalBytes: Long, percent: Int?) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): DashMuxResult {
        var currentParsed = initialParsed
        var activeMpdUrl = initialParsed.locationUrl.ifBlank { mpdUrl }
        val seenVideoKeys = LinkedHashSet<String>()
        val seenAudioKeys = LinkedHashSet<String>()
        val savedVideoFiles = mutableListOf<File>()
        val savedAudioFiles = mutableListOf<File>()
        var nextVideoSeq = 0
        var nextAudioSeq = 0
        var totalBytes = 0L
        var lastDiskCheckBytes = 0L
        var recordedDurationSec = 0.0
        var videoMime = ""
        var audioMime = ""
        var initVideoFile: File? = null
        var initAudioFile: File? = null
        var consecutiveErrors = 0

        val seenVideoFile = File(workDir, "seen_video.txt")
        val seenAudioFile = File(workDir, "seen_audio.txt")
        if (seenVideoFile.exists()) {
            runCatching { seenVideoFile.readLines().filter { it.isNotBlank() }.forEach { seenVideoKeys.add(it) } }
        }
        if (seenAudioFile.exists()) {
            runCatching { seenAudioFile.readLines().filter { it.isNotBlank() }.forEach { seenAudioKeys.add(it) } }
        }

        // Recover any previously recorded live segments in workDir if present
        workDir.listFiles()?.sortedBy { it.name }?.forEach { f ->
            when {
                f.name == "init_video.bin" && f.length() > 0L -> {
                    initVideoFile = f
                    totalBytes += f.length()
                }
                f.name == "init_audio.bin" && f.length() > 0L -> {
                    initAudioFile = f
                    totalBytes += f.length()
                }
                f.name.startsWith("vseg_") && f.name.endsWith(".bin") && f.length() > 0L -> {
                    savedVideoFiles.add(f)
                    totalBytes += f.length()
                    nextVideoSeq++
                }
                f.name.startsWith("aseg_") && f.name.endsWith(".bin") && f.length() > 0L -> {
                    savedAudioFiles.add(f)
                    totalBytes += f.length()
                    nextAudioSeq++
                }
            }
        }

        while (!shouldStopLive()) {
            coroutineContext.ensureActive()
            val vRep = if (effectiveAudioOnly && currentParsed.audioRepresentations.isNotEmpty()) null
            else currentParsed.videoRepresentations.firstOrNull { it.id == videoRepId }
                ?: DashManifestParser.selectVideoRepresentation(currentParsed.videoRepresentations, effectiveQuality)
            val aRep = currentParsed.audioRepresentations.firstOrNull { it.id == audioRepId }
                ?: DashManifestParser.selectAudioRepresentation(currentParsed.audioRepresentations, effectiveLanguage)

            if (vRep != null && videoMime.isBlank()) videoMime = vRep.mimeType
            if (aRep != null && audioMime.isBlank()) audioMime = aRep.mimeType

            if (initVideoFile == null && vRep?.initUrl != null) {
                initVideoFile = runCatching {
                    downloadInitSegment(vRep.initUrl, vRep.initRangeHeader, headers, File(workDir, "init_video.bin"), httpClient)
                }.getOrNull()
                initVideoFile?.let { totalBytes += it.length() }
            }
            if (initAudioFile == null && aRep?.initUrl != null) {
                initAudioFile = runCatching {
                    downloadInitSegment(aRep.initUrl, aRep.initRangeHeader, headers, File(workDir, "init_audio.bin"), httpClient)
                }.getOrNull()
                initAudioFile?.let { totalBytes += it.length() }
            }

            var fetchedAny = false
            vRep?.segments?.forEach { seg ->
                if (shouldStopLive()) return@forEach
                val key = canonicalSegmentKey(seg.url, seg.byteRangeHeader)
                if (!seenVideoKeys.add(key)) return@forEach
                val dest = File(workDir, "vseg_%05d.bin".format(nextVideoSeq))
                val tmp = File(workDir, "vseg_%05d.tmp".format(nextVideoSeq))
                val written = streamSegmentWithRetry(seg.url, headers, seg.byteRangeHeader, tmp, retries = 3, httpClient = httpClient)
                if (written != null && written > 0L) {
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true, bufferSize = 65536)
                        tmp.delete()
                    }
                    savedVideoFiles.add(dest)
                    nextVideoSeq++
                    totalBytes += written
                    if (totalBytes - lastDiskCheckBytes >= 32L * 1024L * 1024L) {
                        lastDiskCheckBytes = totalBytes
                        ensureEnoughDiskSpace(workDir, maxOf(32L * 1024L * 1024L, written * 8L))
                    }
                    recordedDurationSec += seg.durationSec.coerceAtLeast(0.0)
                    fetchedAny = true
                    consecutiveErrors = 0
                    onProgress(
                        DashProgress(
                            completedSegments = savedVideoFiles.size + savedAudioFiles.size,
                            totalSegments = -1,
                            downloadedBytes = totalBytes,
                            estimatedTotalBytes = -1L,
                            isLive = true,
                            recordedDurationSec = recordedDurationSec
                        )
                    )
                } else {
                    seenVideoKeys.remove(key)
                    runCatching { tmp.delete() }
                }
            }

            aRep?.segments?.forEach { seg ->
                if (shouldStopLive()) return@forEach
                val key = canonicalSegmentKey(seg.url, seg.byteRangeHeader)
                if (!seenAudioKeys.add(key)) return@forEach
                val dest = File(workDir, "aseg_%05d.bin".format(nextAudioSeq))
                val tmp = File(workDir, "aseg_%05d.tmp".format(nextAudioSeq))
                val written = streamSegmentWithRetry(seg.url, headers, seg.byteRangeHeader, tmp, retries = 3, httpClient = httpClient)
                if (written != null && written > 0L) {
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true, bufferSize = 65536)
                        tmp.delete()
                    }
                    savedAudioFiles.add(dest)
                    nextAudioSeq++
                    totalBytes += written
                    if (totalBytes - lastDiskCheckBytes >= 32L * 1024L * 1024L) {
                        lastDiskCheckBytes = totalBytes
                        ensureEnoughDiskSpace(workDir, maxOf(32L * 1024L * 1024L, written * 8L))
                    }
                    if (vRep == null) recordedDurationSec += seg.durationSec.coerceAtLeast(0.0)
                    fetchedAny = true
                    consecutiveErrors = 0
                    onProgress(
                        DashProgress(
                            completedSegments = savedVideoFiles.size + savedAudioFiles.size,
                            totalSegments = -1,
                            downloadedBytes = totalBytes,
                            estimatedTotalBytes = -1L,
                            isLive = true,
                            recordedDurationSec = recordedDurationSec
                        )
                    )
                } else {
                    seenAudioKeys.remove(key)
                    runCatching { tmp.delete() }
                }
            }

            // Cap seen sets on very long live streams to keep RAM flat on low-end devices
            trimSetIfNeeded(seenVideoKeys, 2000)
            trimSetIfNeeded(seenAudioKeys, 2000)
            if (fetchedAny) {
                runCatching { seenVideoFile.writeText(seenVideoKeys.joinToString("\n")) }
                runCatching { seenAudioFile.writeText(seenAudioKeys.joinToString("\n")) }
            }

            if (shouldStopLive()) break
            if (!currentParsed.isLive) break // Stream switched to static/ended!

            val refreshDelayMs = (currentParsed.minUpdatePeriodSec * 1000.0).toLong().coerceIn(1500L, 10_000L)
            delayWithStopCheck(refreshDelayMs, shouldStopLive)
            if (shouldStopLive()) break

            val refreshUrl = currentParsed.locationUrl.ifBlank { activeMpdUrl }
            val refreshedXml = fetchText(refreshUrl, headers, httpClient)
            if (refreshedXml == null || !refreshedXml.contains("<MPD", ignoreCase = true)) {
                consecutiveErrors++
                if (!fetchedAny && consecutiveErrors >= 10) {
                    // Preserve what was already recorded if stream dropped permanently
                    if (savedVideoFiles.isNotEmpty() || savedAudioFiles.isNotEmpty()) break
                    throw IllegalStateException("Live DASH stream disconnected before any segments were saved.")
                }
                delayWithStopCheck((1500L * consecutiveErrors).coerceAtMost(8_000L), shouldStopLive)
                continue
            }
            consecutiveErrors = 0
            currentParsed = DashManifestParser.parse(refreshUrl, refreshedXml)
            if (currentParsed.locationUrl.isNotBlank()) activeMpdUrl = currentParsed.locationUrl
        }

        if (savedVideoFiles.isEmpty() && savedAudioFiles.isEmpty()) {
            throw IllegalStateException("No segments were recorded from live DASH stream.")
        }

        ensureEnoughDiskSpace(workDir, totalBytes * 2L + 16L * 1024L * 1024L)
        onMuxing()

        return finalizeTracks(
            workDir = workDir,
            outputBaseFile = outputBaseFile,
            initVideoFile = initVideoFile,
            videoFiles = savedVideoFiles,
            videoMime = videoMime,
            initAudioFile = initAudioFile,
            audioFiles = savedAudioFiles,
            audioMime = audioMime,
            audioOnly = effectiveAudioOnly,
            isLiveRecording = true,
            recordedDurationSec = recordedDurationSec,
            onStageProgress = onStageProgress,
            isCancelled = isCancelled
        )
    }

    private suspend fun finalizeTracks(
        workDir: File,
        outputBaseFile: File,
        initVideoFile: File?,
        videoFiles: List<File>,
        videoMime: String,
        initAudioFile: File?,
        audioFiles: List<File>,
        audioMime: String,
        audioOnly: Boolean,
        isLiveRecording: Boolean,
        recordedDurationSec: Double,
        onStageProgress: ((stage: TransferStage, processedBytes: Long, totalBytes: Long, percent: Int?) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): DashMuxResult = MediaMergeCoordinator.withMergePermit {
        val isVideoWebm = videoMime.contains("webm", ignoreCase = true)
        val isAudioWebm = audioMime.contains("webm", ignoreCase = true)
        val totalSegBytes = (if (initVideoFile?.exists() == true) initVideoFile.length() else 0L) +
            (if (initAudioFile?.exists() == true) initAudioFile.length() else 0L) +
            videoFiles.sumOf { if (it.exists()) it.length().coerceAtLeast(0L) else 0L } +
            audioFiles.sumOf { if (it.exists()) it.length().coerceAtLeast(0L) else 0L }
        var assembledBase = 0L

        var combinedVideo: File? = null
        var combinedAudio: File? = null
        try {
            if (videoFiles.isNotEmpty()) {
                val ext = if (isVideoWebm) "webm" else "mp4"
                val out = File(workDir, "combined_video.$ext")
                val written = StreamContainerMuxer.concatenateFilesStreaming(
                    initFile = initVideoFile,
                    segmentFiles = videoFiles,
                    outputFile = out,
                    onProgress = { processed, _ ->
                        val pct = if (totalSegBytes > 0L) (((assembledBase + processed) * 100L) / totalSegBytes).toInt().coerceIn(0, 99) else null
                        onStageProgress?.invoke(TransferStage.ASSEMBLING, assembledBase + processed, totalSegBytes, pct)
                    },
                    isCancelled = isCancelled
                )
                assembledBase += written
                combinedVideo = out
            }

            if (audioFiles.isNotEmpty()) {
                val ext = if (isAudioWebm) "webm" else "m4a"
                val out = File(workDir, "combined_audio.$ext")
                StreamContainerMuxer.concatenateFilesStreaming(
                    initFile = initAudioFile,
                    segmentFiles = audioFiles,
                    outputFile = out,
                    onProgress = { processed, _ ->
                        val pct = if (totalSegBytes > 0L) (((assembledBase + processed) * 100L) / totalSegBytes).toInt().coerceIn(0, 99) else null
                        onStageProgress?.invoke(TransferStage.ASSEMBLING, assembledBase + processed, totalSegBytes, pct)
                    },
                    isCancelled = isCancelled
                )
                combinedAudio = out
            }

            if (isCancelled()) throw CancellationException("DASH merge cancelled")

            val parent = outputBaseFile.parentFile ?: workDir
            val stem = outputBaseFile.nameWithoutExtension

            val result = when {
                combinedVideo != null && combinedAudio != null -> {
                    val targetContainer = if (isVideoWebm && isAudioWebm) {
                        StreamContainerMuxer.MuxContainer.WEBM
                    } else {
                        StreamContainerMuxer.MuxContainer.MP4
                    }
                    val dst = File(parent, "$stem.${targetContainer.extension}")
                    val muxOutcome = StreamContainerMuxer.remuxTracks(
                        inputFiles = listOf(combinedVideo, combinedAudio),
                        outputFile = dst,
                        audioOnly = false,
                        onProgress = onStageProgress,
                        isCancelled = isCancelled
                    )
                    if (!muxOutcome.success || !dst.exists() || dst.length() <= 0L) {
                        throw IllegalStateException(
                            muxOutcome.errorMessage
                                ?: "Failed to merge DASH video and audio tracks. Segments preserved — tap Resume to retry."
                        )
                    }
                    DashMuxResult(
                        file = dst,
                        extension = muxOutcome.container.extension,
                        mimeType = muxOutcome.container.mimeType,
                        isLiveRecording = isLiveRecording,
                        recordedDurationSec = recordedDurationSec
                    )
                }
                combinedVideo != null -> {
                    val ext = if (isVideoWebm) "webm" else "mp4"
                    val mime = if (isVideoWebm) "video/webm" else "video/mp4"
                    val dst = File(parent, "$stem.$ext")
                    if (!StreamContainerMuxer.replaceFileSafely(combinedVideo, dst)) {
                        throw IllegalStateException("Failed to finalize DASH video output. Segments preserved.")
                    }
                    DashMuxResult(dst, ext, mime, isLiveRecording, recordedDurationSec)
                }
                combinedAudio != null -> {
                    val ext = if (isAudioWebm) "webm" else "m4a"
                    val mime = if (isAudioWebm) "audio/webm" else "audio/mp4"
                    val dst = File(parent, "$stem.$ext")
                    if (!StreamContainerMuxer.replaceFileSafely(combinedAudio, dst)) {
                        throw IllegalStateException("Failed to finalize DASH audio output. Segments preserved.")
                    }
                    DashMuxResult(dst, ext, mime, isLiveRecording, recordedDurationSec)
                }
                else -> throw IllegalStateException("No DASH media tracks available to finalize.")
            }
            if (!StreamContainerMuxer.isPlausibleMediaOutput(result.file, "out.${result.extension}")) {
                throw IllegalStateException("Merged DASH output failed validation. Original segments preserved — tap Resume to retry.")
            }
            result
        } finally {
            runCatching { combinedVideo?.delete() }
            runCatching { combinedAudio?.delete() }
        }
    }

    private suspend fun delayWithStopCheck(totalMs: Long, shouldStop: () -> Boolean) {
        var remaining = totalMs
        while (remaining > 0L && !shouldStop()) {
            coroutineContext.ensureActive()
            val slice = minOf(remaining, 250L)
            delay(slice)
            remaining -= slice
        }
    }

    private fun trimSetIfNeeded(set: LinkedHashSet<String>, maxSize: Int) {
        val it = set.iterator()
        while (set.size > maxSize && it.hasNext()) {
            it.next()
            it.remove()
        }
    }

    private suspend fun downloadInitSegment(
        url: String,
        rangeHeader: String?,
        headers: Map<String, String>,
        dest: File,
        httpClient: OkHttpClient
    ): File {
        if (dest.exists() && dest.length() > 0L) return dest
        val tmp = File(dest.parentFile ?: File("."), "${dest.name}.tmp")
        val written = streamSegmentWithRetry(url, headers, rangeHeader, tmp, retries = 4, httpClient = httpClient)
            ?: throw IllegalStateException("Failed downloading DASH initialization segment.")
        if (written <= 0L) throw IllegalStateException("DASH initialization segment was empty.")
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true, bufferSize = 65536)
            tmp.delete()
        }
        return dest
    }

    private suspend fun streamSegmentWithRetry(
        url: String,
        headers: Map<String, String>,
        byteRangeHeader: String?,
        destTmp: File,
        retries: Int,
        httpClient: OkHttpClient
    ): Long? {
        val parentJob = coroutineContext[Job]
        repeat(retries) { attempt ->
            coroutineContext.ensureActive()
            val outcome = streamToFile(url, headers, byteRangeHeader, destTmp, httpClient, parentJob)
            if (outcome.writtenBytes != null) return outcome.writtenBytes
            runCatching { destTmp.delete() }
            if (!outcome.retryable) return null
            if (attempt < retries - 1) {
                val backoffMs = MediaMergeCoordinator.computeRetryBackoffMs(
                    attempt = attempt,
                    retryAfterMs = outcome.retryAfterMs,
                    baseMs = 350L,
                    maxMs = 6_000L
                )
                delay(backoffMs)
            }
        }
        return null
    }

    private data class AttemptOutcome(
        val writtenBytes: Long?,
        val retryable: Boolean = true,
        val retryAfterMs: Long? = null
    )

    private fun streamToFile(
        url: String,
        headers: Map<String, String>,
        byteRangeHeader: String?,
        destTmp: File,
        httpClient: OkHttpClient,
        parentJob: Job?
    ): AttemptOutcome {
        val b = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> if (v.isNotBlank()) b.header(k, v) }
        b.header("Accept-Encoding", "identity")
        if (!byteRangeHeader.isNullOrBlank()) b.header("Range", byteRangeHeader)
        val call = httpClient.newCall(b.build())
        val cancelHandle = parentJob?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { call.cancel() }
        }
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    val transient = resp.code == 408 || resp.code == 429 || resp.code in 500..504
                    val retryAfter = DownloadHelpers.parseRetryAfterMillis(resp.header("Retry-After"), maxMs = 8_000L)
                    return@use AttemptOutcome(null, retryable = transient, retryAfterMs = retryAfter)
                }
                val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                if (ct.contains("text/html")) {
                    return@use AttemptOutcome(null, retryable = false)
                }
                val expectedLen = if (byteRangeHeader.isNullOrBlank()) {
                    resp.header("Content-Length")?.toLongOrNull() ?: -1L
                } else -1L
                val stream = resp.body?.byteStream() ?: return@use AttemptOutcome(null, retryable = true)
                var totalWritten = 0L
                val buf = ByteArray(64 * 1024)
                var checkedFirstChunk = false
                BufferedOutputStream(FileOutputStream(destTmp), 256 * 1024).use { out ->
                    try {
                        stream.use { input ->
                            while (true) {
                                if (parentJob?.isActive == false) throw CancellationException("DASH segment cancelled")
                                val read = input.read(buf)
                                if (read == -1) break
                                if (!checkedFirstChunk) {
                                    checkedFirstChunk = true
                                    if (looksLikeHtmlResponse(buf, read)) {
                                        runCatching { destTmp.delete() }
                                        return@use AttemptOutcome(null, retryable = false)
                                    }
                                }
                                out.write(buf, 0, read)
                                totalWritten += read
                            }
                        }
                    } finally {
                        runCatching { out.flush() }
                    }
                }
                if (totalWritten <= 0L || (expectedLen > 0L && totalWritten < expectedLen)) {
                    runCatching { destTmp.delete() }
                    return@use AttemptOutcome(null, retryable = true)
                }
                AttemptOutcome(totalWritten, retryable = true)
            }
        } catch (ce: CancellationException) {
            runCatching { destTmp.delete() }
            throw ce
        } catch (e: Exception) {
            runCatching { destTmp.delete() }
            if (parentJob?.isActive == false) throw CancellationException("DASH segment cancelled")
            val msg = e.message.orEmpty()
            if (msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space left", ignoreCase = true)) {
                throw e
            }
            AttemptOutcome(null, retryable = true)
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun looksLikeHtmlResponse(bytes: ByteArray, length: Int): Boolean {
        if (length <= 0) return false
        val sample = String(bytes, 0, minOf(length, 512), Charsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            .lowercase()
        return sample.startsWith("<!doctype html") ||
            sample.startsWith("<html") ||
            sample.startsWith("<head") ||
            sample.startsWith("<body")
    }

    private suspend fun fetchText(url: String, headers: Map<String, String>, httpClient: OkHttpClient): String? {
        val parentJob = coroutineContext[Job]
        repeat(3) { attempt ->
            coroutineContext.ensureActive()
            var retryDelayMs = -1L
            val b = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> if (v.isNotBlank()) b.header(k, v) }
            b.header("Accept-Encoding", "identity")
            val call = httpClient.newCall(b.build())
            val cancelHandle = parentJob?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { call.cancel() }
            }
            try {
                call.execute().use { resp ->
                    when {
                        resp.isSuccessful -> return resp.body?.string()
                        resp.code == 408 || resp.code == 429 || resp.code in 500..504 -> {
                            val retryAfter = DownloadHelpers.parseRetryAfterMillis(resp.header("Retry-After"), maxMs = 8_000L)
                            retryDelayMs = MediaMergeCoordinator.computeRetryBackoffMs(attempt, retryAfterMs = retryAfter, baseMs = 400L, maxMs = 8_000L)
                        }
                        else -> return null
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (parentJob?.isActive == false) throw CancellationException("DASH manifest fetch cancelled")
                retryDelayMs = MediaMergeCoordinator.computeRetryBackoffMs(attempt, baseMs = 350L, maxMs = 4_000L)
            } finally {
                cancelHandle?.dispose()
            }
            if (retryDelayMs < 0L) return null
            if (attempt < 2) delay(retryDelayMs)
        }
        return null
    }

    private fun ensureEnoughDiskSpace(dir: File, requiredBytes: Long) {
        if (requiredBytes <= 0L) return
        runCatching {
            val stats = StatFs(dir.absolutePath)
            val available = stats.availableBytes
            if (available in 1 until requiredBytes) {
                val neededMb = (requiredBytes / (1024L * 1024L)).coerceAtLeast(1L)
                val availMb = (available / (1024L * 1024L)).coerceAtLeast(0L)
                throw IllegalStateException("Not enough storage to finalize DASH video (need ~${neededMb} MB free, have ${availMb} MB). Segments preserved.")
            }
        }.onFailure { err ->
            if (err is IllegalStateException && err.message.orEmpty().contains("Not enough storage")) {
                throw err
            }
        }
    }

    private fun sanitizeHeaders(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val blocked = setOf(
            "host", "range", "if-range", "if-modified-since", "if-none-match",
            "accept-encoding", "content-length", "connection", "upgrade",
            "transfer-encoding", "keep-alive", "te", "trailer"
        )
        val cleaned = buildMap {
            raw.forEach { (k, v) ->
                val lower = k.trim().lowercase()
                if (v.isNotBlank() && lower !in blocked && !lower.startsWith("sec-fetch-")) {
                    put(k.trim(), v.trim())
                }
            }
        }.toMutableMap()
        if (cleaned.keys.none { it.equals("Origin", ignoreCase = true) }) {
            val ref = cleaned.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
            DownloadHelpers.deriveOrigin(ref)?.let { cleaned["Origin"] = it }
        }
        return cleaned
    }

    private fun canonicalSegmentKey(rawUrl: String, byteRangeHeader: String?): String {
        val base = runCatching {
            val uri = URI(rawUrl)
            val path = uri.rawPath ?: rawUrl.substringBefore('?')
            val query = uri.rawQuery.orEmpty()
            val stableParams = if (query.isBlank()) "" else {
                query.split('&')
                    .filter { part ->
                        val key = part.substringBefore('=').lowercase()
                        key.isNotBlank() && key !in VOLATILE_TOKEN_PARAMS
                    }
                    .sorted()
                    .joinToString("&")
            }
            if (stableParams.isEmpty()) path else "$path?$stableParams"
        }.getOrDefault(rawUrl.substringBefore('?'))
        return if (byteRangeHeader.isNullOrBlank()) base else "$base|$byteRangeHeader"
    }

    private fun readManifest(workDir: File): PinnedDashManifest? = runCatching {
        val file = File(workDir, MANIFEST_FILE_NAME)
        if (!file.exists() || file.length() <= 0L) return null
        val json = JSONObject(file.readText(Charsets.UTF_8))
        val vArr = json.optJSONArray("videoKeys") ?: JSONArray()
        val aArr = json.optJSONArray("audioKeys") ?: JSONArray()
        PinnedDashManifest(
            mpdUrl = json.optString("mpdUrl"),
            preferredQuality = json.optString("preferredQuality"),
            preferredLanguage = json.optString("preferredLanguage"),
            audioOnly = json.optBoolean("audioOnly", false),
            videoRepId = json.optString("videoRepId"),
            audioRepId = json.optString("audioRepId"),
            videoKeys = List(vArr.length()) { vArr.optString(it) },
            audioKeys = List(aArr.length()) { aArr.optString(it) }
        )
    }.getOrNull()

    private fun writeManifest(workDir: File, manifest: PinnedDashManifest) {
        runCatching {
            val json = JSONObject().apply {
                put("mpdUrl", manifest.mpdUrl)
                put("preferredQuality", manifest.preferredQuality)
                put("preferredLanguage", manifest.preferredLanguage)
                put("audioOnly", manifest.audioOnly)
                put("videoRepId", manifest.videoRepId)
                put("audioRepId", manifest.audioRepId)
                put("videoKeys", JSONArray(manifest.videoKeys))
                put("audioKeys", JSONArray(manifest.audioKeys))
            }
            val tmp = File(workDir, "$MANIFEST_FILE_NAME.tmp")
            val dst = File(workDir, MANIFEST_FILE_NAME)
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        internal const val MANIFEST_FILE_NAME = "dash_manifest.json"
        private val VOLATILE_TOKEN_PARAMS = setOf(
            "token", "sig", "signature", "exp", "expires", "expire",
            "hdnts", "hdnea", "policy", "key-pair-id", "hmac", "auth",
            "x-amz-signature", "x-amz-credential", "x-amz-date", "x-amz-expires",
            "x-amz-security-token", "md5", "e", "s", "t", "hash"
        )

        fun computeDownloadedBytes(workDir: File): Long {
            if (!workDir.exists() || !workDir.isDirectory) return 0L
            return workDir.listFiles()?.sumOf { f ->
                if (f.isFile && (
                        ((f.name.startsWith("vseg_") || f.name.startsWith("aseg_")) && f.name.endsWith(".bin")) ||
                            (f.name.startsWith("init_") && f.name.endsWith(".bin"))
                        )
                ) {
                    f.length().coerceAtLeast(0L)
                } else 0L
            } ?: 0L
        }
    }
}
