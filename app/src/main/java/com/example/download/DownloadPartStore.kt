package com.example.download

import com.example.data.local.DownloadChunkEntity
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Manages durable per-part files on disk for true multi-part downloading & crash-safe resume.
 *
 * Each part is stored sequentially in its own file:
 *   <activeDir>/parts/<downloadId>/part_000.bin
 *
 * Because the file's actual byte length on disk IS the ground truth, a sudden process kill
 * or power loss can never leave zero-filled holes or phantom DB progress.
 */
object DownloadPartStore {

    /** Minimum remaining bytes in a part before another idle worker may split it in half. */
    const val MIN_SPLIT_REMAINING_BYTES: Long = 1024L * 1024L // 1 MB

    /** Absolute ceiling on total parts (including dynamically split parts) per download. */
    const val MAX_TOTAL_PARTS: Int = 32

    /** Durable sidecar manifest inside each download's parts directory for self-healing resume. */
    const val MANIFEST_FILE_NAME: String = "parts.json"
    private const val MANIFEST_TEMP_FILE_NAME: String = "parts.json.tmp"

    fun partsDirFor(activeDir: File, downloadId: String): File =
        File(File(activeDir, "parts"), downloadId)

    fun partFileFor(activeDir: File, downloadId: String, chunkIndex: Int): File =
        File(partsDirFor(activeDir, downloadId), "part_%03d.bin".format(chunkIndex))

    fun partFileInDir(partsDir: File, chunkIndex: Int): File =
        File(partsDir, "part_%03d.bin".format(chunkIndex))

    fun expectedLength(chunk: DownloadChunkEntity): Long =
        (chunk.endByte - chunk.startByte + 1L).coerceAtLeast(0L)

    /**
     * Creates an initial evenly-distributed list of part records covering [0, totalBytes - 1].
     */
    fun createInitialChunks(downloadId: String, totalBytes: Long, partsCount: Int): List<DownloadChunkEntity> {
        val safeParts = partsCount.coerceIn(1, MAX_TOTAL_PARTS)
        if (totalBytes <= 0L) return emptyList()
        val effectiveParts = minOf(safeParts.toLong(), totalBytes).toInt().coerceAtLeast(1)
        val chunkSize = totalBytes / effectiveParts
        return (0 until effectiveParts).map { idx ->
            val start = idx * chunkSize
            val end = if (idx == effectiveParts - 1) totalBytes - 1L else (start + chunkSize - 1L)
            DownloadChunkEntity(
                downloadId = downloadId,
                chunkIndex = idx,
                startByte = start,
                endByte = end,
                currentByte = start,
                completed = false
            )
        }
    }

    /**
     * Adaptively chooses an optimal connection count based on file size and user-configured max,
     * avoiding wasted sockets on small files while scaling up to 32 for large transfers.
     */
    fun computeAdaptivePartCount(
        totalBytes: Long,
        configuredMax: Int,
        minPartSizeBytes: Long = 256L * 1024L
    ): Int {
        val maxAllowed = configuredMax.coerceIn(1, MAX_TOTAL_PARTS)
        if (totalBytes <= 0L || maxAllowed == 1) return 1
        val sizeTierMax = when {
            totalBytes <= 256L * 1024L -> 1
            totalBytes <= 2L * 1024L * 1024L -> 2
            totalBytes <= 8L * 1024L * 1024L -> 4
            totalBytes <= 24L * 1024L * 1024L -> 8
            totalBytes <= 64L * 1024L * 1024L -> 16
            else -> MAX_TOTAL_PARTS
        }
        val byMinSlice = (totalBytes / minPartSizeBytes.coerceAtLeast(1L)).toInt().coerceAtLeast(1)
        return minOf(maxAllowed, sizeTierMax, byMinSlice).coerceAtLeast(1)
    }

    /**
     * Checks that every segment file exists, matches its expected length, and covers [0, totalBytes - 1]
     * with zero gaps or overlaps.
     */
    fun validatePartsForAssembly(
        partsDir: File,
        chunks: List<DownloadChunkEntity>,
        totalBytes: Long
    ): Boolean {
        val sorted = chunks.sortedBy { it.startByte }
        if (!isValidPartition(sorted, totalBytes)) return false
        for (chunk in sorted) {
            val f = partFileInDir(partsDir, chunk.chunkIndex)
            if (!f.exists() || f.length() != expectedLength(chunk)) {
                return false
            }
        }
        return true
    }

