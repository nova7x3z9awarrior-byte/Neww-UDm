package com.example.download

import com.example.data.local.DownloadChunkEntity
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.io.SyncFailedException
import java.nio.ByteBuffer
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

    enum class AssemblyErrorType {
        MISSING_PART,
        INVALID_PART,
        LENGTH_MISMATCH,
        CORRUPTED_MANIFEST,
        CHECKSUM_MISMATCH,
        STORAGE_FULL,
        READ_ERROR,
        WRITE_ERROR,
        SYNC_FAILED,
        REPLACE_FAILED,
        CANCELLED,
        IO_ERROR
    }

    data class AssemblyStageTimings(
        val validateMs: Long = 0L,
        val mergeMs: Long = 0L,
        val flushSyncMs: Long = 0L,
        val checksumMs: Long = 0L,
        val replaceMs: Long = 0L,
        val totalMs: Long = 0L
    )

    data class AssemblyResult(
        val success: Boolean,
        val errorType: AssemblyErrorType? = null,
        val errorMessage: String = "",
        val outputSha256: String = "",
        val bytesWritten: Long = 0L,
        val affectedPartIndexes: List<Int> = emptyList(),
        val timings: AssemblyStageTimings = AssemblyStageTimings(),
        val usedDirectSinglePartMove: Boolean = false
    )

    fun formatPartCountLabel(validParts: Int, totalParts: Int): String {
        val noun = if (totalParts == 1) "part" else "parts"
        return "$validParts/$totalParts $noun"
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
        checksums: Map<Int, String> = emptyMap(),
        verifyChecksums: Boolean = true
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
            if (verifyChecksums) {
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
        checksums: Map<Int, String> = emptyMap(),
        verifyChecksums: Boolean = true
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
            if (completed && verifyChecksums) {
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
     * Computes SHA-256 hex digest of a file on disk using a 512 KB streaming buffer,
     * or empty string on error.
     */
    fun computeFileSha256(file: File): String {
        if (!file.exists() || !file.isFile) return ""
        return runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(512 * 1024)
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
     * Backward-compatible boolean wrapper around [assemblePartsDetailed].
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
    ): Boolean = assemblePartsDetailed(
        partsDir = partsDir,
        chunks = chunks,
        totalBytes = totalBytes,
        destinationFile = destinationFile,
        checksums = checksums,
        expectedOutputChecksum = expectedOutputChecksum,
        skipPreValidationChecksums = false,
        computeOutputSha256 = false,
        allowSinglePartMove = false,
        onProgress = onProgress,
        isCancelled = isCancelled
    ).success

    /**
     * High-efficiency, error-preserving local assembly engine.
     *
     * Key optimizations for multi-GB files:
     * - When [allowSinglePartMove] is true and there is exactly 1 verified part on the same
     *   filesystem, renames it into [destinationFile] in O(1) with 0 extra disk space.
     * - When [skipPreValidationChecksums] is true (caller already verified SHA-256), skips
     *   redundant full-file re-hashing before merge.
     * - When [computeOutputSha256] or [expectedOutputChecksum] is requested, computes SHA-256
     *   in a single streaming pass during merge (1 MB buffer) rather than a second full read.
     * - Uses 16 MB FileChannel.transferTo steps with automatic 1 MB buffered fallback.
     * - Checks free disk space upfront and returns structured [AssemblyErrorType] details
     *   instead of swallowing exceptions behind a generic false.
     */
    fun assemblePartsDetailed(
        partsDir: File,
        chunks: List<DownloadChunkEntity>,
        totalBytes: Long,
        destinationFile: File,
        checksums: Map<Int, String> = emptyMap(),
        expectedOutputChecksum: String = "",
        skipPreValidationChecksums: Boolean = false,
        computeOutputSha256: Boolean = false,
        allowSinglePartMove: Boolean = false,
        onProgress: ((writtenBytes: Long, totalBytes: Long) -> Unit)? = null,
        onStage: ((stage: TransferStage, detail: String) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
        syncAction: (FileOutputStream) -> Unit = { fos -> fos.fd.sync() },
        replaceAction: (File, File) -> Boolean = { tmp, dst -> StreamContainerMuxer.replaceFileSafely(tmp, dst) },
        usableSpaceProvider: (File) -> Long = { dir -> dir.usableSpace }
    ): AssemblyResult {
        val totalStartNs = System.nanoTime()
        fun elapsedMs(sinceNs: Long): Long = ((System.nanoTime() - sinceNs) / 1_000_000L).coerceAtLeast(0L)

        val sorted = chunks.sortedBy { it.startByte }
        val validateStartNs = System.nanoTime()
        val inspection = inspectPartsForAssembly(
            partsDir = partsDir,
            chunks = sorted,
            totalBytes = totalBytes,
            checksums = checksums,
            verifyChecksums = !skipPreValidationChecksums
        )
        val validateMs = elapsedMs(validateStartNs)
        if (!inspection.isReady) {
            val structuralIssue = inspection.issues.firstOrNull {
                it.type == PartIssueType.NO_CHUNKS ||
                    it.type == PartIssueType.INVALID_TOTAL_SIZE ||
                    it.type == PartIssueType.DUPLICATE_INDEX ||
                    it.type == PartIssueType.INVALID_RANGE ||
                    it.type == PartIssueType.GAP_OR_OVERLAP
            }
            val primaryType = structuralIssue?.type ?: inspection.issues.firstOrNull()?.type
            val mappedType = when (primaryType) {
                PartIssueType.MISSING_FILE -> AssemblyErrorType.MISSING_PART
                PartIssueType.INCOMPLETE_FILE, PartIssueType.OVERSIZED_FILE, PartIssueType.TOTAL_MISMATCH -> AssemblyErrorType.LENGTH_MISMATCH
                PartIssueType.CHECKSUM_MISMATCH -> AssemblyErrorType.CHECKSUM_MISMATCH
                PartIssueType.UNREADABLE_FILE -> AssemblyErrorType.READ_ERROR
                else -> AssemblyErrorType.INVALID_PART
            }
            return AssemblyResult(
                success = false,
                errorType = mappedType,
                errorMessage = structuralIssue?.detail ?: inspection.summarize(),
                affectedPartIndexes = inspection.affectedPartIndexes,
                timings = AssemblyStageTimings(validateMs = validateMs, totalMs = elapsedMs(totalStartNs))
            )
        }

        val parentDir = destinationFile.absoluteFile.parentFile
            ?: return AssemblyResult(
                success = false,
                errorType = AssemblyErrorType.IO_ERROR,
                errorMessage = "Destination directory could not be resolved.",
                timings = AssemblyStageTimings(validateMs = validateMs, totalMs = elapsedMs(totalStartNs))
            )
        if (!parentDir.exists() && !parentDir.mkdirs()) {
            return AssemblyResult(
                success = false,
                errorType = AssemblyErrorType.WRITE_ERROR,
                errorMessage = "Could not create staging directory (${parentDir.name}).",
                timings = AssemblyStageTimings(validateMs = validateMs, totalMs = elapsedMs(totalStartNs))
            )
        }

        if (isCancelled()) {
            return AssemblyResult(
                success = false,
                errorType = AssemblyErrorType.CANCELLED,
                errorMessage = "Assembly cancelled. All ${formatPartCountLabel(inspection.validParts, inspection.totalParts)} preserved.",
                timings = AssemblyStageTimings(validateMs = validateMs, totalMs = elapsedMs(totalStartNs))
            )
        }

        // Fast O(1) path for verified single-part downloads: rename directly without duplicating multi-GB bytes.
        val needOutputHash = computeOutputSha256 || expectedOutputChecksum.isNotBlank()
        if (allowSinglePartMove && sorted.size == 1 && !needOutputHash) {
            val singlePartFile = partFileInDir(partsDir, sorted[0].chunkIndex)
            val replaceStartNs = System.nanoTime()
            onStage?.invoke(TransferStage.ASSEMBLING, "Finalizing single part")
            if (singlePartFile.exists() && singlePartFile.length() == totalBytes) {
                val moved = runCatching {
                    if (destinationFile.exists() && destinationFile.absolutePath != singlePartFile.absolutePath) {
                        destinationFile.delete()
                    }
                    singlePartFile.renameTo(destinationFile)
                }.getOrDefault(false)
                val replaceMs = elapsedMs(replaceStartNs)
                if (moved && destinationFile.exists() && destinationFile.canRead() && destinationFile.length() == totalBytes) {
                    onProgress?.invoke(totalBytes, totalBytes)
                    return AssemblyResult(
                        success = true,
                        bytesWritten = totalBytes,
                        timings = AssemblyStageTimings(
                            validateMs = validateMs,
                            replaceMs = replaceMs,
                            totalMs = elapsedMs(totalStartNs)
                        ),
                        usedDirectSinglePartMove = true
                    )
                }
            }
            // Fall through safely to streaming copy if atomic rename was unavailable (e.g. cross-device).
        }

        // Upfront free-space check prevents stalling for minutes before failing with ENOSPC.
        val availBytes = runCatching { usableSpaceProvider(parentDir) }.getOrDefault(0L)
        if (availBytes > 0L && totalBytes > 0L) {
            val neededBytes = totalBytes + (16L * 1024L * 1024L)
            if (availBytes < neededBytes) {
                val needMb = neededBytes / (1024L * 1024L)
                val availMb = availBytes / (1024L * 1024L)
                return AssemblyResult(
                    success = false,
                    errorType = AssemblyErrorType.STORAGE_FULL,
                    errorMessage = "Not enough storage space to assemble (need ${needMb} MB, ${availMb} MB available). " +
                        "${formatPartCountLabel(inspection.validParts, inspection.totalParts)} preserved — free space and tap Resume.",
                    timings = AssemblyStageTimings(validateMs = validateMs, totalMs = elapsedMs(totalStartNs))
                )
            }
        }

        val tmpOutput = File(parentDir, "${destinationFile.name}.assembling")
        if (tmpOutput.exists()) runCatching { tmpOutput.delete() }

        var writtenTotal = 0L
        var lastReported = 0L
        var mergeMs = 0L
        var flushSyncMs = 0L
        var checksumMs = 0L
        var replaceMs = 0L
        var computedSha = ""
        val reportStep = (totalBytes / 100L).coerceIn(256L * 1024L, 4L * 1024L * 1024L)
        val mergeStartNs = System.nanoTime()
        onStage?.invoke(TransferStage.ASSEMBLING, "Assembling parts")
        onProgress?.invoke(0L, totalBytes)

        try {
            val digest = if (needOutputHash) MessageDigest.getInstance("SHA-256") else null
            val ioBuf = if (needOutputHash) ByteArray(1024 * 1024) else null
            val fallbackBuf = ByteBuffer.allocate(1024 * 1024)

            FileOutputStream(tmpOutput).use { fos ->
                val outChannel = fos.channel
                for (chunk in sorted) {
                    if (isCancelled()) {
                        runCatching { tmpOutput.delete() }
                        return AssemblyResult(
                            success = false,
                            errorType = AssemblyErrorType.CANCELLED,
                            errorMessage = "Assembly cancelled. All ${formatPartCountLabel(inspection.validParts, inspection.totalParts)} preserved.",
                            bytesWritten = writtenTotal,
                            timings = AssemblyStageTimings(
                                validateMs = validateMs,
                                mergeMs = elapsedMs(mergeStartNs),
                                totalMs = elapsedMs(totalStartNs)
                            )
                        )
                    }
                    val partFile = partFileInDir(partsDir, chunk.chunkIndex)
                    val expectedLen = expectedLength(chunk)
                    try {
                        FileInputStream(partFile).use { fis ->
                            val inChannel = fis.channel
                            val size = inChannel.size()
                            if (size != expectedLen) {
                                return AssemblyResult(
                                    success = false,
                                    errorType = AssemblyErrorType.LENGTH_MISMATCH,
                                    errorMessage = "Part #${chunk.chunkIndex + 1} length changed during assembly ($size != $expectedLen bytes).",
                                    affectedPartIndexes = listOf(chunk.chunkIndex),
                                    bytesWritten = writtenTotal,
                                    timings = AssemblyStageTimings(
                                        validateMs = validateMs,
                                        mergeMs = elapsedMs(mergeStartNs),
                                        totalMs = elapsedMs(totalStartNs)
                                    )
                                )
                            }
                            if (digest != null && ioBuf != null) {
                                var partRead = 0L
                                while (partRead < size) {
                                    if (isCancelled()) {
                                        runCatching { tmpOutput.delete() }
                                        return AssemblyResult(
                                            success = false,
                                            errorType = AssemblyErrorType.CANCELLED,
                                            errorMessage = "Assembly cancelled. All ${formatPartCountLabel(inspection.validParts, inspection.totalParts)} preserved.",
                                            bytesWritten = writtenTotal
                                        )
                                    }
                                    val maxRead = minOf(ioBuf.size.toLong(), size - partRead).toInt()
                                    val r = fis.read(ioBuf, 0, maxRead)
                                    if (r <= 0) {
                                        throw IOException("Unexpected end of stream reading part #${chunk.chunkIndex + 1}")
                                    }
                                    fos.write(ioBuf, 0, r)
                                    digest.update(ioBuf, 0, r)
                                    partRead += r
                                    writtenTotal += r
                                    if (writtenTotal - lastReported >= reportStep || writtenTotal == totalBytes) {
                                        lastReported = writtenTotal
                                        onProgress?.invoke(writtenTotal, totalBytes)
                                    }
                                }
                            } else {
                                var pos = 0L
                                while (pos < size) {
                                    if (isCancelled()) {
                                        runCatching { tmpOutput.delete() }
                                        return AssemblyResult(
                                            success = false,
                                            errorType = AssemblyErrorType.CANCELLED,
                                            errorMessage = "Assembly cancelled. All ${formatPartCountLabel(inspection.validParts, inspection.totalParts)} preserved.",
                                            bytesWritten = writtenTotal
                                        )
                                    }
                                    val transferred = transferChunkSafely(inChannel, pos, size - pos, outChannel, fallbackBuf)
                                    if (transferred <= 0L) {
                                        throw IOException("Zero bytes transferred assembling part #${chunk.chunkIndex + 1}")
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
                    } catch (se: SecurityException) {
                        runCatching { tmpOutput.delete() }
                        return AssemblyResult(
                            success = false,
                            errorType = AssemblyErrorType.READ_ERROR,
                            errorMessage = "Permission denied reading part #${chunk.chunkIndex + 1}: ${se.message ?: "unreadable"}.",
                            affectedPartIndexes = listOf(chunk.chunkIndex),
                            bytesWritten = writtenTotal,
                            timings = AssemblyStageTimings(
                                validateMs = validateMs,
                                mergeMs = elapsedMs(mergeStartNs),
                                totalMs = elapsedMs(totalStartNs)
                            )
                        )
                    }
                }
                mergeMs = elapsedMs(mergeStartNs)

                val syncStartNs = System.nanoTime()
                onStage?.invoke(TransferStage.ASSEMBLING, "Flushing to storage")
                try {
                    fos.flush()
                    syncAction(fos)
                } catch (syncErr: Exception) {
                    runCatching { tmpOutput.delete() }
                    val isSpaceErr = isStorageFullError(syncErr)
                    return AssemblyResult(
                        success = false,
                        errorType = if (isSpaceErr) AssemblyErrorType.STORAGE_FULL else AssemblyErrorType.SYNC_FAILED,
                        errorMessage = if (isSpaceErr) {
                            "Storage full while flushing assembled file. ${formatPartCountLabel(inspection.validParts, inspection.totalParts)} preserved."
                        } else {
                            "Failed to flush assembled file to storage (${syncErr.message ?: syncErr.javaClass.simpleName}). " +
                                "${formatPartCountLabel(inspection.validParts, inspection.totalParts)} preserved."
                        },
                        bytesWritten = writtenTotal,
                        timings = AssemblyStageTimings(
                            validateMs = validateMs,
                            mergeMs = mergeMs,
                            flushSyncMs = elapsedMs(syncStartNs),
                            totalMs = elapsedMs(totalStartNs)
                        )
                    )
                }
                flushSyncMs = elapsedMs(syncStartNs)
            }

            if (isCancelled()) {
                runCatching { tmpOutput.delete() }
                return AssemblyResult(
                    success = false,
                    errorType = AssemblyErrorType.CANCELLED,
                    errorMessage = "Assembly cancelled. All ${formatPartCountLabel(inspection.validParts, inspection.totalParts)} preserved.",
                    bytesWritten = writtenTotal
                )
            }

            if (writtenTotal != totalBytes || !tmpOutput.canRead() || tmpOutput.length() != totalBytes) {
                runCatching { tmpOutput.delete() }
                return AssemblyResult(
                    success = false,
                    errorType = AssemblyErrorType.LENGTH_MISMATCH,
                    errorMessage = "Assembled file length mismatch (${tmpOutput.length()} / $totalBytes bytes).",
                    bytesWritten = writtenTotal,
                    timings = AssemblyStageTimings(
                        validateMs = validateMs,
                        mergeMs = mergeMs,
                        flushSyncMs = flushSyncMs,
                        totalMs = elapsedMs(totalStartNs)
                    )
                )
            }

            if (needOutputHash) {
                val chkStartNs = System.nanoTime()
                onStage?.invoke(TransferStage.VERIFYING, "Verifying output")
                computedSha = if (digest != null) {
                    digest.digest().joinToString("") { "%02x".format(it) }
                } else {
                    computeFileSha256(tmpOutput)
                }
                checksumMs = elapsedMs(chkStartNs)
                if (expectedOutputChecksum.isNotBlank() &&
                    !computedSha.equals(expectedOutputChecksum.trim(), ignoreCase = true)
                ) {
                    runCatching { tmpOutput.delete() }
                    return AssemblyResult(
                        success = false,
                        errorType = AssemblyErrorType.CHECKSUM_MISMATCH,
                        errorMessage = "Assembled output checksum mismatch. Source parts preserved — tap Resume to verify.",
                        bytesWritten = writtenTotal,
                        timings = AssemblyStageTimings(
                            validateMs = validateMs,
                            mergeMs = mergeMs,
                            flushSyncMs = flushSyncMs,
                            checksumMs = checksumMs,
                            totalMs = elapsedMs(totalStartNs)
                        )
                    )
                }
            }

            val replaceStartNs = System.nanoTime()
            onStage?.invoke(TransferStage.SAVING, "Saving final file")
            val replaced = runCatching { replaceAction(tmpOutput, destinationFile) }.getOrDefault(false)
            replaceMs = elapsedMs(replaceStartNs)
            if (!replaced) {
                runCatching { tmpOutput.delete() }
                return AssemblyResult(
                    success = false,
                    errorType = AssemblyErrorType.REPLACE_FAILED,
                    errorMessage = "Could not move assembled file into destination (${destinationFile.name}). Source parts preserved.",
                    bytesWritten = writtenTotal,
                    timings = AssemblyStageTimings(
                        validateMs = validateMs,
                        mergeMs = mergeMs,
                        flushSyncMs = flushSyncMs,
                        checksumMs = checksumMs,
                        replaceMs = replaceMs,
                        totalMs = elapsedMs(totalStartNs)
                    )
                )
            }

            val ok = destinationFile.exists() &&
                destinationFile.isFile &&
                destinationFile.canRead() &&
                destinationFile.length() == totalBytes
            if (!ok) {
                return AssemblyResult(
                    success = false,
                    errorType = AssemblyErrorType.LENGTH_MISMATCH,
                    errorMessage = "Final destination check failed after assembly (${destinationFile.length()} / $totalBytes bytes).",
                    bytesWritten = writtenTotal,
                    timings = AssemblyStageTimings(
                        validateMs = validateMs,
                        mergeMs = mergeMs,
                        flushSyncMs = flushSyncMs,
                        checksumMs = checksumMs,
                        replaceMs = replaceMs,
                        totalMs = elapsedMs(totalStartNs)
                    )
                )
            }
            onProgress?.invoke(totalBytes, totalBytes)
            return AssemblyResult(
                success = true,
                outputSha256 = computedSha,
                bytesWritten = totalBytes,
                timings = AssemblyStageTimings(
                    validateMs = validateMs,
                    mergeMs = mergeMs,
                    flushSyncMs = flushSyncMs,
                    checksumMs = checksumMs,
                    replaceMs = replaceMs,
                    totalMs = elapsedMs(totalStartNs)
                )
            )
        } catch (err: Exception) {
            runCatching { tmpOutput.delete() }
            val errorType = when {
                isStorageFullError(err) -> AssemblyErrorType.STORAGE_FULL
                err is SyncFailedException -> AssemblyErrorType.SYNC_FAILED
                err is SecurityException -> AssemblyErrorType.READ_ERROR
                err is IOException -> AssemblyErrorType.WRITE_ERROR
                else -> AssemblyErrorType.IO_ERROR
            }
            val detail = when (errorType) {
                AssemblyErrorType.STORAGE_FULL -> "Not enough storage space to assemble file. Free space and tap Resume."
                AssemblyErrorType.SYNC_FAILED -> "Storage sync failed (${err.message ?: "sync error"})."
                AssemblyErrorType.READ_ERROR -> "Failed to read part file (${err.message ?: "access denied"})."
                AssemblyErrorType.WRITE_ERROR -> "Storage write failed during assembly (${err.message ?: "I/O error"})."
                else -> "Assembly I/O error: ${err.message ?: err.javaClass.simpleName}."
            }
            return AssemblyResult(
                success = false,
                errorType = errorType,
                errorMessage = detail,
                bytesWritten = writtenTotal,
                timings = AssemblyStageTimings(
                    validateMs = validateMs,
                    mergeMs = mergeMs.takeIf { it > 0L } ?: elapsedMs(mergeStartNs),
                    flushSyncMs = flushSyncMs,
                    checksumMs = checksumMs,
                    replaceMs = replaceMs,
                    totalMs = elapsedMs(totalStartNs)
                )
            )
        }
    }

    internal fun isStorageFullError(err: Throwable): Boolean {
        val msg = err.message.orEmpty()
        return msg.contains("ENOSPC", ignoreCase = true) ||
            msg.contains("No space left", ignoreCase = true) ||
            msg.contains("EDQUOT", ignoreCase = true) ||
            msg.contains("disk quota", ignoreCase = true) ||
            msg.contains("not enough storage", ignoreCase = true)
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
        dst: FileChannel,
        fallbackBuf: ByteBuffer? = null
    ): Long {
        val capped = minOf(count, 16L * 1024L * 1024L) // 16 MB steps for fast Android FileChannel transfers
        val direct = try {
            src.transferTo(position, capped, dst)
        } catch (_: UnsupportedOperationException) {
            0L
        }
        if (direct > 0L) return direct
        // Fallback for filesystems/kernels where FileChannel.transferTo returns 0 or is unsupported.
        val buf = fallbackBuf ?: ByteBuffer.allocate(512 * 1024)
        buf.clear()
        val limit = minOf(buf.capacity().toLong(), capped).toInt()
        buf.limit(limit)
        val read = src.read(buf, position)
        if (read <= 0) return read.toLong()
        buf.flip()
        var written = 0L
        while (buf.hasRemaining()) {
            val w = dst.write(buf)
            if (w <= 0) break
            written += w
        }
        return written
    }
}
