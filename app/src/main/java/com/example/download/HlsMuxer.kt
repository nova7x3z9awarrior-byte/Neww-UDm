package com.example.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.ByteBuffer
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

class HlsMuxer(
    private val clientProvider: () -> OkHttpClient
) {
    data class HlsProgress(
        val completedSegments: Int,
        val totalSegments: Int,
        val downloadedBytes: Long,
        val estimatedTotalBytes: Long
    )

    data class MuxResult(
        val file: File,
        val isMp4Container: Boolean,
        val isAudioOnly: Boolean = false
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
        val keyIv: ByteArray? = null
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
        onProgress: suspend (HlsProgress) -> Unit,
        onMuxing: suspend () -> Unit
    ): MuxResult = withContext(Dispatchers.IO) {
        if (!workDir.exists()) workDir.mkdirs()

        val existingManifest = readManifest(workDir)
        val effectiveQuality = existingManifest?.preferredQuality?.takeIf { it.isNotBlank() } ?: preferredQuality
        val effectiveAudioOnly = existingManifest?.audioOnly ?: audioOnly
        val cleanHeaders = sanitizeHeaders(headers)

        val resolved = resolvePinnedOrFreshPlaylists(
            playlistUrl = playlistUrl,
            headers = cleanHeaders,
            preferredQuality = effectiveQuality,
            preferLowestForAudio = effectiveAudioOnly,
            existingManifest = existingManifest,
            httpClient = httpClient
        )
        val audioPlaylistText = resolved.audioPlaylistUrl?.let { fetchText(it, cleanHeaders, httpClient) }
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
        (videoSegments + audioSegments).mapNotNull { it.keyUrl }.distinct().forEach { kUrl ->
            val key = fetchBytes(kUrl, cleanHeaders, httpClient)
                ?: throw IllegalStateException("Failed to fetch HLS encryption key")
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

        val semaphore = Semaphore(concurrency.coerceIn(1, 10))
        val lastEmitMs = AtomicLong(0L)

        val initDone = completedCount.get().toInt()
        val initBytes = downloadedBytes.get()
        val initAvg = if (initDone > 0) initBytes / initDone else 450_000L
        val initEstTotal = (initAvg * totalCount).coerceAtLeast(initBytes)
        onProgress(HlsProgress(initDone, totalCount, initBytes, initEstTotal))

        suspend fun downloadSegmentList(segments: List<SegmentTask>, prefix: String) = coroutineScope {
            val jobs = segments.map { seg ->
                async {
                    val segFile = File(workDir, "${prefix}_%05d.bin".format(seg.index))
                    if (segFile.exists() && segFile.length() > 0L) {
                        return@async
                    }
                    semaphore.withPermit {
                        coroutineContext.ensureActive()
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

                        if (!tmp.renameTo(segFile)) {
                            tmp.copyTo(segFile, overwrite = true)
                            tmp.delete()
                        }

                        val done = completedCount.incrementAndGet().toInt()
                        val bytes = downloadedBytes.addAndGet(writtenBytes)
                        val now = System.currentTimeMillis()
                        val prev = lastEmitMs.get()
                        if (done == totalCount || (now - prev > 250L && lastEmitMs.compareAndSet(prev, now))) {
                            val avgSegBytes = if (done > 0) bytes / done else 0L
                            val estTotal = (avgSegBytes * totalCount).coerceAtLeast(bytes)
                            onProgress(HlsProgress(done, totalCount, bytes, estTotal))
                        }
                    }
                }
            }
            jobs.awaitAll()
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

        var combinedVideo: File? = null
        if (videoSegments.isNotEmpty()) {
            val videoFile = File(workDir, "combined_video.ts")
            FileOutputStream(videoFile).use { out ->
                if (videoMapFile != null && videoMapFile.exists()) {
                    videoMapFile.inputStream().use { it.copyTo(out, bufferSize = 65536) }
                }
                for (seg in videoSegments.sortedBy { it.index }) {
                    val segFile = File(workDir, "vseg_%05d.bin".format(seg.index))
                    if (!segFile.exists() || segFile.length() == 0L) {
                        throw IllegalStateException("Missing video segment ${seg.index}")
                    }
                    segFile.inputStream().use { it.copyTo(out, bufferSize = 65536) }
                }
            }
            combinedVideo = videoFile
        }

        var combinedAudio: File? = null
        if (audioSegments.isNotEmpty()) {
            val audioFile = File(workDir, "combined_audio.ts")
            FileOutputStream(audioFile).use { out ->
                if (audioMapFile != null && audioMapFile.exists()) {
                    audioMapFile.inputStream().use { it.copyTo(out, bufferSize = 65536) }
                }
                for (seg in audioSegments.sortedBy { it.index }) {
                    val segFile = File(workDir, "aseg_%05d.bin".format(seg.index))
                    if (!segFile.exists() || segFile.length() == 0L) {
                        throw IllegalStateException("Missing audio segment ${seg.index}")
                    }
                    segFile.inputStream().use { it.copyTo(out, bufferSize = 65536) }
                }
            }
            combinedAudio = audioFile
        }

        val result = when {
            downloadAudioOnlyStream && combinedAudio != null && audioMapFile != null && audioMapFile.exists() -> {
                combinedAudio.copyTo(outputFile, overwrite = true, bufferSize = 65536)
                MuxResult(outputFile, isMp4Container = true, isAudioOnly = true)
            }
            combinedAudio == null && combinedVideo != null && videoMapFile != null && videoMapFile.exists() -> {
                combinedVideo.copyTo(outputFile, overwrite = true, bufferSize = 65536)
                MuxResult(outputFile, isMp4Container = true, isAudioOnly = false)
            }
            else -> {
                val inputs = listOfNotNull(combinedVideo, combinedAudio)
                val muxSuccess = runCatching { remuxStreamsToMp4(inputs, outputFile, audioOnly = effectiveAudioOnly) }.getOrDefault(false)
                if (muxSuccess && outputFile.exists() && outputFile.length() > 0L) {
                    MuxResult(outputFile, isMp4Container = true, isAudioOnly = effectiveAudioOnly)
                } else if (!downloadAudioOnlyStream && combinedVideo != null && combinedAudio != null) {
                    throw IllegalStateException("Failed to merge video and audio tracks into MP4. Segments preserved — tap Resume to retry.")
                } else {
                    val fallbackSource = if (downloadAudioOnlyStream) combinedAudio else (combinedVideo ?: combinedAudio)
                    fallbackSource?.copyTo(outputFile, overwrite = true, bufferSize = 65536)
                    MuxResult(outputFile, isMp4Container = false, isAudioOnly = downloadAudioOnlyStream)
                }
            }
        }
        combinedVideo?.delete()
        combinedAudio?.delete()
        result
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
            downloadBytes(mapUrl, headers, rangeHeader, httpClient)?.let { outFile.writeBytes(it) }
        }
        return if (outFile.exists() && outFile.length() > 0L) outFile else null
    }

    private suspend fun resolvePlaylists(
        playlistUrl: String,
        headers: Map<String, String>,
        preferredQuality: String,
        httpClient: OkHttpClient,
        preferLowestForAudio: Boolean = false
    ): ResolvedPlaylists {
        val text = fetchText(playlistUrl, headers, httpClient)
            ?: throw IllegalStateException("Failed to fetch HLS playlist")
        if (!text.contains("#EXT-X-STREAM-INF")) {
            return ResolvedPlaylists(videoPlaylistUrl = playlistUrl, videoPlaylistText = text)
        }

        val prefHeight = preferredQuality.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 1080
        data class Variant(val url: String, val height: Int, val bandwidth: Long, val audioGroupId: String?)
        data class AudioRendition(val groupId: String, val url: String, val isDefault: Boolean)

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
                    val isDef = line.contains("DEFAULT=YES", ignoreCase = true)
                    if (!uri.isNullOrBlank()) {
                        val resolvedAudio = resolveUrl(playlistUrl, uri) ?: uri
                        audioRenditions.add(AudioRendition(groupId, resolvedAudio, isDef))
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

        val selectedAudio = selected.audioGroupId?.let { grp ->
            audioRenditions.firstOrNull { it.groupId == grp && it.isDefault }?.url
                ?: audioRenditions.firstOrNull { it.groupId == grp }?.url
        } ?: if (preferLowestForAudio) audioRenditions.firstOrNull()?.url else null

        val mediaText = fetchText(selected.url, headers, httpClient)
            ?: throw IllegalStateException("Failed to fetch HLS variant playlist")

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
        var pendingByteRange: String? = null
        var nextByteOffset = 0L
        var index = 0
        var mediaSeq = 0

        for (rawLine in playlistText.lines()) {
            val line = rawLine.trim()
            if (line.isBlank()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSeq = line.substringAfter(':').trim().toIntOrNull() ?: 0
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
                    if (method.equals("AES-128", ignoreCase = true)) {
                        val keyUri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                        currentKeyUrl = keyUri?.let { resolveUrl(baseUrl, it) ?: it }
                        val ivHex = Regex("IV=0[xX]([0-9a-fA-F]+)").find(line)?.groupValues?.getOrNull(1)
                        currentIv = ivHex?.let { hexToBytes(it) }
                    } else {
                        currentKeyUrl = null
                        currentIv = null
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
                            keyIv = if (currentKeyUrl != null) seqIv else null
                        )
                    )
                    pendingByteRange = null
                    index++
                }
            }
        }
        return result
    }

    private fun parseByteRangeHeader(spec: String, defaultOffset: Long): Pair<String, Long>? {
        val parts = spec.split('@')
        val len = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val offset = parts.getOrNull(1)?.toLongOrNull() ?: defaultOffset
        if (len <= 0L) return null
        val end = offset + len - 1L
        return "bytes=$offset-$end" to (offset + len)
    }

    private fun remuxStreamsToMp4(inputFiles: List<File>, outputMp4: File, audioOnly: Boolean = false): Boolean {
        val extractors = mutableListOf<MediaExtractor>()
        var muxer: MediaMuxer? = null
        try {
            muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackJobs = mutableListOf<Triple<MediaExtractor, Int, Int>>()
            var maxBufferSize = 256 * 1024

            for (file in inputFiles) {
                val extractor = MediaExtractor()
                extractor.setDataSource(file.absolutePath)
                extractors.add(extractor)
                val count = extractor.trackCount
                for (i in 0 until count) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    val acceptTrack = if (audioOnly) mime.startsWith("audio/") else (mime.startsWith("video/") || mime.startsWith("audio/"))
                    if (acceptTrack) {
                        val dstTrack = muxer.addTrack(format)
                        trackJobs.add(Triple(extractor, i, dstTrack))
                        if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            maxBufferSize = maxOf(maxBufferSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                        }
                    }
                }
            }
            if (trackJobs.isEmpty()) return false

            muxer.start()
            val buffer = ByteBuffer.allocate(maxBufferSize)
            val bufferInfo = MediaCodec.BufferInfo()

            data class ExtractorCursor(
                val extractor: MediaExtractor,
                val indexMap: Map<Int, Int>,
                var hasSample: Boolean,
                var sampleTimeUs: Long
            )

            val cursors = mutableListOf<ExtractorCursor>()
            for (extractor in extractors) {
                val mappedForThisExtractor = trackJobs.filter { it.first === extractor }
                if (mappedForThisExtractor.isEmpty()) continue
                val indexMap = mappedForThisExtractor.associate { it.second to it.third }
                mappedForThisExtractor.forEach { extractor.selectTrack(it.second) }
                val initialTrack = extractor.sampleTrackIndex
                val initialPts = extractor.sampleTime.coerceAtLeast(0L)
                cursors.add(ExtractorCursor(extractor, indexMap, initialTrack >= 0, initialPts))
            }

            // Interleave samples across extractors by lowest presentation timestamp (PTS)
            val lastPtsByTrack = HashMap<Int, Long>()
            while (true) {
                val nextCursor = cursors
                    .filter { it.hasSample }
                    .minByOrNull { it.sampleTimeUs }
                    ?: break
                val extractor = nextCursor.extractor
                bufferInfo.offset = 0
                bufferInfo.size = extractor.readSampleData(buffer, 0)
                if (bufferInfo.size < 0) {
                    nextCursor.hasSample = false
                    continue
                }
                val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                bufferInfo.flags = extractor.sampleFlags
                val dstTrack = nextCursor.indexMap[extractor.sampleTrackIndex]
                if (dstTrack != null) {
                    val prevPts = lastPtsByTrack[dstTrack]
                    val monotonicPts = if (prevPts != null && rawPts <= prevPts) prevPts + 1L else rawPts
                    lastPtsByTrack[dstTrack] = monotonicPts
                    bufferInfo.presentationTimeUs = monotonicPts
                    muxer.writeSampleData(dstTrack, buffer, bufferInfo)
                }
                if (extractor.advance()) {
                    nextCursor.hasSample = extractor.sampleTrackIndex >= 0
                    nextCursor.sampleTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                } else {
                    nextCursor.hasSample = false
                }
            }

            muxer.stop()
            return true
        } finally {
            runCatching { muxer?.release() }
            extractors.forEach { runCatching { it.release() } }
        }
    }

    private suspend fun fetchText(url: String, headers: Map<String, String>, httpClient: OkHttpClient): String? {
        repeat(3) { attempt ->
            val outcome = runCatching {
                val b = Request.Builder().url(url).get()
                headers.forEach { (k, v) -> if (v.isNotBlank()) b.header(k, v) }
                b.header("Accept-Encoding", "identity")
                httpClient.newCall(b.build()).execute().use { resp ->
                    when {
                        resp.isSuccessful -> resp.body?.string() to 0L
                        resp.code == 429 || resp.code == 502 || resp.code == 503 || resp.code == 504 -> {
                            val retrySec = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 5L)
                            null to (retrySec?.times(1000L) ?: (400L * (1 shl attempt)))
                        }
                        else -> null to -1L
                    }
                }
            }.getOrElse { null to (350L * (attempt + 1)) }
            if (outcome.first != null) return outcome.first
            if (outcome.second < 0L) return null
            if (attempt < 2) delay(outcome.second)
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
                val backoffMs = outcome.retryAfterMs ?: (350L * (1L shl attempt.coerceAtMost(3)))
                delay(backoffMs.coerceAtMost(5_000L))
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
                    val retryAfterMs = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 5L)?.times(1000L)
                    return@use SegmentAttemptResult(null, retryable = transient, retryAfterMs = retryAfterMs)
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
                FileOutputStream(destTmp).use { out ->
                    try {
                        inputStream.use { input ->
                            while (true) {
                                if (parentJob?.isActive == false) throw CancellationException("HLS segment cancelled")
                                val read = input.read(buf)
                                if (read == -1) break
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
        repeat(3) { attempt ->
            var retryDelayMs: Long? = null
            try {
                val b = Request.Builder().url(url).get()
                headers.forEach { (k, v) -> if (v.isNotBlank()) b.header(k, v) }
                b.header("Accept-Encoding", "identity")
                if (!byteRangeHeader.isNullOrBlank()) b.header("Range", byteRangeHeader)
                httpClient.newCall(b.build()).execute().use { resp ->
                    if (resp.isSuccessful || resp.code == 206) return resp.body?.bytes()
                    val transient = resp.code == 408 || resp.code == 429 || resp.code in 500..504
                    if (!transient) return null
                    retryDelayMs = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 5L)?.times(1000L)
                        ?: (350L * (1 shl attempt))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                retryDelayMs = 350L * (attempt + 1)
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
        val audioOnly: Boolean,
        val videoKeys: List<String>,
        val audioKeys: List<String>
    )

    private suspend fun resolvePinnedOrFreshPlaylists(
        playlistUrl: String,
        headers: Map<String, String>,
        preferredQuality: String,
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
            preferLowestForAudio = preferLowestForAudio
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