    /**
     * Verifies whether a saved list of chunks forms a gap-free, non-overlapping partition
     * of [0, totalBytes - 1].
     */
    fun isValidPartition(chunks: List<DownloadChunkEntity>, totalBytes: Long): Boolean {
        if (chunks.isEmpty() || totalBytes <= 0L) return false
        val sorted = chunks.sortedBy { it.startByte }
        var expectedStart = 0L
        for (c in sorted) {
            if (c.startByte != expectedStart) return false
            if (c.endByte < c.startByte) return false
            expectedStart = c.endByte + 1L
        }
        return expectedStart == totalBytes
    }

    /**
     * Reconciles database chunk metadata against actual bytes flushed on disk.
     * - If a part file is shorter or missing, cursor rolls back to actual disk size.
     * - If a part file exceeds its range length, it is safely truncated to exact range length.
     * - Removes orphaned part files not referenced by any active chunk record.
     */
    fun reconcileChunksWithDisk(
        partsDir: File,
        chunks: List<DownloadChunkEntity>
    ): List<DownloadChunkEntity> {
        if (!partsDir.exists()) partsDir.mkdirs()
        val validFileNames = chunks.map { "part_%03d.bin".format(it.chunkIndex) }.toSet()
        partsDir.listFiles()?.forEach { f ->
            if (f.isFile &&
                f.name !in validFileNames &&
                f.name != MANIFEST_FILE_NAME &&
                f.name != MANIFEST_TEMP_FILE_NAME
            ) {
                runCatching { f.delete() }
            }
        }
        return chunks.sortedBy { it.startByte }.map { chunk ->
            val expLen = expectedLength(chunk)
            val file = partFileInDir(partsDir, chunk.chunkIndex)
            var actualLen = if (file.exists()) file.length().coerceAtLeast(0L) else 0L
            if (actualLen > expLen) {
                runCatching {
                    RandomAccessFile(file, "rw").use { raf -> raf.setLength(expLen) }
                }
                actualLen = expLen
            }
            val reconciledCursor = chunk.startByte + actualLen
            val completed = actualLen >= expLen && expLen > 0L
            chunk.copy(currentByte = reconciledCursor, completed = completed)
        }
    }

    /**
     * Computes actual persisted bytes across all part files on disk for a download.
     */
    fun totalBytesOnDisk(partsDir: File, chunks: List<DownloadChunkEntity>): Long {
        if (!partsDir.exists() || chunks.isEmpty()) return 0L
        return chunks.sumOf { chunk ->
            val expLen = expectedLength(chunk)
            val f = partFileInDir(partsDir, chunk.chunkIndex)
            if (f.exists()) f.length().coerceIn(0L, expLen) else 0L
        }
    }

    /**
     * Finds the remaining incomplete chunk with the largest remaining byte span and splits
     * it in half (1DM-style dynamic work stealing). Returns the updated parent chunk and
     * newly created upper-half chunk, or null if no eligible chunk can be split.
     */
    fun computeDynamicSplit(
        downloadId: String,
        currentChunks: List<DownloadChunkEntity>,
        currentCursors: Map<Int, Long>,
        nextChunkIndex: Int,
        maxTotalParts: Int = MAX_TOTAL_PARTS,
        minSplitRemainingBytes: Long = MIN_SPLIT_REMAINING_BYTES
    ): Pair<DownloadChunkEntity, DownloadChunkEntity>? {
        if (currentChunks.size >= maxTotalParts) return null
        val candidate = currentChunks
            .filter { !it.completed }
            .map { chunk ->
                val cursor = (currentCursors[chunk.chunkIndex] ?: chunk.currentByte)
                    .coerceIn(chunk.startByte, chunk.endByte + 1L)
                val remaining = (chunk.endByte - cursor + 1L).coerceAtLeast(0L)
                Triple(chunk, cursor, remaining)
            }
            .filter { (_, _, remaining) -> remaining >= minSplitRemainingBytes * 2L }
            .maxByOrNull { (_, _, remaining) -> remaining }
            ?: return null

        val (target, cursor, remaining) = candidate
        val splitOffset = remaining / 2L
        val newTargetEnd = cursor + splitOffset - 1L
        val newStart = newTargetEnd + 1L
        if (newTargetEnd < cursor || newStart > target.endByte) return null

        val updatedTarget = target.copy(
            endByte = newTargetEnd,
            currentByte = cursor,
            completed = false
        )
        val stolenChunk = DownloadChunkEntity(
            downloadId = downloadId,
            chunkIndex = nextChunkIndex,
            startByte = newStart,
            endByte = target.endByte,
            currentByte = newStart,
            completed = false
        )
        return updatedTarget to stolenChunk
    }

