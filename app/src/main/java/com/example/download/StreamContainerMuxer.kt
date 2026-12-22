package com.example.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException

/**
 * Lightweight, zero-dependency container remuxing and validation helpers backed by Android's
 * native MediaExtractor / MediaMuxer APIs. Preserves original encoded video/audio streams
 * without transcoding (no FFmpeg APK bloat).
 */
object StreamContainerMuxer {

    enum class MuxContainer(val extension: String, val mimeType: String, val formatCode: Int) {
        MP4("mp4", "video/mp4", MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4),
        M4A("m4a", "audio/mp4", MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4),
        WEBM("webm", "video/webm", MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
    }

    data class RemuxOutcome(
        val success: Boolean,
        val container: MuxContainer = MuxContainer.MP4,
        val errorMessage: String? = null
    )

    /**
     * Remuxes one or more elementary/container input files (e.g., separate video + audio)
     * into a single synchronized MP4, M4A, or WebM file without re-encoding.
     *
     * Automatically selects WebM when tracks use VP8/VP9/AV1/Vorbis/Opus that MP4 MediaMuxer
     * may reject on older Android versions.
     */
    fun remuxTracks(
        inputFiles: List<File>,
        outputFile: File,
        audioOnly: Boolean = false,
        onProgress: ((stage: TransferStage, processedBytes: Long, totalBytes: Long, percent: Int?) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): RemuxOutcome {
        val validInputs = inputFiles.filter { it.exists() && it.length() > 0L }
        if (validInputs.isEmpty()) {
            return RemuxOutcome(false, errorMessage = "No valid input media streams to merge.")
        }
        val stage = if (validInputs.size >= 2) TransferStage.MERGING else TransferStage.REMUXING
        val totalInputBytes = validInputs.sumOf { it.length().coerceAtLeast(0L) }
        var maxDurationUs = 0L

        val probeFormats = mutableListOf<String>()
        val probeExtractors = mutableListOf<MediaExtractor>()
        try {
            for (file in validInputs) {
                if (isCancelled()) throw CancellationException("Merge cancelled")
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(file.absolutePath)
                    probeExtractors.add(extractor)
                    for (i in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                        val accept = if (audioOnly) mime.startsWith("audio/") else (mime.startsWith("video/") || mime.startsWith("audio/"))
                        if (accept) {
                            probeFormats.add(mime.lowercase())
                            if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                                val dur = fmt.getLong(MediaFormat.KEY_DURATION)
                                if (dur > maxDurationUs) maxDurationUs = dur
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    runCatching { extractor.release() }
                    throw e
                } catch (e: Exception) {
                    runCatching { extractor.release() }
                    return RemuxOutcome(false, errorMessage = "Failed to inspect stream: ${e.message ?: "unsupported format"}")
                }
            }
        } finally {
            probeExtractors.forEach { runCatching { it.release() } }
        }

        if (probeFormats.isEmpty()) {
            return RemuxOutcome(false, errorMessage = "No compatible audio/video tracks found.")
        }

        val preferred = selectTargetContainer(probeFormats, audioOnly)
        val tmpOut = File(outputFile.parentFile ?: File("."), "${outputFile.name}.muxtmp")
        if (tmpOut.exists()) tmpOut.delete()
        onProgress?.invoke(stage, 0L, totalInputBytes, if (maxDurationUs > 0L) 0 else null)

        val firstAttempt = performMux(
            inputFiles = validInputs,
            outputFile = tmpOut,
            container = preferred,
            audioOnly = audioOnly,
            stage = stage,
            totalInputBytes = totalInputBytes,
            maxDurationUs = maxDurationUs,
            onProgress = onProgress,
            isCancelled = isCancelled
        )
        val finalOutcome = if (firstAttempt.success && tmpOut.exists() && tmpOut.length() > 0L) {
            firstAttempt
        } else if (preferred == MuxContainer.WEBM && !audioOnly && !isCancelled()) {
            // Some Android devices prefer MP4 container even for VP9/AV1 if supported
            tmpOut.delete()
            performMux(
                inputFiles = validInputs,
                outputFile = tmpOut,
                container = MuxContainer.MP4,
                audioOnly = audioOnly,
                stage = stage,
                totalInputBytes = totalInputBytes,
                maxDurationUs = maxDurationUs,
                onProgress = onProgress,
                isCancelled = isCancelled
            )
        } else {
            firstAttempt
        }

        if (isCancelled()) {
            runCatching { tmpOut.delete() }
            throw CancellationException("Merge cancelled")
        }

        if (finalOutcome.success && tmpOut.exists() && tmpOut.length() > 0L) {
            if (outputFile.exists()) outputFile.delete()
            if (!tmpOut.renameTo(outputFile)) {
                tmpOut.copyTo(outputFile, overwrite = true, bufferSize = 65536)
                tmpOut.delete()
            }
            return finalOutcome
        }
        runCatching { tmpOut.delete() }
        return finalOutcome
    }

    private fun selectTargetContainer(mimes: List<String>, audioOnly: Boolean): MuxContainer {
        val allWebmCompatible = mimes.all { mime ->
            mime.contains("vp8") || mime.contains("vp9") || mime.contains("vp09") ||
                mime.contains("av01") || mime.contains("opus") || mime.contains("vorbis")
        }
        val hasWebmOnlyCodec = mimes.any { mime ->
            mime.contains("vp8") || mime.contains("vp9") || mime.contains("vorbis") || mime.contains("opus")
        }
        return when {
            allWebmCompatible && hasWebmOnlyCodec -> MuxContainer.WEBM
            audioOnly -> MuxContainer.M4A
            else -> MuxContainer.MP4
        }
    }

    private fun performMux(
        inputFiles: List<File>,
        outputFile: File,
        container: MuxContainer,
        audioOnly: Boolean,
        stage: TransferStage,
        totalInputBytes: Long,
        maxDurationUs: Long,
        onProgress: ((stage: TransferStage, processedBytes: Long, totalBytes: Long, percent: Int?) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): RemuxOutcome {
        val extractors = mutableListOf<MediaExtractor>()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            muxer = MediaMuxer(outputFile.absolutePath, container.formatCode)
            val trackJobs = mutableListOf<Triple<MediaExtractor, Int, Int>>()
            var maxBufferSize = 256 * 1024

            val trackIsAudio = HashMap<Int, Boolean>()
            for (file in inputFiles) {
                if (isCancelled()) throw CancellationException("Merge cancelled")
                val extractor = MediaExtractor()
                extractor.setDataSource(file.absolutePath)
                extractors.add(extractor)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    val isAudio = mime.startsWith("audio/")
                    val acceptTrack = if (audioOnly) {
                        isAudio
                    } else {
                        mime.startsWith("video/") || isAudio
                    }
                    if (!acceptTrack) continue
                    val dstTrack = muxer.addTrack(format)
                    trackIsAudio[dstTrack] = isAudio
                    trackJobs.add(Triple(extractor, i, dstTrack))
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxBufferSize = maxOf(maxBufferSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                }
            }
            if (trackJobs.isEmpty()) {
                return RemuxOutcome(false, container, "No tracks could be added to ${container.extension.uppercase()} muxer.")
            }

            muxer.start()
            started = true
            var buffer = ByteBuffer.allocate(maxBufferSize.coerceIn(256 * 1024, 8 * 1024 * 1024))
            val bufferInfo = MediaCodec.BufferInfo()

            data class ExtractorCursor(
                val extractor: MediaExtractor,
                val indexMap: Map<Int, Int>,
                var hasSample: Boolean,
                var sampleTimeUs: Long
            )

            val cursors = extractors.mapNotNull { extractor ->
                val mapped = trackJobs.filter { it.first === extractor }
                if (mapped.isEmpty()) return@mapNotNull null
                val indexMap = mapped.associate { it.second to it.third }
                mapped.forEach { extractor.selectTrack(it.second) }
                val initialTrack = extractor.sampleTrackIndex
                val initialPts = extractor.sampleTime.coerceAtLeast(0L)
                ExtractorCursor(extractor, indexMap, initialTrack >= 0, initialPts)
            }

            // Interleave samples by lowest presentation timestamp (PTS) to preserve A/V sync.
            val lastPtsByTrack = HashMap<Int, Long>()
            var writtenSamples = 0L
            var writtenBytes = 0L
            var lastReportMs = 0L
            var maxSeenPtsUs = 0L
            while (true) {
                if (isCancelled()) throw CancellationException("Merge cancelled")
                val nextCursor = cursors
                    .filter { it.hasSample }
                    .minByOrNull { it.sampleTimeUs }
                    ?: break
                val extractor = nextCursor.extractor
                bufferInfo.offset = 0
                var sampleSize = try {
                    extractor.readSampleData(buffer, 0)
                } catch (_: IllegalArgumentException) {
                    if (buffer.capacity() < 16 * 1024 * 1024) {
                        buffer = ByteBuffer.allocate((buffer.capacity() * 2).coerceAtMost(16 * 1024 * 1024))
                        extractor.readSampleData(buffer, 0)
                    } else {
                        -1
                    }
                }
                if (sampleSize < 0) {
                    nextCursor.hasSample = false
                    continue
                }
                bufferInfo.size = sampleSize
                val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                bufferInfo.flags = extractor.sampleFlags
                val dstTrack = nextCursor.indexMap[extractor.sampleTrackIndex]
                if (dstTrack != null) {
                    val isAudio = trackIsAudio[dstTrack] == true
                    val prevPts = lastPtsByTrack[dstTrack]
                    val targetPts = if (isAudio && prevPts != null && rawPts <= prevPts) {
                        prevPts + 1L
                    } else if (!isAudio && prevPts != null && rawPts == prevPts) {
                        prevPts + 1L
                    } else {
                        rawPts
                    }
                    lastPtsByTrack[dstTrack] = maxOf(prevPts ?: Long.MIN_VALUE, targetPts)
                    bufferInfo.presentationTimeUs = targetPts
                    muxer.writeSampleData(dstTrack, buffer, bufferInfo)
                    writtenSamples++
                    writtenBytes += sampleSize.toLong()
                    if (rawPts > maxSeenPtsUs) maxSeenPtsUs = rawPts

                    if (onProgress != null) {
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 250L) {
                            lastReportMs = now
                            val pct = if (maxDurationUs > 0L) {
                                ((maxSeenPtsUs * 100L) / maxDurationUs).toInt().coerceIn(0, 99)
                            } else if (totalInputBytes > 0L) {
                                ((writtenBytes * 100L) / totalInputBytes).toInt().coerceIn(0, 99)
                            } else {
                                null
                            }
                            val processedEst = if (totalInputBytes > 0L && maxDurationUs > 0L && pct != null) {
                                ((totalInputBytes * pct) / 100L).coerceAtMost(totalInputBytes)
                            } else {
                                writtenBytes.coerceAtMost(totalInputBytes.takeIf { it > 0L } ?: writtenBytes)
                            }
                            onProgress(stage, processedEst, totalInputBytes, pct)
                        }
                    }
                }
                if (extractor.advance()) {
                    nextCursor.hasSample = extractor.sampleTrackIndex >= 0
                    nextCursor.sampleTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                } else {
                    nextCursor.hasSample = false
                }
            }

            if (writtenSamples == 0L) {
                return RemuxOutcome(false, container, "No media samples could be written.")
            }
            muxer.stop()
            started = false
            onProgress?.invoke(stage, totalInputBytes, totalInputBytes, 99)
            return RemuxOutcome(true, container)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return RemuxOutcome(false, container, e.message ?: "Muxing failed")
        } finally {
            if (started) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            extractors.forEach { runCatching { it.release() } }
        }
    }

    /**
     * Streams an optional initialization segment followed by ordered media segment files
     * into [outputFile] using a constant 64 KB buffer (safe for low-RAM devices).
     */
    fun concatenateFilesStreaming(
        initFile: File?,
        segmentFiles: List<File>,
        outputFile: File,
        onProgress: ((processedBytes: Long, totalBytes: Long) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): Long {
        val initSize = if (initFile != null && initFile.exists() && initFile.length() > 0L) initFile.length() else 0L
        val expectedTotal = initSize + segmentFiles.sumOf { if (it.exists()) it.length().coerceAtLeast(0L) else 0L }
        val reportStep = (expectedTotal / 100L).coerceIn(128L * 1024L, 2L * 1024L * 1024L)
        val buf = ByteArray(64 * 1024)
        var total = 0L
        var lastReported = 0L
        val tmpOutput = File(outputFile.parentFile ?: File("."), "${outputFile.name}.assembling")
        if (tmpOutput.exists()) tmpOutput.delete()

        onProgress?.invoke(0L, expectedTotal)
        try {
            FileOutputStream(tmpOutput).use { out ->
                if (initFile != null && initFile.exists() && initFile.length() > 0L) {
                    FileInputStream(initFile).use { input ->
                        total = copyBuffered(input, out, buf, total, expectedTotal, reportStep, onProgress, isCancelled) { lastReported = it }
                    }
                }
                for (seg in segmentFiles) {
                    if (isCancelled()) throw CancellationException("Segment assembly cancelled")
                    if (!seg.exists() || seg.length() <= 0L) {
                        throw IllegalStateException("Missing or empty media segment: ${seg.name}")
                    }
                    FileInputStream(seg).use { input ->
                        total = copyBuffered(input, out, buf, total, expectedTotal, reportStep, onProgress, isCancelled) { lastReported = it }
                    }
                }
                out.flush()
            }
            if (isCancelled()) {
                runCatching { tmpOutput.delete() }
                throw CancellationException("Segment assembly cancelled")
            }
            if (outputFile.exists()) outputFile.delete()
            if (!tmpOutput.renameTo(outputFile)) {
                tmpOutput.copyTo(outputFile, overwrite = true, bufferSize = 65536)
                tmpOutput.delete()
            }
            if (lastReported != total || expectedTotal > 0L) {
                onProgress?.invoke(total, expectedTotal.coerceAtLeast(total))
            }
            return total
        } catch (ce: CancellationException) {
            runCatching { tmpOutput.delete() }
            throw ce
        } catch (e: Exception) {
            runCatching { tmpOutput.delete() }
            throw e
        }
    }

    private fun copyBuffered(
        input: FileInputStream,
        out: FileOutputStream,
        buf: ByteArray,
        initialTotal: Long,
        expectedTotal: Long,
        reportStep: Long,
        onProgress: ((processedBytes: Long, totalBytes: Long) -> Unit)?,
        isCancelled: () -> Boolean,
        onLastReported: (Long) -> Unit
    ): Long {
        var total = initialTotal
        var lastReported = initialTotal
        while (true) {
            if (isCancelled()) throw CancellationException("Segment assembly cancelled")
            val read = input.read(buf)
            if (read == -1) break
            out.write(buf, 0, read)
            total += read
            if (onProgress != null && (total - lastReported >= reportStep || (expectedTotal > 0L && total >= expectedTotal))) {
                lastReported = total
                onLastReported(lastReported)
                onProgress(total, expectedTotal)
            }
        }
        return total
    }

    fun looksLikeMp4(file: File): Boolean {
        val head = readHeaderBytes(file, 16) ?: return false
        return head.size >= 8 &&
            head[4] == 'f'.code.toByte() &&
            head[5] == 't'.code.toByte() &&
            head[6] == 'y'.code.toByte() &&
            head[7] == 'p'.code.toByte()
    }

    fun looksLikeWebmOrMkv(file: File): Boolean {
        val head = readHeaderBytes(file, 4) ?: return false
        return head.size >= 4 &&
            (head[0].toInt() and 0xFF) == 0x1A &&
            (head[1].toInt() and 0xFF) == 0x45 &&
            (head[2].toInt() and 0xFF) == 0xDF &&
            (head[3].toInt() and 0xFF) == 0xA3
    }

    fun looksLikeMpegTs(file: File): Boolean {
        val head = readHeaderBytes(file, 189) ?: return false
        return head.isNotEmpty() && head[0] == 0x47.toByte() &&
            (head.size < 189 || head[188] == 0x47.toByte())
    }

    /**
     * Checks that a downloaded output file exists, is non-empty, and matches basic container
     * magic bytes for known video/streaming formats so corrupted HTML/error pages are caught.
     */
    fun isPlausibleMediaOutput(file: File, fileName: String): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (file.length() < 16L) return ext !in setOf("mp4", "m4v", "m4a", "webm", "mkv", "ts")
        return when (ext) {
            "mp4", "m4v", "m4a" -> looksLikeMp4(file) || !looksLikeHtmlError(file)
            "webm", "mkv" -> looksLikeWebmOrMkv(file) || !looksLikeHtmlError(file)
            "ts", "m2ts" -> looksLikeMpegTs(file) || !looksLikeHtmlError(file)
            "mov", "avi", "flv", "3gp", "mpeg", "mpg" -> !looksLikeHtmlError(file)
            else -> true
        }
    }

    fun looksLikeHtmlError(file: File): Boolean {
        val head = readHeaderBytes(file, 128) ?: return false
        val text = String(head, Charsets.UTF_8).trimStart().lowercase()
        return text.startsWith("<!doctype html") || text.startsWith("<html") || text.startsWith("<?xml")
    }

    private fun readHeaderBytes(file: File, count: Int): ByteArray? = runCatching {
        if (!file.exists() || file.length() <= 0L) return@runCatching null
        FileInputStream(file).use { input ->
            val buf = ByteArray(count)
            val read = input.read(buf)
            if (read <= 0) null else buf.copyOf(read)
        }
    }.getOrNull()

    /**
     * Extracts an ISO language code token from user settings labels like "English (EN)" -> "en".
     */
    fun normalizeLanguagePreference(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val paren = Regex("\\(([a-zA-Z]{2,3})\\)").find(raw)?.groupValues?.getOrNull(1)
        if (!paren.isNullOrBlank()) return paren.lowercase()
        return raw.trim().lowercase().substringBefore(' ').substringBefore('-').substringBefore('_')
    }

    fun languageMatches(trackLang: String?, trackName: String?, preferredRaw: String?): Boolean {
        val pref = normalizeLanguagePreference(preferredRaw)
        if (pref.isBlank()) return false
        val lang = trackLang?.trim()?.lowercase().orEmpty()
        val name = trackName?.trim()?.lowercase().orEmpty()
        if (lang.isNotBlank() && (lang == pref || lang.startsWith("$pref-") || lang.startsWith("${pref}_") ||
                lang.take(2) == pref.take(2))
        ) {
            return true
        }
        val prefWordRegex = Regex("\\b${Regex.escape(pref)}\\b")
        return name.isNotBlank() && (prefWordRegex.containsMatchIn(name) ||
            (pref == "en" && name.contains("english")) ||
            (pref == "ur" && name.contains("urdu")) ||
            (pref == "hi" && name.contains("hindi")) ||
            (pref == "ar" && name.contains("arabic")) ||
            (pref == "es" && name.contains("spanish")) ||
            (pref == "fr" && name.contains("french")) ||
            (pref == "de" && name.contains("german")) ||
            (pref == "ja" && name.contains("japanese")) ||
            (pref == "ko" && name.contains("korean")) ||
            (pref == "zh" && name.contains("chinese")))
    }
}
