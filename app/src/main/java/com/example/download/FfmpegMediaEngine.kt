package com.example.download

import android.media.MediaMetadataRetriever
import android.os.Build
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

data class FfmpegStreamProgress(
    val outputBytes: Long,
    val timeMs: Long,
    val bitrateKbps: Double
)

data class FfmpegMuxResult(
    val success: Boolean,
    val outputFile: File,
    val extension: String,
    val mimeType: String,
    val errorMessage: String = ""
)

/**
 * Safe wrapper around FFmpegKit (maintained LGPL https build) supporting:
 * - RTMP / RTMPS / RTSP / MMS / MMST / MMSH / Smooth Streaming (.ism/.ismc/.isml) capture
 * - Lossless container remuxing (-c copy) for MP4, MKV, MOV, WebM, TS, M4A, MP3
 * - Fallback remuxing when native MediaMuxer rejects codecs/containers (e.g., AC3/EAC3/FLAC/AV1/VP9)
 * - Graceful stop & finalization for live streams
 *
 * Uses argument arrays exclusively (never shell string interpolation) and safely
 * disables native execution on Robolectric/JVM unit tests.
 */
object FfmpegMediaEngine {

    val SUPPORTED_OUTPUT_CONTAINERS = listOf("auto", "mp4", "mkv", "mov", "webm", "ts", "m4a", "mp3")

    private val ALLOWED_SCHEMES = setOf("http", "https", "rtmp", "rtmps", "rtsp", "rtsps", "mms", "mmst", "mmsh")
    private val FFMPEG_EXCLUSIVE_SCHEMES = setOf("rtmp", "rtmps", "rtsp", "rtsps", "mms", "mmst", "mmsh")

    private val activeSessions = ConcurrentHashMap<String, Long>()

    @Volatile
    private var availabilityCache: Boolean? = null

    fun isAvailable(): Boolean {
        availabilityCache?.let { return it }
        val isRobolectric = runCatching {
            Build.FINGERPRINT.equals("robolectric", ignoreCase = true) ||
                Build.BRAND.equals("robolectric", ignoreCase = true)
        }.getOrDefault(true)
        if (isRobolectric) {
            availabilityCache = false
            return false
        }
        val ok = runCatching {
            Class.forName("com.arthenica.ffmpegkit.FFmpegKit")
            // Verify native library linkage via a lightweight static access
            com.arthenica.ffmpegkit.FFmpegKitConfig.getVersion() != null
        }.getOrDefault(false)
        availabilityCache = ok
        return ok
    }

