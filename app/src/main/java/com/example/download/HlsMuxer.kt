package com.example.download

import android.os.StatFs
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

class HlsMuxer(
    private val clientProvider: () -> OkHttpClient
) {
    @Volatile
    private var lowMemory: Boolean = false

    fun withLowMemory(enabled: Boolean): HlsMuxer = apply {
        lowMemory = enabled
    }
    data class HlsProgress(
        val completedSegments: Int,
        val totalSegments: Int,
        val downloadedBytes: Long,
        val estimatedTotalBytes: Long,
        val isLive: Boolean = false,
        val recordedDurationSec: Double = 0.0
    )

    data class MuxResult(
        val file: File,
        val isMp4Container: Boolean,
        val isAudioOnly: Boolean = false,
        val extension: String = if (isMp4Container) (if (isAudioOnly) "m4a" else "mp4") else "ts",
        val mimeType: String = if (isMp4Container) (if (isAudioOnly) "audio/mp4" else "video/mp4") else "video/mp2t",
        val isLiveRecording: Boolean = false,
        val recordedDurationSec: Double = 0.0
    )

    private data class ResolvedPlaylists(
        val videoPlaylistUrl: String,
        val videoPlaylistText: String,
        val audioPlaylistUrl: String? = null
    )

    private data class SegmentTask(
        val index: Int,
        val url: String,
        val byteRangeHeader: String? = null,
        val keyUrl: String? = null,
        val keyIv: ByteArray? = null,
        val durationSec: Double = 0.0,
        val initMapUrl: String? = null,
        val initMapRangeHeader: String? = null,
        val discontinuityBefore: Boolean = false
    )

    suspend fun downloadAndMuxToMp4(
        playlistUrl: String,
        headers: Map<String, String>,
        workDir: File,
        outputFile: File,
        preferredQuality: String,
        concurrency: Int,
        httpClient: OkHttpClient = clientProvider(),
        audioOnly: Boolean = false,
        preferredLanguage: String = "",
        onLiveDetected: suspend () -> Unit = {},
        shouldStopLive: () -> Boolean = { false },
        onProgress: suspend (HlsProgress) -> Unit,
        onMuxing: suspend () -> Unit,
        onStageProgress: ((stage: TransferStage, processedBytes: Long, totalBytes: Long, percent: Int?) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): MuxResult = withContext(Dispatchers.IO) {
        if (!workDir.exists()) workDir.mkdirs()

        val existingManifest = readManifest(workDir)
        val effectiveQuality = existingManifest?.preferredQuality?.takeIf { it.isNotBlank() } ?: preferredQuality
        val effectiveLanguage = existingManifest?.preferredLanguage?.takeIf { it.isNotBlank() } ?: preferredLanguage
        val effectiveAudioOnly = existingManifest?.audioOnly ?: audioOnly
        val cleanHeaders = sanitizeHeaders(headers)

        val resolved = resolvePinnedOrFreshPlaylists(
            playlistUrl = playlistUrl,
            headers = cleanHeaders,
            preferredQuality = effectiveQuality,
            preferredLanguage = effectiveLanguage,
            preferLowestForAudio = effectiveAudioOnly,
            existingManifest = existingManifest,
            httpClient = httpClient
        )
        val audioPlaylistText = resolved.audioPlaylistUrl?.let { fetchText(it, cleanHeaders, httpClient) }
        val isLiveStream = !resolved.videoPlaylistText.contains("#EXT-X-ENDLIST", ignoreCase = true)

        if (isLiveStream) {
            onLiveDetected()
            return@withContext recordLiveHls(
                headers = cleanHeaders,
                workDir = workDir,
                outputFile = outputFile,
                videoPlaylistUrl = resolved.videoPlaylistUrl,
                initialVideoText = resolved.videoPlaylistText,
                audioPlaylistUrl = resolved.audioPlaylistUrl,
                initialAudioText = audioPlaylistText,
                effectiveAudioOnly = effectiveAudioOnly,
                httpClient = httpClient,
                shouldStopLive = shouldStopLive,
                onProgress = onProgress,
                onMuxing = onMuxing,
                onStageProgress = onStageProgress,
                isCancelled = isCancelled
            )
        }

        val audioSegments = if (resolved.audioPlaylistUrl != null && !audioPlaylistText.isNullOrBlank()) {
            parseSegments(resolved.audioPlaylistUrl, audioPlaylistText)
        } else {
            emptyList()
        }

        val downloadAudioOnlyStream = effectiveAudioOnly && audioSegments.isNotEmpty()
        val videoSegments = if (downloadAudioOnlyStream) {
            emptyList()
        } else {
            parseSegments(resolved.videoPlaylistUrl, resolved.videoPlaylistText).also {
                if (it.isEmpty()) throw IllegalStateException("No segments found in HLS playlist")
            }
        }

        val videoKeys = videoSegments.map { canonicalSegmentKey(it.url, it.byteRangeHeader) }
        val audioKeys = audioSegments.map { canonicalSegmentKey(it.url, it.byteRangeHeader) }
        val manifestMismatch = existingManifest != null && (
            existingManifest.audioOnly != downloadAudioOnlyStream ||
                (existingManifest.videoKeys.isNotEmpty() && existingManifest.videoKeys != videoKeys) ||
                (existingManifest.audioKeys.isNotEmpty() && existingManifest.audioKeys != audioKeys)
            )
        if (manifestMismatch) {
            // Segment numbering or quality no longer matches the previously saved segments.
            // Clear stale segment/init files so tracks from different playlists are never mixed.
            workDir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".bin") || f.name.endsWith(".tmp") || f.name.startsWith("init_"))) {
                    runCatching { f.delete() }
                }
            }
        }
        writeManifest(
            workDir,
            PinnedManifest(
                playlistUrl = playlistUrl,
                videoPlaylistUrl = resolved.videoPlaylistUrl,
                audioPlaylistUrl = resolved.audioPlaylistUrl,
                preferredQuality = effectiveQuality,
                preferredLanguage = effectiveLanguage,
                audioOnly = downloadAudioOnlyStream,
                videoKeys = videoKeys,
                audioKeys = audioKeys
            )
        )

        val videoMapFile = if (!downloadAudioOnlyStream) {
            downloadInitMapIfPresent(
                baseUrl = resolved.videoPlaylistUrl,
                playlistText = resolved.videoPlaylistText,
                headers = cleanHeaders,
                outFile = File(workDir, "init_video.mp4"),
                httpClient = httpClient
            )
        } else null

        val audioMapFile = if (resolved.audioPlaylistUrl != null && !audioPlaylistText.isNullOrBlank()) {
            downloadInitMapIfPresent(
                baseUrl = resolved.audioPlaylistUrl,
                playlistText = audioPlaylistText,
                headers = cleanHeaders,
                outFile = File(workDir, "init_audio.mp4"),
                httpClient = httpClient
            )
        } else null

        val keyCache = HashMap<String, ByteArray>()
        val pendingKeyUrls = LinkedHashSet<String>()
        videoSegments.forEach { seg ->
            val k = seg.keyUrl ?: return@forEach
            val f = File(workDir, "vseg_%05d.bin".format(seg.index))
            if (!(f.exists() && f.length() > 0L)) pendingKeyUrls.add(k)
        }
        audioSegments.forEach { seg ->
            val k = seg.keyUrl ?: return@forEach
            val f = File(workDir, "aseg_%05d.bin".format(seg.index))
            if (!(f.exists() && f.length() > 0L)) pendingKeyUrls.add(k)
        }
        pendingKeyUrls.forEach { kUrl ->
            if (DownloadHelpers.isDisallowedPlaylistSubUrl(kUrl, playlistUrl)) {
                throw IllegalStateException("Blocked unsafe HLS key URL")
            }
            val key = fetchBytes(kUrl, cleanHeaders, httpClient)
                ?: throw IllegalStateException("Failed to fetch HLS encryption key")
            if (key.size != 16) {
                throw IllegalStateException("Invalid HLS AES-128 key length (${key.size} bytes)")
            }
            keyCache[kUrl] = key
        }

        val totalCount = videoSegments.size + audioSegments.size
        val completedCount = AtomicLong(0L)
        val downloadedBytes = AtomicLong(0L)

        // Clean up orphaned .tmp files from prior interrupted runs before scanning completed segments
        workDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".tmp")) {
                runCatching { f.delete() }
            }
        }

        // Pre-account already downloaded segments for pause/resume support
        videoSegments.forEach { seg ->
            val segFile = File(workDir, "vseg_%05d.bin".format(seg.index))
            if (segFile.exists() && segFile.length() > 0L) {
                completedCount.incrementAndGet()
                downloadedBytes.addAndGet(segFile.length())
            }
        }
        audioSegments.forEach { seg ->
            val segFile = File(workDir, "aseg_%05d.bin".format(seg.index))
            if (segFile.exists() && segFile.length() > 0L) {
                completedCount.incrementAndGet()
                downloadedBytes.addAndGet(segFile.length())
            }
        }

        // Match Maglev budget-phone discipline: halve parallel segment memory pressure on low-RAM phones.
        val maxWorkers = if (lowMemory) concurrency.coerceIn(1, 2) else concurrency.coerceIn(1, 8)
        val lastEmitMs = AtomicLong(0L)

        val initDone = completedCount.get().toInt()
        val initBytes = downloadedBytes.get()
        val initAvg = if (initDone > 0) initBytes / initDone else 450_000L
        val initEstTotal = (initAvg * totalCount).coerceAtLeast(initBytes)
        onProgress(HlsProgress(initDone, totalCount, initBytes, initEstTotal))

        suspend fun downloadSegmentList(segments: List<SegmentTask>, prefix: String) = coroutineScope {
            val pending = segments.filter { seg ->
                val segFile = File(workDir, "${prefix}_%05d.bin".format(seg.index))
                !(segFile.exists() && segFile.length() > 0L)
            }
            if (pending.isEmpty()) return@coroutineScope
            val workerCount = minOf(maxWorkers, pending.size)
            val nextIdx = AtomicInteger(0)
            val workers = (0 until workerCount).map {
                launch {
                    while (true) {
                        coroutineContext.ensureActive()
                        if (isCancelled()) throw CancellationException("HLS download cancelled")
                        val i = nextIdx.getAndIncrement()
                        if (i >= pending.size) break
                        val seg = pending[i]
                        val segFile = File(workDir, "${prefix}_%05d.bin".format(seg.index))
                        if (segFile.exists() && segFile.length() > 0L) continue
                        if (DownloadHelpers.isDisallowedPlaylistSubUrl(seg.url, playlistUrl)) {
                            throw IllegalStateException("Blocked unsafe HLS segment URL")
                        }
                        val tmp = File(workDir, "${prefix}_%05d.tmp".format(seg.index))
                        val keyBytes = seg.keyUrl?.let { keyCache[it] ?: throw IllegalStateException("Missing AES-128 key") }
                        val iv = if (keyBytes != null) (seg.keyIv ?: defaultSequenceIv(seg.index)) else null
                        val writtenBytes = streamSegmentWithRetry(
                            url = seg.url,
                            headers = cleanHeaders,
                            byteRangeHeader = seg.byteRangeHeader,
                            destTmp = tmp,
                            aesKey = keyBytes,
                            aesIv = iv,
                            retries = 4,
                            httpClient = httpClient
                        ) ?: throw IllegalStateException("Failed downloading segment ${seg.index}")

                        if (!StreamContainerMuxer.replaceFileSafely(tmp, segFile)) {
                            runCatching { tmp.delete() }
                            throw IllegalStateException("Failed finalizing HLS segment ${seg.index}")
                        }

                        val done = completedCount.incrementAndGet().toInt()
                        val bytes = downloadedBytes.addAndGet(writtenBytes)
                        if (done % 10 == 0) {
                            ensureEnoughDiskSpace(workDir, maxOf(32L * 1024L * 1024L, writtenBytes * 8L))
                        }
                        val now = System.currentTimeMillis()
                        val prev = lastEmitMs.get()
                        if (done == totalCount || (now - prev > 300L && lastEmitMs.compareAndSet(prev, now))) {
                            val avgSegBytes = if (done > 0) bytes / done else 0L
                            val estTotal = (avgSegBytes * totalCount).coerceAtLeast(bytes)
                            onProgress(HlsProgress(done, totalCount, bytes, estTotal))
                        }
                    }
                }
            }
            workers.forEach { it.join() }
        }

        if (videoSegments.isNotEmpty()) {
            downloadSegmentList(videoSegments, "vseg")
        }
        if (audioSegments.isNotEmpty()) {
            downloadSegmentList(audioSegments, "aseg")
        }

        coroutineContext.ensureActive()
        ensureEnoughDiskSpace(workDir, downloadedBytes.get() * 2L + 16L * 1024L * 1024L)
        onMuxing()

        val videoFiles = videoSegments.sortedBy { it.index }.map { File(workDir, "vseg_%05d.bin".format(it.index)) }
        val audioFiles = audioSegments.sortedBy { it.index }.map { File(workDir, "aseg_%05d.bin".format(it.index)) }
        finalizeHlsTracks(
            workDir = workDir,
            outputFile = outputFile,
            videoMapFile = videoMapFile,
            videoFiles = videoFiles,
            audioMapFile = audioMapFile,
            audioFiles = audioFiles,
            downloadAudioOnlyStream = downloadAudioOnlyStream,
            effectiveAudioOnly = effectiveAudioOnly,
            isLiveRecording = false,
            recordedDurationSec = videoSegments.sumOf { it.durationSec }.takeIf { it > 0.0 }
                ?: audioSegments.sumOf { it.durationSec },
            onStageProgress = onStageProgress,
            isCancelled = isCancelled
        )
    }

    private suspend fun recordLiveHls(
        headers: Map<String, String>,
        workDir: File,
        outputFile: File,
        videoPlaylistUrl: String,
        initialVideoText: String,
        audioPlaylistUrl: String?,
        initialAudioText: String?,
        effectiveAudioOnly: Boolean,
        httpClient: OkHttpClient,
        shouldStopLive: () -> Boolean,
        onProgress: suspend (HlsProgress) -> Unit,
        onMuxing: suspend () -> Unit,
        onStageProgress: ((stage: TransferStage, processedBytes: Long, totalBytes: Long, percent: Int?) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): MuxResult {
        var currentVideoText = initialVideoText
        var currentAudioText = initialAudioText
        val keyCache = HashMap<String, ByteArray>()
        val seenVideoKeys = LinkedHashSet<String>()
        val seenAudioKeys = LinkedHashSet<String>()
        val savedVideoFiles = mutableListOf<File>()
        val savedAudioFiles = mutableListOf<File>()
        var nextVideoSeq = 0
        var nextAudioSeq = 0
        var totalBytes = 0L
        var lastDiskCheckBytes = 0L
        var recordedDurationSec = 0.0
        var consecutiveErrors = 0
        var videoMapFile: File? = null
        var audioMapFile: File? = null

        val seenVideoFile = File(workDir, "seen_video.txt")
        val seenAudioFile = File(workDir, "seen_audio.txt")
        if (seenVideoFile.exists()) {
            runCatching { seenVideoFile.readLines().filter { it.isNotBlank() }.forEach { seenVideoKeys.add(it) } }
        }
        if (seenAudioFile.exists()) {
            runCatching { seenAudioFile.readLines().filter { it.isNotBlank() }.forEach { seenAudioKeys.add(it) } }
        }

        // Recover any previously recorded live segments in workDir
        workDir.listFiles()?.sortedBy { it.name }?.forEach { f ->
            when {
                f.name == "init_video.mp4" && f.length() > 0L -> {
                    videoMapFile = f
                    totalBytes += f.length()
                }
                f.name == "init_audio.mp4" && f.length() > 0L -> {
                    audioMapFile = f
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
            val audioSegs = if (!audioPlaylistUrl.isNullOrBlank() && !currentAudioText.isNullOrBlank()) {
                parseSegments(audioPlaylistUrl, currentAudioText)
            } else emptyList()
            val audioOnlyMode = effectiveAudioOnly && audioSegs.isNotEmpty()
            val videoSegs = if (audioOnlyMode) emptyList() else parseSegments(videoPlaylistUrl, currentVideoText)

            if (!audioOnlyMode && videoMapFile == null) {
                videoMapFile = downloadInitMapIfPresent(videoPlaylistUrl, currentVideoText, headers, File(workDir, "init_video.mp4"), httpClient)
                videoMapFile?.let { totalBytes += it.length() }
            }
            if (!audioPlaylistUrl.isNullOrBlank() && !currentAudioText.isNullOrBlank() && audioMapFile == null) {
                audioMapFile = downloadInitMapIfPresent(audioPlaylistUrl, currentAudioText, headers, File(workDir, "init_audio.mp4"), httpClient)
                audioMapFile?.let { totalBytes += it.length() }
            }

            (videoSegs + audioSegs).mapNotNull { it.keyUrl }.distinct().forEach { kUrl ->
                if (!keyCache.containsKey(kUrl)) {
                    val key = fetchBytes(kUrl, headers, httpClient)
                        ?: throw IllegalStateException("Failed to fetch live HLS encryption key")
                    if (key.size != 16) {
                        throw IllegalStateException("Invalid live HLS AES-128 key length (${key.size} bytes)")
                    }
                    keyCache[kUrl] = key
                }
            }

            var fetchedAny = false
            for (seg in videoSegs) {
                if (shouldStopLive()) break
                val key = canonicalSegmentKey(seg.url, seg.byteRangeHeader)
                if (!seenVideoKeys.add(key)) continue
                val dest = File(workDir, "vseg_%05d.bin".format(nextVideoSeq))
                val tmp = File(workDir, "vseg_%05d.tmp".format(nextVideoSeq))
                val kBytes = seg.keyUrl?.let { keyCache[it] }
                val iv = if (kBytes != null) (seg.keyIv ?: defaultSequenceIv(nextVideoSeq)) else null
                val written = streamSegmentWithRetry(seg.url, headers, seg.byteRangeHeader, tmp, kBytes, iv, 3, httpClient)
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
                        HlsProgress(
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

            for (seg in audioSegs) {
                if (shouldStopLive()) break
                val key = canonicalSegmentKey(seg.url, seg.byteRangeHeader)
                if (!seenAudioKeys.add(key)) continue
                val dest = File(workDir, "aseg_%05d.bin".format(nextAudioSeq))
                val tmp = File(workDir, "aseg_%05d.tmp".format(nextAudioSeq))
                val kBytes = seg.keyUrl?.let { keyCache[it] }
                val iv = if (kBytes != null) (seg.keyIv ?: defaultSequenceIv(nextAudioSeq)) else null
                val written = streamSegmentWithRetry(seg.url, headers, seg.byteRangeHeader, tmp, kBytes, iv, 3, httpClient)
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
                    if (videoSegs.isEmpty()) recordedDurationSec += seg.durationSec.coerceAtLeast(0.0)
                    fetchedAny = true
                    consecutiveErrors = 0
                    onProgress(
                        HlsProgress(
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

            trimSetIfNeeded(seenVideoKeys, 2000)
            trimSetIfNeeded(seenAudioKeys, 2000)
            if (fetchedAny) {
                runCatching { seenVideoFile.writeText(seenVideoKeys.joinToString("\n")) }
                runCatching { seenAudioFile.writeText(seenAudioKeys.joinToString("\n")) }
            }

            if (shouldStopLive()) break
            if (currentVideoText.contains("#EXT-X-ENDLIST", ignoreCase = true)) break

            val targetDur = Regex("#EXT-X-TARGETDURATION:([0-9.]+)").find(currentVideoText)
                ?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 4.0
            val delayMs = (targetDur * 500.0).toLong().coerceIn(1500L, 8_000L)
            delayWithStopCheck(delayMs, shouldStopLive)
            if (shouldStopLive()) break

            val refreshedVideo = fetchText(videoPlaylistUrl, headers, httpClient)
            val refreshedAudio = audioPlaylistUrl?.let { fetchText(it, headers, httpClient) }
            if (refreshedVideo == null) {
                consecutiveErrors++
                if (!fetchedAny && consecutiveErrors >= 10) {
                    if (savedVideoFiles.isNotEmpty() || savedAudioFiles.isNotEmpty()) break
                    throw IllegalStateException("Live HLS stream disconnected before any segments were saved.")
                }
                delayWithStopCheck((1500L * consecutiveErrors).coerceAtMost(8_000L), shouldStopLive)
                continue
            }
            consecutiveErrors = 0
            currentVideoText = refreshedVideo
            if (refreshedAudio != null) currentAudioText = refreshedAudio
        }

        if (savedVideoFiles.isEmpty() && savedAudioFiles.isEmpty()) {
            throw IllegalStateException("No segments were recorded from live HLS stream.")
        }

        ensureEnoughDiskSpace(workDir, totalBytes * 2L + 16L * 1024L * 1024L)
        onMuxing()

        return finalizeHlsTracks(
            workDir = workDir,
            outputFile = outputFile,
            videoMapFile = videoMapFile,
            videoFiles = savedVideoFiles,
            audioMapFile = audioMapFile,
            audioFiles = savedAudioFiles,
            downloadAudioOnlyStream = effectiveAudioOnly && savedAudioFiles.isNotEmpty(),
            effectiveAudioOnly = effectiveAudioOnly,
            isLiveRecording = true,
            recordedDurationSec = recordedDurationSec,
            onStageProgress = onStageProgress,
            isCancelled = isCancelled
        )
    }

    private suspend fun finalizeHlsTracks(
        workDir: File,
        outputFile: File,
        videoMapFile: File?,
        videoFiles: List<File>,
        audioMapFile: File?,
        audioFiles: List<File>,
        downloadAudioOnlyStream: Boolean,
        effectiveAudioOnly: Boolean,
        isLiveRecording: Boolean,
        recordedDurationSec: Double,
        onStageProgress: ((stage: TransferStage, processedBytes: Long, totalBytes: Long, percent: Int?) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): MuxResult = MediaMergeCoordinator.withMergePermit {
        val totalSegBytes = (if (videoMapFile?.exists() == true) videoMapFile.length() else 0L) +
            (if (audioMapFile?.exists() == true) audioMapFile.length() else 0L) +
            videoFiles.sumOf { if (it.exists()) it.length().coerceAtLeast(0L) else 0L } +
            audioFiles.sumOf { if (it.exists()) it.length().coerceAtLeast(0L) else 0L }
        var assembledBase = 0L

        var combinedVideo: File? = null
        var combinedAudio: File? = null
        try {
            if (videoFiles.isNotEmpty()) {
                val videoFile = File(workDir, "combined_video.ts")
                val written = StreamContainerMuxer.concatenateFilesStreaming(
                    initFile = videoMapFile,
                    segmentFiles = videoFiles,
                    outputFile = videoFile,
                    onProgress = { processed, _ ->
                        val pct = if (totalSegBytes > 0L) (((assembledBase + processed) * 100L) / totalSegBytes).toInt().coerceIn(0, 99) else null
                        onStageProgress?.invoke(TransferStage.ASSEMBLING, assembledBase + processed, totalSegBytes, pct)
                    },
                    isCancelled = isCancelled
                )
                assembledBase += written
                combinedVideo = videoFile
            }

            if (audioFiles.isNotEmpty()) {
                val audioFile = File(workDir, "combined_audio.ts")
                StreamContainerMuxer.concatenateFilesStreaming(
                    initFile = audioMapFile,
                    segmentFiles = audioFiles,
                    outputFile = audioFile,
                    onProgress = { processed, _ ->
                        val pct = if (totalSegBytes > 0L) (((assembledBase + processed) * 100L) / totalSegBytes).toInt().coerceIn(0, 99) else null
                        onStageProgress?.invoke(TransferStage.ASSEMBLING, assembledBase + processed, totalSegBytes, pct)
                    },
                    isCancelled = isCancelled
                )
                combinedAudio = audioFile
            }

            if (isCancelled()) throw CancellationException("HLS merge cancelled")

            val result = when {
                downloadAudioOnlyStream && combinedAudio != null && audioMapFile != null && audioMapFile.exists() -> {
                    if (!StreamContainerMuxer.replaceFileSafely(combinedAudio, outputFile)) {
                        throw IllegalStateException("Failed to finalize HLS audio output. Segments preserved.")
                    }
                    MuxResult(outputFile, isMp4Container = true, isAudioOnly = true, isLiveRecording = isLiveRecording, recordedDurationSec = recordedDurationSec)
                }
                combinedAudio == null && combinedVideo != null && videoMapFile != null && videoMapFile.exists() -> {
                    if (!StreamContainerMuxer.replaceFileSafely(combinedVideo, outputFile)) {
                        throw IllegalStateException("Failed to finalize HLS video output. Segments preserved.")
                    }
                    MuxResult(outputFile, isMp4Container = true, isAudioOnly = false, isLiveRecording = isLiveRecording, recordedDurationSec = recordedDurationSec)
                }
                else -> {
                    val inputs = listOfNotNull(combinedVideo, combinedAudio)
                    val outcome = StreamContainerMuxer.remuxTracks(
                        inputFiles = inputs,
                        outputFile = outputFile,
                        audioOnly = effectiveAudioOnly,
                        onProgress = onStageProgress,
                        isCancelled = isCancelled
                    )
                    if (outcome.success && outputFile.exists() && outputFile.length() > 0L) {
                        MuxResult(
                            file = outputFile,
                            isMp4Container = outcome.container != StreamContainerMuxer.MuxContainer.WEBM,
                            isAudioOnly = effectiveAudioOnly,
                            extension = outcome.container.extension,
                            mimeType = outcome.container.mimeType,
                            isLiveRecording = isLiveRecording,
                            recordedDurationSec = recordedDurationSec
                        )
                    } else if (!downloadAudioOnlyStream && combinedVideo != null && combinedAudio != null) {
                        throw IllegalStateException(
                            outcome.errorMessage
                                ?: "Failed to merge video and audio tracks into MP4. Segments preserved — tap Resume to retry."
                        )
                    } else {
                        val fallbackSource = if (downloadAudioOnlyStream) combinedAudio else (combinedVideo ?: combinedAudio)
                        if (fallbackSource == null || !fallbackSource.exists() || fallbackSource.length() <= 0L) {
                            throw IllegalStateException("No HLS media data available to finalize. Segments preserved.")
                        }
                        if (isCancelled()) throw CancellationException("HLS merge cancelled")
                        if (!StreamContainerMuxer.replaceFileSafely(fallbackSource, outputFile)) {
                            throw IllegalStateException("Failed to write HLS fallback output. Segments preserved.")
                        }
                        MuxResult(
                            file = outputFile,
                            isMp4Container = false,
                            isAudioOnly = downloadAudioOnlyStream,
                            extension = "ts",
                            mimeType = "video/mp2t",
                            isLiveRecording = isLiveRecording,
                            recordedDurationSec = recordedDurationSec
                        )
                    }
                }
            }
            val verified = StreamContainerMuxer.isPlausibleMediaOutput(result.file, "out.${result.extension}")
            if (!verified) {
                throw IllegalStateException("Merged HLS output failed validation. Original segments preserved — tap Resume to retry.")
            }
            result
        } finally {
            // Only remove temporary combined files — original vseg_/aseg_ segments stay intact until caller finishes export.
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

    private fun ensureEnoughDiskSpace(dir: File, requiredBytes: Long) {
        if (requiredBytes <= 0L) return
        runCatching {
            val stats = StatFs(dir.absolutePath)
            val available = stats.availableBytes
            if (available in 1 until requiredBytes) {
                val neededMb = (requiredBytes / (1024L * 1024L)).coerceAtLeast(1L)
                val availMb = (available / (1024L * 1024L)).coerceAtLeast(0L)
                throw IllegalStateException("Not enough storage to mux video (need ~${neededMb} MB free, have ${availMb} MB). Segments preserved.")
            }
        }.onFailure { err ->
            if (err is IllegalStateException && err.message.orEmpty().contains("Not enough storage")) {
                throw err
            }
        }
    }

    private suspend fun downloadInitMapIfPresent(
        baseUrl: String,
        playlistText: String,
        headers: Map<String, String>,
        outFile: File,
        httpClient: OkHttpClient
    ): File? {
        val mapLine = playlistText.lines().firstOrNull { it.trim().startsWith("#EXT-X-MAP:") } ?: return null
        val uri = Regex("URI=\"([^\"]+)\"").find(mapLine)?.groupValues?.getOrNull(1) ?: return null
        val mapUrl = resolveUrl(baseUrl, uri) ?: return null
        val rangeMatch = Regex("BYTERANGE=\"([^\"]+)\"").find(mapLine)?.groupValues?.getOrNull(1)
        val rangeHeader = rangeMatch?.let { parseByteRangeHeader(it, 0L)?.first }
        if (!outFile.exists() || outFile.length() == 0L) {
            val tmp = File(outFile.parentFile ?: File("."), "${outFile.name}.tmp")
            val parentJob = coroutineContext[Job]
            val result = streamSegmentWithRetry(mapUrl, headers, rangeHeader, tmp, null, null, 3, httpClient)
            if (result != null && result > 0L && parentJob?.isActive != false) {
                StreamContainerMuxer.replaceFileSafely(tmp, outFile)
            } else {
                runCatching { tmp.delete() }
            }
        }
        return if (outFile.exists() && outFile.length() > 0L) outFile else null
    }

    private suspend fun resolvePlaylists(
        playlistUrl: String,
        headers: Map<String, String>,
        preferredQuality: String,
        httpClient: OkHttpClient,
        preferLowestForAudio: Boolean = false,
        preferredLanguage: String = ""
    ): ResolvedPlaylists {
        val text = fetchText(playlistUrl, headers, httpClient)
            ?: throw IllegalStateException("Failed to fetch HLS playlist")
        if (!isValidM3u8Playlist(text)) {
            throw IllegalStateException("Server did not return a valid #EXTM3U HLS playlist")
        }
        if (!text.contains("#EXT-X-STREAM-INF")) {
            return ResolvedPlaylists(videoPlaylistUrl = playlistUrl, videoPlaylistText = text)
        }

        val prefHeight = preferredQuality.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 1080
        data class Variant(val url: String, val height: Int, val bandwidth: Long, val audioGroupId: String?)
        data class AudioRendition(val groupId: String, val url: String, val isDefault: Boolean, val language: String, val name: String)

        val variants = mutableListOf<Variant>()
        val audioRenditions = mutableListOf<AudioRendition>()
        var pendingInfo: String? = null

        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.startsWith("#EXT-X-MEDIA:")) {
                val type = Regex("TYPE=([^,]+)").find(line)?.groupValues?.getOrNull(1)?.trim()
                if (type.equals("AUDIO", ignoreCase = true)) {
                    val groupId = Regex("GROUP-ID=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1) ?: ""
                    val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                    val lang = Regex("LANGUAGE=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1).orEmpty()
                    val name = Regex("NAME=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1).orEmpty()
                    val isDef = line.contains("DEFAULT=YES", ignoreCase = true)
                    if (!uri.isNullOrBlank()) {
                        val resolvedAudio = resolveUrl(playlistUrl, uri) ?: uri
                        audioRenditions.add(AudioRendition(groupId, resolvedAudio, isDef, lang, name))
                    }
                }
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingInfo = line
            } else if (line.isNotBlank() && !line.startsWith("#") && pendingInfo != null) {
                val res = Regex("RESOLUTION=\\d+x(\\d+)").find(pendingInfo)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val bw = Regex("BANDWIDTH=(\\d+)").find(pendingInfo)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                val audioGrp = Regex("AUDIO=\"([^\"]+)\"").find(pendingInfo)?.groupValues?.getOrNull(1)
                val vUrl = resolveUrl(playlistUrl, line) ?: line
                variants.add(Variant(vUrl, res, bw, audioGrp))
                pendingInfo = null
            }
        }

        if (variants.isEmpty()) {
            return ResolvedPlaylists(videoPlaylistUrl = playlistUrl, videoPlaylistText = text)
        }
        val selected = if (preferLowestForAudio) {
            variants.minByOrNull { if (it.bandwidth > 0L) it.bandwidth else Long.MAX_VALUE } ?: variants.first()
        } else {
            variants.minByOrNull { v ->
                if (v.height > 0) kotlin.math.abs(v.height - prefHeight) else Int.MAX_VALUE
            } ?: variants.maxByOrNull { it.bandwidth } ?: variants.first()
        }

        val groupPool = selected.audioGroupId?.let { grp ->
            audioRenditions.filter { it.groupId == grp }
        }.orEmpty().ifEmpty {
            if (preferLowestForAudio) audioRenditions else emptyList()
        }
        val selectedAudio = groupPool.firstOrNull {
            StreamContainerMuxer.languageMatches(it.language, it.name, preferredLanguage)
        }?.url
            ?: groupPool.firstOrNull { it.isDefault }?.url
            ?: groupPool.firstOrNull()?.url

        val mediaText = fetchText(selected.url, headers, httpClient)
            ?: throw IllegalStateException("Failed to fetch HLS variant playlist")
        if (!isValidM3u8Playlist(mediaText)) {
            throw IllegalStateException("Server returned invalid #EXTM3U variant playlist")
        }

        return ResolvedPlaylists(
            videoPlaylistUrl = selected.url,
            videoPlaylistText = mediaText,
            audioPlaylistUrl = selectedAudio
        )
    }

    private fun parseSegments(baseUrl: String, playlistText: String): List<SegmentTask> {
        val result = mutableListOf<SegmentTask>()
        var currentKeyUrl: String? = null
        var currentIv: ByteArray? = null
        var currentInitMapUrl: String? = null
        var currentInitMapRange: String? = null
        var discontinuityPending = false
        var pendingByteRange: String? = null
        var nextByteOffset = 0L
        var index = 0
        var mediaSeq = 0

        var pendingDurationSec = 0.0

        for (rawLine in playlistText.lines()) {
            val line = rawLine.trim()
            if (line.isBlank()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSeq = line.substringAfter(':').trim().toIntOrNull() ?: 0
                }
                line.startsWith("#EXT-X-DISCONTINUITY") -> {
                    discontinuityPending = true
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                    currentInitMapUrl = uri?.let { resolveUrl(baseUrl, it) ?: it }
                    val rangeMatch = Regex("BYTERANGE=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                    currentInitMapRange = rangeMatch?.let { parseByteRangeHeader(it, 0L)?.first }
                }
                line.startsWith("#EXTINF:") -> {
                    pendingDurationSec = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val spec = line.substringAfter(':').trim()
                    val parsed = parseByteRangeHeader(spec, nextByteOffset)
                    if (parsed != null) {
                        pendingByteRange = parsed.first
                        nextByteOffset = parsed.second
                    }
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val method = Regex("METHOD=([^,]+)").find(line)?.groupValues?.getOrNull(1)?.trim() ?: "NONE"
                    when {
                        method.equals("AES-128", ignoreCase = true) -> {
                            val keyUri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                            currentKeyUrl = keyUri?.let { resolveUrl(baseUrl, it) ?: it }
                            val ivHex = Regex("IV=0[xX]([0-9a-fA-F]+)").find(line)?.groupValues?.getOrNull(1)
                            currentIv = ivHex?.let { hexToBytes(it) }
                        }
                        method.equals("NONE", ignoreCase = true) -> {
                            currentKeyUrl = null
                            currentIv = null
                        }
                        else -> {
                            throw IllegalStateException("Unsupported DRM encryption ($method). Only unencrypted or AES-128 key streams are supported.")
                        }
                    }
                }
                !line.startsWith("#") -> {
                    val segUrl = resolveUrl(baseUrl, line) ?: line
                    val seqIv = currentIv ?: defaultSequenceIv(mediaSeq + index)
                    result.add(
                        SegmentTask(
                            index = index,
                            url = segUrl,
                            byteRangeHeader = pendingByteRange,
                            keyUrl = currentKeyUrl,
                            keyIv = if (currentKeyUrl != null) seqIv else null,
                            durationSec = pendingDurationSec,
                            initMapUrl = currentInitMapUrl,
                            initMapRangeHeader = currentInitMapRange,
                            discontinuityBefore = discontinuityPending
                        )
                    )
                    pendingByteRange = null
                    pendingDurationSec = 0.0
                    discontinuityPending = false
                    index++
                }
            }
        }
        return result
    }

    private fun isValidM3u8Playlist(text: String): Boolean {
        val clean = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return clean.startsWith("#EXTM3U")
    }

    private fun looksLikeHtmlResponse(bytes: ByteArray, length: Int = bytes.size): Boolean {
        if (length <= 0) return false
        val sample = String(bytes, 0, minOf(length, 512), Charsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            .lowercase()
        return sample.startsWith("<!doctype html") ||
            sample.startsWith("<html") ||
            sample.startsWith("<head") ||
            sample.startsWith("<body") ||
            sample.startsWith("<title") ||
            sample.contains("<html") && sample.contains("</html>")
    }

    private fun parseByteRangeHeader(spec: String, defaultOffset: Long): Pair<String, Long>? {
        val parts = spec.split('@')
        val len = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val offset = parts.getOrNull(1)?.toLongOrNull() ?: defaultOffset
        if (len <= 0L) return null
        val end = offset + len - 1L
        return "bytes=$offset-$end" to (offset + len)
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
                if (parentJob?.isActive == false) throw CancellationException("HLS playlist fetch cancelled")
                retryDelayMs = MediaMergeCoordinator.computeRetryBackoffMs(attempt, baseMs = 350L, maxMs = 4_000L)
            } finally {
                cancelHandle?.dispose()
            }
            if (retryDelayMs < 0L) return null
            if (attempt < 2) delay(retryDelayMs)
        }
        return null
    }

    private suspend fun fetchBytes(url: String, headers: Map<String, String>, httpClient: OkHttpClient): ByteArray? =
        downloadBytes(url, headers, null, httpClient)

    private suspend fun streamSegmentWithRetry(
        url: String,
        headers: Map<String, String>,
        byteRangeHeader: String?,
        destTmp: File,
        aesKey: ByteArray?,
        aesIv: ByteArray?,
        retries: Int,
        httpClient: OkHttpClient
    ): Long? {
        val parentJob = coroutineContext[Job]
        repeat(retries) { attempt ->
            coroutineContext.ensureActive()
            val outcome = streamSegmentToFile(url, headers, byteRangeHeader, destTmp, aesKey, aesIv, httpClient, parentJob)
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

    private data class SegmentAttemptResult(
        val writtenBytes: Long?,
        val retryable: Boolean = true,
        val retryAfterMs: Long? = null
    )

    private fun streamSegmentToFile(
        url: String,
        headers: Map<String, String>,
        byteRangeHeader: String?,
        destTmp: File,
        aesKey: ByteArray?,
        aesIv: ByteArray?,
        httpClient: OkHttpClient,
        parentJob: Job?
    ): SegmentAttemptResult {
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
                    val retryAfterMs = DownloadHelpers.parseRetryAfterMillis(resp.header("Retry-After"), maxMs = 8_000L)
                    return@use SegmentAttemptResult(null, retryable = transient, retryAfterMs = retryAfterMs)
                }
                val respContentType = resp.header("Content-Type")?.lowercase().orEmpty()
                if (respContentType.contains("text/html")) {
                    return@use SegmentAttemptResult(null, retryable = false)
                }
                val rawStream = resp.body?.byteStream() ?: return@use SegmentAttemptResult(null, retryable = true)
                val inputStream: InputStream = if (aesKey != null && aesIv != null) {
                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(aesIv))
                    CipherInputStream(rawStream, cipher)
                } else {
                    rawStream
                }
                val expectedLen = if (aesKey == null && byteRangeHeader.isNullOrBlank()) {
                    resp.header("Content-Length")?.toLongOrNull() ?: -1L
                } else -1L
                var totalWritten = 0L
                val buf = ByteArray(64 * 1024)
                var checkedFirstChunk = false
                BufferedOutputStream(FileOutputStream(destTmp), 256 * 1024).use { out ->
                    try {
                        inputStream.use { input ->
                            while (true) {
                                if (parentJob?.isActive == false) throw CancellationException("HLS segment cancelled")
                                val read = input.read(buf)
                                if (read == -1) break
                                if (!checkedFirstChunk) {
                                    checkedFirstChunk = true
                                    if (looksLikeHtmlResponse(buf, read)) {
                                        runCatching { destTmp.delete() }
                                        return@use SegmentAttemptResult(null, retryable = false)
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
                if (expectedLen > 0L && totalWritten < expectedLen) {
                    runCatching { destTmp.delete() }
                    return@use SegmentAttemptResult(null, retryable = true)
                }
                SegmentAttemptResult(totalWritten)
            }
        } catch (ce: CancellationException) {
            runCatching { destTmp.delete() }
            throw ce
        } catch (e: Exception) {
            runCatching { destTmp.delete() }
            if (parentJob?.isActive == false) throw CancellationException("HLS segment cancelled")
            val msg = e.message.orEmpty()
            val storageFull = msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space left", ignoreCase = true)
            if (storageFull) throw e
            SegmentAttemptResult(null, retryable = true)
        } finally {
            cancelHandle?.dispose()
        }
    }

    private suspend fun downloadBytes(
        url: String,
        headers: Map<String, String>,
        byteRangeHeader: String?,
        httpClient: OkHttpClient
    ): ByteArray? {
        val parentJob = coroutineContext[Job]
        repeat(3) { attempt ->
            coroutineContext.ensureActive()
            var retryDelayMs: Long? = null
            val b = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> if (v.isNotBlank()) b.header(k, v) }
            b.header("Accept-Encoding", "identity")
            if (!byteRangeHeader.isNullOrBlank()) b.header("Range", byteRangeHeader)
            val call = httpClient.newCall(b.build())
            val cancelHandle = parentJob?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { call.cancel() }
            }
            try {
                call.execute().use { resp ->
                    if (resp.isSuccessful || resp.code == 206) {
                        val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                        if (ct.contains("text/html")) return null
                        val bytes = resp.body?.bytes() ?: return null
                        if (looksLikeHtmlResponse(bytes)) return null
                        return bytes
                    }
                    val transient = resp.code == 408 || resp.code == 429 || resp.code in 500..504
                    if (!transient) return null
                    val retryAfter = DownloadHelpers.parseRetryAfterMillis(resp.header("Retry-After"), maxMs = 8_000L)
                    retryDelayMs = MediaMergeCoordinator.computeRetryBackoffMs(attempt, retryAfterMs = retryAfter, baseMs = 350L, maxMs = 8_000L)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (parentJob?.isActive == false) throw CancellationException("HLS key/map fetch cancelled")
                retryDelayMs = MediaMergeCoordinator.computeRetryBackoffMs(attempt, baseMs = 350L, maxMs = 4_000L)
            } finally {
                cancelHandle?.dispose()
            }
            if (attempt < 2 && retryDelayMs != null) delay(retryDelayMs!!)
        }
        return null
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

    private fun defaultSequenceIv(seq: Int): ByteArray {
        val iv = ByteArray(16)
        iv[12] = ((seq shr 24) and 0xFF).toByte()
        iv[13] = ((seq shr 16) and 0xFF).toByte()
        iv[14] = ((seq shr 8) and 0xFF).toByte()
        iv[15] = (seq and 0xFF).toByte()
        return iv
    }

    private fun hexToBytes(hex: String): ByteArray {
        val padded = hex.padStart(32, '0').takeLast(32)
        return ByteArray(16) { i ->
            padded.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun resolveUrl(baseUrl: String, relative: String): String? = runCatching {
        URI(baseUrl).resolve(relative).toString()
    }.getOrNull()

    private data class PinnedManifest(
        val playlistUrl: String,
        val videoPlaylistUrl: String,
        val audioPlaylistUrl: String?,
        val preferredQuality: String,
        val preferredLanguage: String = "",
        val audioOnly: Boolean,
        val videoKeys: List<String>,
        val audioKeys: List<String>
    )

    private suspend fun resolvePinnedOrFreshPlaylists(
        playlistUrl: String,
        headers: Map<String, String>,
        preferredQuality: String,
        preferredLanguage: String,
        preferLowestForAudio: Boolean,
        existingManifest: PinnedManifest?,
        httpClient: OkHttpClient
    ): ResolvedPlaylists {
        if (existingManifest != null && existingManifest.videoPlaylistUrl.isNotBlank()) {
            val pinnedVideoText = fetchText(existingManifest.videoPlaylistUrl, headers, httpClient)
            if (!pinnedVideoText.isNullOrBlank() && pinnedVideoText.contains("#EXTM3U") && !pinnedVideoText.contains("#EXT-X-STREAM-INF")) {
                val pinnedAudioUrl = existingManifest.audioPlaylistUrl?.takeIf { it.isNotBlank() }
                if (pinnedAudioUrl == null) {
                    return ResolvedPlaylists(
                        videoPlaylistUrl = existingManifest.videoPlaylistUrl,
                        videoPlaylistText = pinnedVideoText,
                        audioPlaylistUrl = null
                    )
                }
                val pinnedAudioCheck = fetchText(pinnedAudioUrl, headers, httpClient)
                if (!pinnedAudioCheck.isNullOrBlank() && pinnedAudioCheck.contains("#EXTM3U")) {
                    return ResolvedPlaylists(
                        videoPlaylistUrl = existingManifest.videoPlaylistUrl,
                        videoPlaylistText = pinnedVideoText,
                        audioPlaylistUrl = pinnedAudioUrl
                    )
                }
            }
        }
        return resolvePlaylists(
            playlistUrl = playlistUrl,
            headers = headers,
            preferredQuality = preferredQuality,
            httpClient = httpClient,
            preferLowestForAudio = preferLowestForAudio,
            preferredLanguage = preferredLanguage
        )
    }

    private fun readManifest(workDir: File): PinnedManifest? = runCatching {
        val file = File(workDir, MANIFEST_FILE_NAME)
        if (!file.exists() || file.length() <= 0L) return null
        val json = JSONObject(file.readText(Charsets.UTF_8))
        val vArr = json.optJSONArray("videoKeys") ?: JSONArray()
        val aArr = json.optJSONArray("audioKeys") ?: JSONArray()
        PinnedManifest(
            playlistUrl = json.optString("playlistUrl"),
            videoPlaylistUrl = json.optString("videoPlaylistUrl"),
            audioPlaylistUrl = json.optString("audioPlaylistUrl").takeIf { it.isNotBlank() },
            preferredQuality = json.optString("preferredQuality"),
            preferredLanguage = json.optString("preferredLanguage"),
            audioOnly = json.optBoolean("audioOnly", false),
            videoKeys = List(vArr.length()) { vArr.optString(it) },
            audioKeys = List(aArr.length()) { aArr.optString(it) }
        )
    }.getOrNull()

    private fun writeManifest(workDir: File, manifest: PinnedManifest) {
        runCatching {
            val json = JSONObject().apply {
                put("playlistUrl", manifest.playlistUrl)
                put("videoPlaylistUrl", manifest.videoPlaylistUrl)
                put("audioPlaylistUrl", manifest.audioPlaylistUrl ?: "")
                put("preferredQuality", manifest.preferredQuality)
                put("preferredLanguage", manifest.preferredLanguage)
                put("audioOnly", manifest.audioOnly)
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

    private fun canonicalSegmentKey(rawUrl: String, byteRangeHeader: String?): String {
        val base = runCatching {
            val uri = URI(rawUrl)
            val path = uri.rawPath ?: rawUrl.substringBefore('?')
            val query = uri.rawQuery.orEmpty()
            val stableParams = if (query.isBlank()) {
                ""
            } else {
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

    companion object {
        internal const val MANIFEST_FILE_NAME = "hls_manifest.json"
        private val VOLATILE_TOKEN_PARAMS = setOf(
            "token", "sig", "signature", "exp", "expires", "expire",
            "hdnts", "hdnea", "policy", "key-pair-id", "hmac", "auth",
            "x-amz-signature", "x-amz-credential", "x-amz-date", "x-amz-expires",
            "x-amz-security-token", "md5", "e", "s", "t", "hash"
        )

        /**
         * Computes total bytes of completed HLS segment and init files persisted on disk,
         * so pause/recovery never resets HLS progress to 0.
         */
        fun computeDownloadedBytes(workDir: File): Long {
            if (!workDir.exists() || !workDir.isDirectory) return 0L
            return workDir.listFiles()?.sumOf { f ->
                if (f.isFile && ((f.name.startsWith("vseg_") || f.name.startsWith("aseg_")) && f.name.endsWith(".bin") ||
                        (f.name.startsWith("init_") && f.name.endsWith(".mp4")))
                ) {
                    f.length().coerceAtLeast(0L)
                } else {
                    0L
                }
            } ?: 0L
        }
    }
}
