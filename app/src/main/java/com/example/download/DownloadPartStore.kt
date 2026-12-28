package com.example.download

import com.example.data.local.DownloadChunkEntity
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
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

    /** Adaptive profile caps so downloads never automatically saturate sockets or RAM. */
    const val BALANCED_MAX_PARTS: Int = 4
    const val PERFORMANCE_MAX_PARTS: Int = 8
    const val ADVANCED_MAX_PARTS: Int = 16

    /** Default hard ceiling on total parts (including dynamically split parts) per download. */
    const val MAX_TOTAL_PARTS: Int = ADVANCED_MAX_PARTS

    /** Durable sidecar manifest inside each download's parts directory for self-healing resume. */
    const val MANIFEST_FILE_NAME: String = "parts.json"
    private const val MANIFEST_TEMP_FILE_NAME: String = "parts.json.tmp"
    private const val MANIFEST_VERSION: Int = 2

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
     * keeping socket usage conservative on mobile devices (max 16).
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
            totalBytes <= 8L * 1024L * 1024L -> BALANCED_MAX_PARTS
            totalBytes <= 64L * 1024L * 1024L -> PERFORMANCE_MAX_PARTS
            else -> ADVANCED_MAX_PARTS
        }
        val byMinSlice = (totalBytes / minPartSizeBytes.coerceAtLeast(1L)).toInt().coerceAtLeast(1)
        return minOf(maxAllowed, sizeTierMax, byMinSlice).coerceAtLeast(1)
    }

    enum class PartIssueType {
        NO_CHUNKS,
        INVALID_TOTAL_SIZE,
        DUPLICATE_INDEX,
        INVALID_RANGE,
        GAP_OR_OVERLAP,
        TOTAL_MISMATCH,
        MISSING_FILE,
        UNREADABLE_FILE,
        INCOMPLETE_FILE,
        OVERSIZED_FILE,
        CHECKSUM_MISMATCH
    }

    data class PartIssue(
        val type: PartIssueType,
        val chunkIndex: Int?,
        val detail: String
    )

    data class AssemblyInspection(
        val isReady: Boolean,
        val totalParts: Int,
        val validParts: Int,
        val issues: List<PartIssue>
    ) {
        val affectedPartIndexes: List<Int>
            get() = issues.mapNotNull { it.chunkIndex }.distinct()

        fun summarize(): String {
            if (isReady) return "All $totalParts part(s) verified."
            val first = issues.firstOrNull()?.detail ?: "Invalid part state."
            return if (issues.size > 1) "$first (+${issues.size - 1} more issue(s))" else first
        }
    }

    /**
     * Thoroughly inspects all chunks and part files on disk before assembly.
     * Verifies unique non-negative indexes, gap-free non-overlapping byte ranges covering
     * [0, totalBytes - 1], file existence/readability, exact expected length, and optional SHA-256.
     */
    fun inspectPartsForAssembly(
        partsDir: File,
        chunks: List<DownloadChunkEntity>,
        totalBytes: Long,
        checksums: Map<Int, String> = emptyMap()
    ): AssemblyInspection {
        if (chunks.isEmpty()) {
            return AssemblyInspection(
                isReady = false,
                totalParts = 0,
                validParts = 0,
                issues = listOf(PartIssue(PartIssueType.NO_CHUNKS, null, "No part records found."))
            )
        }
        if (totalBytes <= 0L) {
            return AssemblyInspection(
                isReady = false,
                totalParts = chunks.size,
                validParts = 0,
                issues = listOf(PartIssue(PartIssueType.INVALID_TOTAL_SIZE, null, "Expected file size is unknown."))
            )
        }

        val issues = mutableListOf<PartIssue>()
        val seenIndexes = HashSet<Int>(chunks.size)
        val seenNames = HashSet<String>(chunks.size)
        val sorted = chunks.sortedBy { it.startByte }
        var expectedStart = 0L
        var validCount = 0

        for (chunk in sorted) {
            if (chunk.chunkIndex < 0) {
                issues.add(PartIssue(PartIssueType.INVALID_RANGE, chunk.chunkIndex, "Negative part index ${chunk.chunkIndex}."))
                continue
            }
            val physicalName = "part_%03d.bin".format(chunk.chunkIndex)
            if (!seenIndexes.add(chunk.chunkIndex) || !seenNames.add(physicalName)) {
                issues.add(PartIssue(PartIssueType.DUPLICATE_INDEX, chunk.chunkIndex, "Duplicate part index #${chunk.chunkIndex}."))
                continue
            }
            if (chunk.startByte < 0L || chunk.endByte < chunk.startByte) {
                issues.add(
                    PartIssue(
                        PartIssueType.INVALID_RANGE,
                        chunk.chunkIndex,
                        "Invalid byte range on part #${chunk.chunkIndex} (${chunk.startByte}..${chunk.endByte})."
                    )
                )
                continue
            }
            if (chunk.startByte != expectedStart) {
                issues.add(
                    PartIssue(
                        PartIssueType.GAP_OR_OVERLAP,
                        chunk.chunkIndex,
                        "Byte gap or overlap at part #${chunk.chunkIndex} (expected start $expectedStart, found ${chunk.startByte})."
                    )
                )
            }
            expectedStart = chunk.endByte + 1L

            val expLen = expectedLength(chunk)
            val f = partFileInDir(partsDir, chunk.chunkIndex)
            if (!f.exists() || !f.isFile) {
                issues.add(PartIssue(PartIssueType.MISSING_FILE, chunk.chunkIndex, "Part #${chunk.chunkIndex + 1} is missing on disk."))
                continue
            }
            if (!f.canRead()) {
                issues.add(PartIssue(PartIssueType.UNREADABLE_FILE, chunk.chunkIndex, "Part #${chunk.chunkIndex + 1} is not readable."))
                continue
            }
            val actualLen = f.length()
            if (actualLen < expLen) {
                issues.add(
                    PartIssue(
                        PartIssueType.INCOMPLETE_FILE,
                        chunk.chunkIndex,
                        "Part #${chunk.chunkIndex + 1} is incomplete ($actualLen / $expLen bytes)."
                    )
                )
                continue
            }
            if (actualLen > expLen) {
                issues.add(
                    PartIssue(
                        PartIssueType.OVERSIZED_FILE,
                        chunk.chunkIndex,
                        "Part #${chunk.chunkIndex + 1} has unexpected length ($actualLen > $expLen bytes)."
                    )
                )
                continue
            }
            val expectedSha = checksums[chunk.chunkIndex]?.trim().orEmpty()
            if (expectedSha.isNotEmpty()) {
                val actualSha = computeFileSha256(f)
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    issues.add(
                        PartIssue(
                            PartIssueType.CHECKSUM_MISMATCH,
                            chunk.chunkIndex,
                            "Part #${chunk.chunkIndex + 1} failed checksum verification."
                        )
                    )
                    continue
                }
            }
            validCount++
        }

        if (expectedStart != totalBytes) {
            issues.add(
                PartIssue(
                    PartIssueType.TOTAL_MISMATCH,
                    null,
                    "Part ranges end at $expectedStart bytes instead of $totalBytes bytes."
                )
            )
        }

        return AssemblyInspection(
            isReady = issues.isEmpty(),
            totalParts = chunks.size,
            validParts = validCount,
            issues = issues
        )
    }

    /**
     * Checks that every segment file exists, matches its expected length and optional SHA-256
     * checksum, and covers [0, totalBytes - 1] with zero gaps, overlaps, or duplicate indexes.
     */
    fun validatePartsForAssembly(
        partsDir: File,
        chunks: List<DownloadChunkEntity>,
        totalBytes: Long,
        checksums: Map<Int, String> = emptyMap()
    ): Boolean = inspectPartsForAssembly(partsDir, chunks, totalBytes, checksums).isReady

    /**
     * Verifies whether a saved list of chunks forms a gap-free, non-overlapping partition
     * of [0, totalBytes - 1] with unique non-negative chunk indexes and physical filenames.
     */
    fun isValidPartition(
        chunks: List<DownloadChunkEntity>,
        totalBytes: Long,
        expectedChunkCount: Int? = null
    ): Boolean {
        if (chunks.isEmpty() || totalBytes <= 0L) return false
        if (expectedChunkCount != null && chunks.size != expectedChunkCount) return false
        val seenIndexes = HashSet<Int>(chunks.size)
        val seenNames = HashSet<String>(chunks.size)
        val sorted = chunks.sortedBy { it.startByte }
        var expectedStart = 0L
        for (c in sorted) {
            if (c.chunkIndex < 0) return false
            if (!seenIndexes.add(c.chunkIndex)) return false
            val physicalName = "part_%03d.bin".format(c.chunkIndex)
            if (!seenNames.add(physicalName)) return false
            if (c.startByte < 0L || c.startByte != expectedStart) return false
            if (c.endByte < c.startByte) return false
            expectedStart = c.endByte + 1L
        }
        return expectedStart == totalBytes
    }

    /**
     * Reconciles database chunk metadata against actual bytes flushed on disk.
     * - If a part file is shorter or missing, cursor rolls back to actual disk size.
     * - If a part file exceeds its range length, it is truncated and the resulting length is verified;
     *   if truncation fails, the part is invalidated so it is re-downloaded safely.
     * - If a completed part has a recorded SHA-256 checksum that fails verification, it is reset.
     * - Removes orphaned part files not referenced by any active chunk record.
     */
    fun reconcileChunksWithDisk(
        partsDir: File,
        chunks: List<DownloadChunkEntity>,
        checksums: Map<Int, String> = emptyMap()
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
                val truncatedOk = runCatching {
                    RandomAccessFile(file, "rw").use { raf -> raf.setLength(expLen) }
                }.isSuccess
                val verifiedLen = if (file.exists()) file.length().coerceAtLeast(0L) else -1L
                actualLen = if (truncatedOk && verifiedLen == expLen) {
                    expLen
                } else {
                    // Truncation failed — never record a fabricated length; force re-download.
                    runCatching { file.delete() }
                    0L
                }
            }
            var completed = actualLen >= expLen && expLen > 0L
            if (completed) {
                val expectedSha = checksums[chunk.chunkIndex]?.trim().orEmpty()
                if (expectedSha.isNotEmpty()) {
                    val actualSha = computeFileSha256(file)
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        runCatching { file.delete() }
                        actualLen = 0L
                        completed = false
                    }
                }
            }
            val reconciledCursor = chunk.startByte + actualLen
            chunk.copy(currentByte = reconciledCursor, completed = completed)
        }
    }

    /**
     * Computes SHA-256 hex digest of a file on disk, or empty string on error.
     */
    fun computeFileSha256(file: File): String {
        if (!file.exists() || !file.isFile) return ""
        return runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            FileInputStream(file).use { fis ->
                while (true) {
                    val r = fis.read(buf)
                    if (r <= 0) break
                    md.update(buf, 0, r)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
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
        checksums: Map<Int, String> = emptyMap(),
        expectedOutputChecksum: String = "",
        onProgress: ((writtenBytes: Long, totalBytes: Long) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        val sorted = chunks.sortedBy { it.startByte }
        if (!validatePartsForAssembly(partsDir, sorted, totalBytes, checksums)) return false

        val parentDir = destinationFile.absoluteFile.parentFile ?: return false
        if (!parentDir.exists() && !parentDir.mkdirs()) return false
        val tmpOutput = File(parentDir, "${destinationFile.name}.assembling")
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
                        if (size != expectedLength(chunk)) {
                            throw IllegalStateException("Part ${chunk.chunkIndex} length changed during assembly ($size != ${expectedLength(chunk)})")
                        }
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
                runCatching { fos.fd.sync() }
            }
            if (isCancelled() || writtenTotal != totalBytes || !tmpOutput.canRead() || tmpOutput.length() != totalBytes) {
                tmpOutput.delete()
                return false
            }
            if (expectedOutputChecksum.isNotBlank()) {
                val actualSha = computeFileSha256(tmpOutput)
                if (!actualSha.equals(expectedOutputChecksum.trim(), ignoreCase = true)) {
                    tmpOutput.delete()
                    return false
                }
            }
            if (!StreamContainerMuxer.replaceFileSafely(tmpOutput, destinationFile)) {
                runCatching { tmpOutput.delete() }
                return false
            }
            val ok = destinationFile.exists() &&
                destinationFile.isFile &&
                destinationFile.canRead() &&
                destinationFile.length() == totalBytes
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
                if (!StreamContainerMuxer.replaceFileSafely(tmpFile, singleStreamPartFile)) {
                    runCatching { tmpFile.delete() }
                    contiguousBytes = 0L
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

    /**
     * Crash-safe manifest writer:
     * 1. Writes JSON v2 (including optional per-part SHA-256 checksums) to a temp file.
     * 2. Flushes and fsyncs the temp file descriptor.
     * 3. Parses and validates the written temp manifest before touching the existing manifest.
     * 4. Replaces the existing manifest atomically (never deleting the old valid manifest first).
     */
    fun saveManifest(
        partsDir: File,
        downloadId: String,
        totalBytes: Long,
        chunks: List<DownloadChunkEntity>,
        checksums: Map<Int, String> = emptyMap()
    ): Boolean = runCatching {
        if (totalBytes <= 0L || !isValidPartition(chunks, totalBytes)) return@runCatching false
        if (!partsDir.exists()) partsDir.mkdirs()
        val sorted = chunks.sortedBy { it.startByte }
        val array = JSONArray()
        sorted.forEach { c ->
            val obj = JSONObject()
                .put("chunkIndex", c.chunkIndex)
                .put("startByte", c.startByte)
                .put("endByte", c.endByte)
                .put("currentByte", c.currentByte)
                .put("completed", c.completed)
                .put("retryCount", c.retryCount)
            val sha = checksums[c.chunkIndex]?.trim().orEmpty()
            if (sha.isNotEmpty()) {
                obj.put("sha256", sha)
            }
            array.put(obj)
        }
        val payloadBytes = JSONObject()
            .put("version", MANIFEST_VERSION)
            .put("downloadId", downloadId)
            .put("totalBytes", totalBytes)
            .put("chunkCount", sorted.size)
            .put("chunks", array)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val tmpFile = File(partsDir, MANIFEST_TEMP_FILE_NAME)
        val manifestFile = File(partsDir, MANIFEST_FILE_NAME)

        FileOutputStream(tmpFile, false).use { fos ->
            fos.write(payloadBytes)
            fos.flush()
            runCatching { fos.fd.sync() }
        }

        // Validate temp manifest before replacing the old valid manifest
        val verified = parseManifestFile(tmpFile, downloadId, totalBytes) != null
        if (!verified) {
            runCatching { tmpFile.delete() }
            return@runCatching false
        }

        val movedAtomically = runCatching {
            Files.move(
                tmpFile.toPath(),
                manifestFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
            true
        }.getOrElse {
            runCatching {
                Files.move(
                    tmpFile.toPath(),
                    manifestFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
                true
            }.getOrDefault(false)
        }
        if (!movedAtomically) {
            // Leave existing manifest untouched if rename/move failed
            runCatching { tmpFile.delete() }
            return@runCatching false
        }
        manifestFile.exists() && manifestFile.length() > 0L
    }.getOrDefault(false)

    data class LoadedManifest(
        val chunks: List<DownloadChunkEntity>,
        val checksums: Map<Int, String>
    )

    private fun parseManifestFile(
        manifestFile: File,
        expectedDownloadId: String,
        expectedTotalBytes: Long
    ): LoadedManifest? = runCatching {
        if (!manifestFile.exists() || !manifestFile.isFile) return@runCatching null
        val root = JSONObject(manifestFile.readText(Charsets.UTF_8))
        val version = root.optInt("version", 1)
        if (version != 1 && version != MANIFEST_VERSION) return@runCatching null
        val id = root.optString("downloadId")
        val total = root.optLong("totalBytes", -1L)
        if (id != expectedDownloadId || total <= 0L || (expectedTotalBytes > 0L && total != expectedTotalBytes)) {
            return@runCatching null
        }
        val arr = root.optJSONArray("chunks") ?: return@runCatching null
        val declaredCount = if (root.has("chunkCount")) root.optInt("chunkCount", -1) else null
        val checksums = HashMap<Int, String>()
        val loaded = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: return@runCatching null
                val idx = obj.optInt("chunkIndex", -1)
                val start = obj.optLong("startByte", -1L)
                val end = obj.optLong("endByte", -1L)
                val current = obj.optLong("currentByte", 0L)
                val completed = obj.optBoolean("completed", false)
                val retry = obj.optInt("retryCount", 0)
                add(
                    DownloadChunkEntity(
                        downloadId = expectedDownloadId,
                        chunkIndex = idx,
                        startByte = start,
                        endByte = end,
                        currentByte = current,
                        completed = completed,
                        retryCount = retry
                    )
                )
                val sha = obj.optString("sha256", "").trim()
                if (sha.isNotEmpty()) checksums[idx] = sha
            }
        }
        if (!isValidPartition(loaded, total, expectedChunkCount = declaredCount)) {
            return@runCatching null
        }
        LoadedManifest(chunks = loaded, checksums = checksums)
    }.getOrNull()

    fun loadManifest(
        partsDir: File,
        expectedDownloadId: String,
        expectedTotalBytes: Long
    ): List<DownloadChunkEntity>? =
        parseManifestFile(File(partsDir, MANIFEST_FILE_NAME), expectedDownloadId, expectedTotalBytes)?.chunks

    fun loadManifestWithChecksums(
        partsDir: File,
        expectedDownloadId: String,
        expectedTotalBytes: Long
    ): LoadedManifest? =
        parseManifestFile(File(partsDir, MANIFEST_FILE_NAME), expectedDownloadId, expectedTotalBytes)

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