    fun isSupportedDownloadUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val scheme = runCatching { URI(trimmed).scheme?.lowercase() }.getOrNull()
            ?: trimmed.substringBefore("://", "").lowercase()
        return scheme in ALLOWED_SCHEMES
    }

    fun isFfmpegProtocolUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val scheme = runCatching { URI(trimmed).scheme?.lowercase() }.getOrNull()
            ?: trimmed.substringBefore("://", "").lowercase()
        if (scheme in FFMPEG_EXCLUSIVE_SCHEMES) return true

        val cleanLower = trimmed.lowercase().substringBefore('?').substringBefore('#')
        return cleanLower.endsWith(".ism") ||
            cleanLower.endsWith(".ismc") ||
            cleanLower.endsWith(".isml") ||
            cleanLower.contains(".ism/manifest") ||
            cleanLower.contains(".isml/manifest")
    }

    fun isSmoothStreamingUrl(url: String): Boolean {
        val cleanLower = url.trim().lowercase().substringBefore('?').substringBefore('#')
        return cleanLower.endsWith(".ism") ||
            cleanLower.endsWith(".ismc") ||
            cleanLower.endsWith(".isml") ||
            cleanLower.contains(".ism/manifest") ||
            cleanLower.contains(".isml/manifest")
    }

    fun normalizeOutputContainer(raw: String?): String {
        val cleaned = raw?.trim()?.lowercase()?.removePrefix(".").orEmpty()
        return when (cleaned) {
            "", "auto", "default" -> ""
            "mpegts", "m2ts" -> "ts"
            "matroska" -> "mkv"
            "mp4", "mkv", "mov", "webm", "ts", "m4a", "mp3" -> cleaned
            else -> ""
        }
    }

    fun containerMimeType(container: String): String = when (normalizeOutputContainer(container)) {
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "ts" -> "video/mp2t"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        else -> "video/mp4"
    }

    fun sanitizeHeaderBlock(headers: Map<String, String>): String {
        if (headers.isEmpty()) return ""
        val sb = StringBuilder()
        headers.forEach { (rawKey, rawVal) ->
            val key = rawKey.replace("\r", "").replace("\n", "").trim()
            val value = rawVal.replace("\r", "").replace("\n", "").trim()
            if (key.isNotEmpty() && value.isNotEmpty() && !key.equals("Host", ignoreCase = true) &&
                !key.equals("Content-Length", ignoreCase = true)
            ) {
                sb.append(key).append(": ").append(value).append("\r\n")
            }
        }
        return sb.toString()
    }

    fun buildRecordArgs(
        url: String,
        headers: Map<String, String>,
        outputPath: String,
        outputContainer: String = "",
        audioOnly: Boolean = false
    ): Array<String> {
        val cleanUrl = url.trim()
        require(isSupportedDownloadUrl(cleanUrl)) { "Unsupported stream URL scheme." }
        val normalizedExt = normalizeOutputContainer(outputContainer).ifBlank {
            if (audioOnly) "m4a" else "mkv"
        }
        val effectiveAudioOnly = audioOnly || normalizedExt == "m4a" || normalizedExt == "mp3"
        val scheme = runCatching { URI(cleanUrl).scheme?.lowercase() }.getOrNull().orEmpty()
        val isHttp = scheme == "http" || scheme == "https"

        val args = mutableListOf(
            "-y",
            "-hide_banner",
            "-loglevel", "warning",
            "-nostdin"
        )

        if (isHttp) {
            args.addAll(listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5"))
            val headerBlock = sanitizeHeaderBlock(headers)
            if (headerBlock.isNotEmpty()) {
                args.addAll(listOf("-headers", headerBlock))
            }
            headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                ?.replace("\r", "")?.replace("\n", "")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { ua ->
                    args.addAll(listOf("-user_agent", ua))
                }
        } else if (scheme == "rtsp" || scheme == "rtsps") {
            args.addAll(listOf("-rtsp_transport", "tcp"))
        }

        args.addAll(listOf("-i", cleanUrl))

        if (effectiveAudioOnly) {
            args.add("-vn")
            if (normalizedExt == "mp3") {
                args.addAll(listOf("-c:a", "libmp3lame", "-q:a", "2"))
            } else {
                args.addAll(listOf("-c:a", "copy"))
            }
        } else {
            args.addAll(listOf("-c", "copy"))
        }

        if (normalizedExt == "mp4" || normalizedExt == "mov" || normalizedExt == "m4a") {
            args.addAll(listOf("-movflags", "+faststart"))
        }

        if (normalizedExt == "ts") {
            args.addAll(listOf("-f", "mpegts"))
        } else if (normalizedExt == "mkv") {
            args.addAll(listOf("-f", "matroska"))
        }

        args.add(outputPath)
        return args.toTypedArray()
    }

    fun buildRemuxArgs(
        inputFiles: List<File>,
        outputPath: String,
        targetContainer: String,
        audioOnly: Boolean = false,
        subtitleFile: File? = null
    ): Array<String> {
        require(inputFiles.isNotEmpty()) { "At least one input file is required for remuxing." }
        val ext = normalizeOutputContainer(targetContainer).ifBlank {
            if (audioOnly) "m4a" else "mp4"
        }
        val effectiveAudioOnly = audioOnly || ext == "m4a" || ext == "mp3"

        val args = mutableListOf(
            "-y",
            "-hide_banner",
            "-loglevel", "warning",
            "-nostdin"
        )

        inputFiles.forEach { file ->
            args.addAll(listOf("-i", file.absolutePath))
        }
        val hasSubtitle = !effectiveAudioOnly && subtitleFile != null && subtitleFile.exists() && subtitleFile.length() > 0L
        if (!effectiveAudioOnly && subtitleFile != null && subtitleFile.exists() && subtitleFile.length() > 0L) {
            args.addAll(listOf("-i", subtitleFile.absolutePath))
        }

        if (effectiveAudioOnly) {
            args.add("-vn")
            if (ext == "mp3") {
                args.addAll(listOf("-c:a", "libmp3lame", "-q:a", "2"))
            } else {
                args.addAll(listOf("-c:a", "copy"))
            }
        } else {
            if (inputFiles.size >= 2) {
                args.addAll(listOf("-map", "0:v:0?", "-map", "1:a:0?"))
                if (hasSubtitle) {
                    args.addAll(listOf("-map", "2:s:0?"))
                }
            } else if (hasSubtitle) {
                args.addAll(listOf("-map", "0", "-map", "1:s:0?"))
            }
            args.addAll(listOf("-c:v", "copy", "-c:a", "copy"))
            if (hasSubtitle) {
                when (ext) {
                    "mp4", "mov" -> args.addAll(listOf("-c:s", "mov_text"))
                    "mkv" -> args.addAll(listOf("-c:s", "copy"))
                    else -> args.add("-sn")
                }
            }
        }

        if (ext == "mp4" || ext == "mov" || ext == "m4a") {
            args.addAll(listOf("-movflags", "+faststart"))
        } else if (ext == "ts") {
            args.addAll(listOf("-f", "mpegts"))
        } else if (ext == "mkv") {
            args.addAll(listOf("-f", "matroska"))
        }

        args.add(outputPath)
        return args.toTypedArray()
    }

    fun isSessionActive(downloadId: String): Boolean = activeSessions.containsKey(downloadId)

    fun activeSessionIds(): Set<String> = HashSet(activeSessions.keys)

    /**
     * Removes orphaned FFmpeg temp files (*_remux.*, *.muxtmp, *_ffmpeg.*) inside [activeDir]
     * and its immediate subdirectories without touching files owned by active downloads or
     * active FFmpeg sessions.
     */
    fun cleanupOrphanedTempFiles(activeDir: File, activeDownloadIds: Set<String>): Int {
        if (!activeDir.exists() || !activeDir.isDirectory) return 0
        val protectedIds = HashSet<String>(activeDownloadIds).apply { addAll(activeSessions.keys) }
        var removed = 0

        fun sweepFile(file: File) {
            if (!file.isFile) return
            if (isOrphanedFfmpegTempFile(file.name, protectedIds)) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
        }

        activeDir.listFiles()?.forEach { entry ->
            when {
                entry.isFile -> sweepFile(entry)
                entry.isDirectory && (entry.name.startsWith("hls_") || entry.name.startsWith("dash_")) -> {
                    val ownerId = entry.name.removePrefix("hls_").removePrefix("dash_")
                    if (ownerId !in protectedIds) {
                        entry.listFiles()?.forEach(::sweepFile)
                    }
                }
                entry.isDirectory && entry.name == "parts" -> {
                    entry.listFiles()?.forEach { partSub ->
                        if (partSub.isDirectory && partSub.name !in protectedIds) {
                            partSub.listFiles()?.forEach(::sweepFile)
                        }
                    }
                }
            }
        }
        return removed
    }

    internal fun isOrphanedFfmpegTempFile(fileName: String, protectedIds: Set<String>): Boolean {
        val lower = fileName.lowercase()
        val isFfmpegTemp = lower.endsWith(".muxtmp") ||
            lower.contains("_remux.") ||
            lower.contains("_ffmpeg.")
        if (!isFfmpegTemp) return false
        return protectedIds.none { id ->
            id.isNotBlank() && (fileName.startsWith("${id}_") || fileName.startsWith("${id}."))
        }
    }

    fun cancelSession(downloadId: String) {
        val sessionId = activeSessions.remove(downloadId) ?: return
        if (sessionId <= 0L || !isAvailable()) return
        runCatching {
            FFmpegKit.cancel(sessionId)
        }
    }

    suspend fun recordStreamToFile(
        downloadId: String,
        url: String,
        headers: Map<String, String>,
        outputFile: File,
        outputContainer: String = "",
        audioOnly: Boolean = false,
        shouldStop: () -> Boolean = { false },
        onProgress: suspend (FfmpegStreamProgress) -> Unit = {}
    ): FfmpegMuxResult = withContext(Dispatchers.IO) {
        val targetExt = normalizeOutputContainer(outputContainer).ifBlank {
            if (audioOnly) "m4a" else "mkv"
        }
        val mime = containerMimeType(targetExt)

        if (!isSupportedDownloadUrl(url)) {
            return@withContext FfmpegMuxResult(false, outputFile, targetExt, mime, "Unsupported stream URL scheme.")
        }
        if (!isAvailable()) {
            return@withContext FfmpegMuxResult(
                false,
                outputFile,
                targetExt,
                mime,
                "FFmpeg engine is unavailable on this runtime."
            )
        }

        if (activeSessions.putIfAbsent(downloadId, -1L) != null) {
            return@withContext FfmpegMuxResult(
                false,
                outputFile,
                targetExt,
                mime,
                "Another FFmpeg session is already active for this download."
            )
        }

        val dirOk = runCatching {
            outputFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
            if (outputFile.exists() && !outputFile.delete()) false else true
        }.getOrDefault(false)
        if (!dirOk) {
            activeSessions.remove(downloadId, -1L)
            return@withContext FfmpegMuxResult(false, outputFile, targetExt, mime, "Unable to prepare output file.")
        }

        val args = try {
            buildRecordArgs(
                url = url,
                headers = headers,
                outputPath = outputFile.absolutePath,
                outputContainer = targetExt,
                audioOnly = audioOnly
            )
        } catch (e: Throwable) {
            activeSessions.remove(downloadId, -1L)
            return@withContext FfmpegMuxResult(false, outputFile, targetExt, mime, e.message ?: "Invalid FFmpeg arguments")
        }

        val finished = AtomicBoolean(false)
        val lastTimeMs = AtomicLong(0L)
        val lastBitrate = AtomicReference(0.0)
        val resultSession = AtomicReference<FFmpegSession?>(null)
        val stopRequested = AtomicBoolean(false)
        var ownedSessionId = -1L

        val session = try {
            FFmpegKit.executeWithArgumentsAsync(
                args,
                { completed ->
                    resultSession.set(completed)
                    finished.set(true)
                },
                null,
                { stats ->
                    lastTimeMs.set(stats.time.toLong().coerceAtLeast(0L))
                    lastBitrate.set(stats.bitrate.coerceAtLeast(0.0))
                }
            )
        } catch (e: Throwable) {
            activeSessions.remove(downloadId, -1L)
            return@withContext FfmpegMuxResult(false, outputFile, targetExt, mime, e.message ?: "Failed to start FFmpeg session")
        }
        ownedSessionId = session.sessionId
        activeSessions[downloadId] = ownedSessionId

        try {
            while (!finished.get()) {
                if (shouldStop() && stopRequested.compareAndSet(false, true)) {
                    runCatching { FFmpegKit.cancel(ownedSessionId) }
                }
                val bytes = if (outputFile.exists()) outputFile.length().coerceAtLeast(0L) else 0L
                runCatching {
                    onProgress(
                        FfmpegStreamProgress(
                            outputBytes = bytes,
                            timeMs = lastTimeMs.get(),
                            bitrateKbps = lastBitrate.get()
                        )
                    )
                }
                delay(450L)
            }
        } finally {
            if (!finished.get()) {
                runCatching { FFmpegKit.cancel(ownedSessionId) }
            }
            activeSessions.remove(downloadId, ownedSessionId)
        }

        val completed = resultSession.get()
        val returnCode = completed?.returnCode
        val hasUsableOutput = outputFile.exists() && outputFile.length() > 1024L
        val succeeded = ReturnCode.isSuccess(returnCode) ||
            (ReturnCode.isCancel(returnCode) && stopRequested.get() && hasUsableOutput)

        if (succeeded && hasUsableOutput) {
            FfmpegMuxResult(true, outputFile, targetExt, mime)
        } else {
            runCatching { if (outputFile.exists()) outputFile.delete() }
            val failSummary = completed?.failStackTrace?.take(200)
                ?: completed?.output?.lines()?.lastOrNull { it.isNotBlank() }?.take(180)
                ?: "Stream recording failed."
            FfmpegMuxResult(false, outputFile, targetExt, mime, failSummary)
        }
    }

    fun probeDurationMs(file: File): Long {
        if (!file.exists() || file.length() <= 0L) return 0L
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    suspend fun remuxWithFfmpeg(
        downloadId: String,
        inputFiles: List<File>,
        outputFile: File,
        targetContainer: String,
        audioOnly: Boolean = false,
        subtitleFile: File? = null,
        expectedDurationMs: Long = 0L,
        onProgress: ((stage: TransferStage, percent: Int?, processedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): FfmpegMuxResult = MediaMergeCoordinator.withMergePermit {
        val ext = normalizeOutputContainer(targetContainer).ifBlank {
            if (audioOnly) "m4a" else "mp4"
        }
        val mime = containerMimeType(ext)

        if (!isAvailable()) {
            return@withMergePermit FfmpegMuxResult(
                false,
                outputFile,
                ext,
                mime,
                "FFmpeg engine is unavailable on this runtime."
            )
        }
        val validInputs = inputFiles.filter { it.exists() && it.length() > 0L }
        if (validInputs.isEmpty()) {
            return@withMergePermit FfmpegMuxResult(false, outputFile, ext, mime, "No valid media input files found.")
        }

        val totalInputBytes = validInputs.sumOf { it.length().coerceAtLeast(0L) }
        val isTranscoding = ext == "mp3"
        val stage = when {
            isTranscoding -> TransferStage.CONVERTING
            validInputs.size >= 2 -> TransferStage.MERGING
            else -> TransferStage.REMUXING
        }
        val resolvedDurationMs = if (expectedDurationMs > 0L) {
            expectedDurationMs
        } else {
            validInputs.maxOfOrNull { probeDurationMs(it) } ?: 0L
        }

        if (activeSessions.putIfAbsent(downloadId, -1L) != null) {
            return@withMergePermit FfmpegMuxResult(
                false,
                outputFile,
                ext,
                mime,
                "Another FFmpeg session is already active for this download."
            )
        }

        val parentDir = outputFile.parentFile ?: File(".")
        val tmpOutput = File(parentDir, "${outputFile.name}.muxtmp")
        val prepOk = runCatching {
            if (!parentDir.exists()) parentDir.mkdirs()
            if (tmpOutput.exists() && !tmpOutput.delete()) false else true
        }.getOrDefault(false)
        if (!prepOk) {
            activeSessions.remove(downloadId, -1L)
            return@withMergePermit FfmpegMuxResult(false, outputFile, ext, mime, "Unable to prepare temporary mux output.")
        }

        val args = try {
            buildRemuxArgs(
                inputFiles = validInputs,
                outputPath = tmpOutput.absolutePath,
                targetContainer = ext,
                audioOnly = audioOnly,
                subtitleFile = subtitleFile
            )
        } catch (e: Throwable) {
            activeSessions.remove(downloadId, -1L)
            return@withMergePermit FfmpegMuxResult(false, outputFile, ext, mime, e.message ?: "Invalid remux arguments")
        }

        runCatching { onProgress?.invoke(stage, if (resolvedDurationMs > 0L) 0 else null, 0L, totalInputBytes) }
        val lastEmitMs = AtomicLong(0L)
        var ownedSessionId = -1L

        val session = try {
            suspendCancellableCoroutine<FFmpegSession> { cont ->
                val started = FFmpegKit.executeWithArgumentsAsync(
                    args,
                    { completed ->
                        activeSessions.remove(downloadId, completed.sessionId)
                        if (cont.isActive) cont.resume(completed)
                    },
                    null,
                    { stats ->
                        if (onProgress != null) {
                            val now = System.currentTimeMillis()
                            val prev = lastEmitMs.get()
                            if (now - prev >= 300L && lastEmitMs.compareAndSet(prev, now)) {
                                val currentTimeMs = stats.time.toLong().coerceAtLeast(0L)
                                val pct = if (resolvedDurationMs > 0L && currentTimeMs > 0L) {
                                    ((currentTimeMs * 100L) / resolvedDurationMs).toInt().coerceIn(0, 99)
                                } else {
                                    null
                                }
                                val sizeOut = stats.size.takeIf { it > 0L }
                                    ?: if (tmpOutput.exists()) tmpOutput.length().coerceAtLeast(0L) else 0L
                                val processed = when {
                                    pct != null && totalInputBytes > 0L -> ((totalInputBytes * pct) / 100L).coerceAtMost(totalInputBytes)
                                    sizeOut > 0L -> sizeOut
                                    else -> 0L
                                }
                                runCatching { onProgress(stage, pct, processed, totalInputBytes) }
                            }
                        }
                    }
                )
                ownedSessionId = started.sessionId
                activeSessions[downloadId] = ownedSessionId
                cont.invokeOnCancellation {
                    activeSessions.remove(downloadId, ownedSessionId)
                    runCatching { FFmpegKit.cancel(ownedSessionId) }
                    runCatching { tmpOutput.delete() }
                }
            }
        } catch (t: Throwable) {
            if (ownedSessionId > 0L) {
                activeSessions.remove(downloadId, ownedSessionId)
            } else {
                activeSessions.remove(downloadId, -1L)
            }
            runCatching { tmpOutput.delete() }
            if (t is kotlinx.coroutines.CancellationException) throw t
            return@withMergePermit FfmpegMuxResult(false, outputFile, ext, mime, t.message ?: "FFmpeg remux failed.")
        }

        val ok = ReturnCode.isSuccess(session.returnCode) && tmpOutput.exists() && tmpOutput.length() > 0L
        if (ok && StreamContainerMuxer.replaceFileSafely(tmpOutput, outputFile)) {
            runCatching {
                onProgress?.invoke(stage, 99, outputFile.length().coerceAtLeast(totalInputBytes), totalInputBytes.coerceAtLeast(outputFile.length()))
            }
            FfmpegMuxResult(true, outputFile, ext, mime)
        } else {
            runCatching { tmpOutput.delete() }
            val msg = session.output?.lines()?.lastOrNull { it.isNotBlank() }?.take(180)
                ?: "FFmpeg remux failed."
            FfmpegMuxResult(false, outputFile, ext, mime, msg)
        }
    }
}