    /**
     * Assembles all verified part files in ascending byte order into [destinationFile]
     * using zero-copy FileChannel transfers, verifying the final byte count exactly matches
     * [totalBytes]. Writes to a temp file first and atomically renames on success.
     */
    fun assemblePartsToFile(
        partsDir: File,
        chunks: List<DownloadChunkEntity>,
        totalBytes: Long,
        destinationFile: File,
        onProgress: ((writtenBytes: Long, totalBytes: Long) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        val sorted = chunks.sortedBy { it.startByte }
        if (!validatePartsForAssembly(partsDir, sorted, totalBytes)) return false

        val tmpOutput = File(destinationFile.parentFile, "${destinationFile.name}.assembling")
        if (tmpOutput.exists()) tmpOutput.delete()

        var writtenTotal = 0L
        var lastReported = 0L
        val reportStep = (totalBytes / 100L).coerceIn(128L * 1024L, 2L * 1024L * 1024L)
        onProgress?.invoke(0L, totalBytes)
        try {
            FileOutputStream(tmpOutput).use { fos ->
                val outChannel = fos.channel
                for (chunk in sorted) {
                    if (isCancelled()) {
                        runCatching { tmpOutput.delete() }
                        return false
                    }
                    val partFile = partFileInDir(partsDir, chunk.chunkIndex)
                    FileInputStream(partFile).use { fis ->
                        val inChannel = fis.channel
                        val size = inChannel.size()
                        var pos = 0L
                        while (pos < size) {
                            if (isCancelled()) {
                                runCatching { tmpOutput.delete() }
                                return false
                            }
                            val transferred = transferChunkSafely(inChannel, pos, size - pos, outChannel)
                            if (transferred <= 0L) {
                                throw IllegalStateException("Zero bytes transferred assembling part ${chunk.chunkIndex}")
                            }
                            pos += transferred
                            writtenTotal += transferred
                            if (writtenTotal - lastReported >= reportStep || writtenTotal == totalBytes) {
                                lastReported = writtenTotal
                                onProgress?.invoke(writtenTotal, totalBytes)
                            }
                        }
                    }
                }
                fos.flush()
            }
            if (isCancelled() || writtenTotal != totalBytes || tmpOutput.length() != totalBytes) {
                tmpOutput.delete()
                return false
            }
            if (destinationFile.exists()) destinationFile.delete()
            if (!tmpOutput.renameTo(destinationFile)) {
                tmpOutput.copyTo(destinationFile, overwrite = true, bufferSize = 65536)
                tmpOutput.delete()
            }
            val ok = destinationFile.exists() && destinationFile.length() == totalBytes
            if (ok) onProgress?.invoke(totalBytes, totalBytes)
            return ok
        } catch (_: Exception) {
            runCatching { tmpOutput.delete() }
            return false
        }
    }

    /**
     * When a server unexpectedly drops Range support mid-download, extracts any verified
     * contiguous byte prefix starting from offset 0 into [singleStreamPartFile] so the
     * single-stream fallback preserves downloaded bytes instead of restarting from 0.
     */
    fun extractContiguousPrefixToFile(
        partsDir: File,
        chunks: List<DownloadChunkEntity>,
        singleStreamPartFile: File
    ): Long {
        val sorted = chunks.sortedBy { it.startByte }
        if (sorted.isEmpty() || sorted.first().startByte != 0L) return 0L

        val tmpFile = File(singleStreamPartFile.parentFile, "${singleStreamPartFile.name}.prefix")
        if (tmpFile.exists()) tmpFile.delete()

        var contiguousBytes = 0L
        runCatching {
            FileOutputStream(tmpFile).use { fos ->
                val outChannel = fos.channel
                for (chunk in sorted) {
                    if (chunk.startByte != contiguousBytes) break
                    val partFile = partFileInDir(partsDir, chunk.chunkIndex)
                    if (!partFile.exists() || partFile.length() <= 0L) break
                    val expLen = expectedLength(chunk)
                    val copyLen = minOf(partFile.length(), expLen)
                    FileInputStream(partFile).use { fis ->
                        val inChannel = fis.channel
                        var pos = 0L
                        while (pos < copyLen) {
                            val transferred = transferChunkSafely(inChannel, pos, copyLen - pos, outChannel)
                            if (transferred <= 0L) break
                            pos += transferred
                            contiguousBytes += transferred
                        }
                    }
                    if (copyLen < expLen) break
                }
            }
            if (contiguousBytes > 0L) {
                if (singleStreamPartFile.exists()) singleStreamPartFile.delete()
                if (!tmpFile.renameTo(singleStreamPartFile)) {
                    tmpFile.copyTo(singleStreamPartFile, overwrite = true, bufferSize = 65536)
                    tmpFile.delete()
                }
            } else {
                tmpFile.delete()
            }
        }.onFailure {
            runCatching { tmpFile.delete() }
            contiguousBytes = 0L
        }
        return contiguousBytes
    }

    fun saveManifest(
        partsDir: File,
        downloadId: String,
        totalBytes: Long,
        chunks: List<DownloadChunkEntity>
    ): Boolean = runCatching {
        if (totalBytes <= 0L || !isValidPartition(chunks, totalBytes)) return@runCatching false
        if (!partsDir.exists()) partsDir.mkdirs()
        val array = JSONArray()
        chunks.sortedBy { it.startByte }.forEach { c ->
            array.put(
                JSONObject()
                    .put("chunkIndex", c.chunkIndex)
                    .put("startByte", c.startByte)
                    .put("endByte", c.endByte)
                    .put("currentByte", c.currentByte)
                    .put("completed", c.completed)
                    .put("retryCount", c.retryCount)
            )
        }
        val payload = JSONObject()
            .put("version", 1)
            .put("downloadId", downloadId)
            .put("totalBytes", totalBytes)
            .put("chunks", array)
            .toString()

        val tmpFile = File(partsDir, MANIFEST_TEMP_FILE_NAME)
        val manifestFile = File(partsDir, MANIFEST_FILE_NAME)
        tmpFile.writeText(payload, Charsets.UTF_8)
        if (!tmpFile.renameTo(manifestFile)) {
            if (manifestFile.exists()) manifestFile.delete()
            tmpFile.copyTo(manifestFile, overwrite = true)
            tmpFile.delete()
        }
        manifestFile.exists() && manifestFile.length() > 0L
    }.getOrDefault(false)

    fun loadManifest(
        partsDir: File,
        expectedDownloadId: String,
        expectedTotalBytes: Long
    ): List<DownloadChunkEntity>? = runCatching {
        val manifestFile = File(partsDir, MANIFEST_FILE_NAME)
        if (!manifestFile.exists() || !manifestFile.isFile) return@runCatching null
        val root = JSONObject(manifestFile.readText(Charsets.UTF_8))
        val id = root.optString("downloadId")
        val total = root.optLong("totalBytes", -1L)
        if (id != expectedDownloadId || total <= 0L || (expectedTotalBytes > 0L && total != expectedTotalBytes)) {
            return@runCatching null
        }
        val arr = root.optJSONArray("chunks") ?: return@runCatching null
        val loaded = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(
                    DownloadChunkEntity(
                        downloadId = expectedDownloadId,
                        chunkIndex = obj.optInt("chunkIndex", -1),
                        startByte = obj.optLong("startByte", -1L),
                        endByte = obj.optLong("endByte", -1L),
                        currentByte = obj.optLong("currentByte", 0L),
                        completed = obj.optBoolean("completed", false),
                        retryCount = obj.optInt("retryCount", 0)
                    )
                )
            }
        }
        if (loaded.any { it.chunkIndex < 0 } || !isValidPartition(loaded, total)) {
            return@runCatching null
        }
        loaded
    }.getOrNull()

    fun deletePartsDir(activeDir: File, downloadId: String) {
        runCatching { partsDirFor(activeDir, downloadId).deleteRecursively() }
    }

    private fun transferChunkSafely(
        src: FileChannel,
        position: Long,
        count: Long,
        dst: FileChannel
    ): Long {
        val capped = minOf(count, 8L * 1024L * 1024L) // 8 MB steps for Android FileChannel reliability
        return src.transferTo(position, capped, dst)
    }
}
