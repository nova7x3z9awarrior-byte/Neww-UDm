package com.example.download

import android.content.Context
import android.os.Build
import android.os.StatFs
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.SettingsRepository
import com.maglev.engine.storage.DownloadFileCheck
import com.maglev.engine.storage.JoinSpace
import com.maglev.engine.storage.StagingCleanup
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Handles post-download finalization: optional FFmpeg container remuxing/conversion,
 * media plausibility & SHA-256 verification, MediaStore export (or verified app-private fallback),
 * idempotent DB completion commit, deferred temp/source cleanup, and completion notification.
 */
internal class DownloadFinalizer(
    private val context: Context,
    private val downloadDao: DownloadDao,
    private val settingsRepository: SettingsRepository,
    private val mediaStore: DownloadMediaStore,
    private val progressTracker: DownloadProgressTracker,
    private val activeDirProvider: () -> File,
    private val onDownloadFinished: (id: String) -> Unit
) {
    private val finalizeLocks = ConcurrentHashMap<String, Mutex>()
    private val joinSpace = JoinSpace(
        volumeOf = { folder ->
            runCatching { StatFs(folder.path).let { JoinSpace.Volume(it.availableBytes, it.totalBytes) } }.getOrNull()
        },
        pause = { runCatching { Thread.sleep(250L) } }
    )

    private fun lockFor(id: String): Mutex = finalizeLocks.getOrPut(id) { Mutex() }

    suspend fun finalizeCompletedFile(
        item: DownloadEntity,
        sourcePartFile: File,
        precomputedSha256: String = ""
    ) {
        lockFor(item.id).withLock {
            try {
                finalizeCompletedFileLocked(item, sourcePartFile, precomputedSha256)
            } finally {
                finalizeLocks.remove(item.id)
            }
        }
    }

    private suspend fun finalizeCompletedFileLocked(
        item: DownloadEntity,
        sourcePartFile: File,
        precomputedSha256: String = ""
    ) {
        val activeDir = activeDirProvider()
        val settings = settingsRepository.getCurrent()
        val latestDb = downloadDao.getById(item.id)

        // R18: Idempotency guard — never duplicate files or double-count stats if already FINISHED
        if (latestDb != null && latestDb.status == DownloadStatus.FINISHED) {
            val localFile = latestDb.localPath.takeIf { it.isNotBlank() }?.let(::File)
            val seen = DownloadFileCheck.look(
                context = context,
                folder = localFile?.parent ?: latestDb.saveFolder,
                name = localFile?.name ?: latestDb.fileName,
                copyUri = latestDb.contentUri.takeIf { it.startsWith("content://") }
            )
            val existingLocalOk = localFile != null && seen == DownloadFileCheck.Seen.PRESENT &&
                (latestDb.totalBytes <= 0L || localFile.length() == latestDb.totalBytes)
            val existingUriOk = latestDb.contentUri.startsWith("content://") &&
                seen == DownloadFileCheck.Seen.PRESENT &&
                mediaStore.verifyExportedUri(latestDb.contentUri, latestDb.totalBytes)
            if (existingLocalOk || existingUriOk) {
                progressTracker.clearItem(item.id)
                downloadDao.deleteChunks(item.id)
                DownloadPartStore.deletePartsDir(activeDir, item.id)
                return
            }
        }

        var effectiveItem = if (latestDb != null) {
            item.copy(
                outputContainer = latestDb.outputContainer,
                saveFolder = latestDb.saveFolder
            )
        } else {
            item
        }
        var effectiveSource = sourcePartFile
        var remuxedTempFile: File? = null

        val desiredExt = FfmpegMediaEngine.normalizeOutputContainer(effectiveItem.outputContainer)
        val currentExt = effectiveItem.fileName.substringAfterLast('.', "").lowercase()
        if (desiredExt.isNotBlank() && desiredExt != currentExt && currentExt in MEDIA_EXTS &&
            settings.ffmpegEngineEnabled && FfmpegMediaEngine.isAvailable()
        ) {
            val stage = if (desiredExt == "mp3") TransferStage.CONVERTING else TransferStage.REMUXING
            val stageMsg = if (stage == TransferStage.CONVERTING) {
                "Converting to ${desiredExt.uppercase()}"
            } else {
                "Remuxing to ${desiredExt.uppercase()}"
            }
            progressTracker.updateFinalizationProgress(
                downloadId = item.id,
                stage = stage,
                processedBytes = 0L,
                totalBytes = sourcePartFile.length(),
                percent = null,
                detailText = stageMsg
            )
            downloadDao.updateStatus(item.id, DownloadStatus.MUXING, stageMsg)
            val remuxedFile = File(activeDir, "${item.id}_remux.$desiredExt")
            val remuxResult = FfmpegMediaEngine.remuxWithFfmpeg(
                downloadId = item.id,
                inputFiles = listOf(sourcePartFile),
                outputFile = remuxedFile,
                targetContainer = desiredExt,
                onProgress = { s, pct, processed, total ->
                    progressTracker.updateFinalizationProgress(
                        downloadId = item.id,
                        stage = s,
                        processedBytes = processed,
                        totalBytes = total,
                        percent = pct,
                        detailText = if (s == TransferStage.CONVERTING) "Converting" else "Remuxing"
                    )
                }
            )
            if (remuxResult.success && remuxedFile.exists() && remuxedFile.length() > 0L) {
                val baseName = item.fileName.substringBeforeLast('.')
                val nextName = if (baseName.isNotBlank()) "$baseName.$desiredExt" else "${item.fileName}.$desiredExt"
                effectiveItem = effectiveItem.copy(
                    fileName = nextName,
                    mimeType = remuxResult.mimeType,
                    outputContainer = desiredExt
                )
                effectiveSource = remuxedFile
                remuxedTempFile = remuxedFile
                // R16: Keep sourcePartFile intact until final destination is verified & DB is committed!
            }
        }

        val finalSize = effectiveSource.length()
        if (!effectiveSource.exists() || !effectiveSource.isFile || !effectiveSource.canRead() || finalSize <= 0L) {
            throw DownloadAssemblyException("Completed source file is missing, unreadable, or empty. Part files preserved — tap Resume to re-assemble.")
        }
        if (remuxedTempFile == null && !effectiveItem.isHls && effectiveItem.totalBytes > 0L && finalSize != effectiveItem.totalBytes) {
            throw DownloadAssemblyException(
                "Assembled file size mismatch ($finalSize / ${effectiveItem.totalBytes} bytes). Part files preserved — tap Resume to verify and re-assemble."
            )
        }
        progressTracker.updateFinalizationProgress(
            downloadId = item.id,
            stage = TransferStage.VERIFYING,
            processedBytes = 0L,
            totalBytes = finalSize,
            percent = 0,
            detailText = "Verifying output"
        )
        if (!StreamContainerMuxer.isPlausibleMediaOutput(effectiveSource, effectiveItem.fileName)) {
            throw DownloadAssemblyException("Downloaded file appears invalid or is an HTML error page instead of media.")
        }
        val needExplicitHash = effectiveItem.expectedChecksum.isNotBlank()
        val sourceSha256 = when {
            remuxedTempFile == null && precomputedSha256.isNotBlank() -> precomputedSha256
            needExplicitHash -> DownloadHelpers.computeSha256(effectiveSource) { readBytes, totalBytes ->
                val pct = if (totalBytes > 0L) ((readBytes * 100L) / totalBytes).toInt().coerceIn(0, 99) else null
                progressTracker.updateFinalizationProgress(
                    downloadId = item.id,
                    stage = TransferStage.VERIFYING,
                    processedBytes = readBytes,
                    totalBytes = totalBytes,
                    percent = pct,
                    detailText = "Verifying output"
                )
            }
            else -> ""
        }
        if (needExplicitHash && !sourceSha256.equals(effectiveItem.expectedChecksum.trim(), ignoreCase = true)) {
            throw DownloadAssemblyException("Checksum verification failed. Part files preserved — tap Resume to verify.")
        }

        progressTracker.updateFinalizationProgress(
            downloadId = item.id,
            stage = TransferStage.SAVING,
            processedBytes = 0L,
            totalBytes = finalSize,
            percent = 0,
            detailText = "Saving final file"
        )
        val categorizedFolder = DownloadHelpers.resolveCategorizedFolder(
            effectiveItem.saveFolder,
            effectiveItem.fileName,
            effectiveItem.isHls
        )
        var finalLocalPath = ""
        var exportedContentUri = ""
        var savedName = effectiveItem.fileName
        var movedSourceDirectly = false

        var mediaStoreFallbackNote = ""
        if (!effectiveItem.hiddenFile && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val exported = mediaStore.exportToMediaStoreDownloads(
                srcFile = effectiveSource,
                fileName = effectiveItem.fileName,
                mimeType = effectiveItem.mimeType,
                saveFolder = categorizedFolder,
                expectedSha256 = sourceSha256,
                verifyContentChecksum = needExplicitHash,
                onProgress = { written, total ->
                    val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 99) else null
                    progressTracker.updateFinalizationProgress(
                        downloadId = item.id,
                        stage = TransferStage.SAVING,
                        processedBytes = written,
                        totalBytes = total,
                        percent = pct,
                        detailText = "Saving final file"
                    )
                },
                onVerifyProgress = { readBytes, total ->
                    val pct = if (total > 0L) ((readBytes * 100L) / total).toInt().coerceIn(0, 99) else null
                    progressTracker.updateFinalizationProgress(
                        downloadId = item.id,
                        stage = TransferStage.VERIFYING,
                        processedBytes = readBytes,
                        totalBytes = total,
                        percent = pct,
                        detailText = "Verifying saved file"
                    )
                }
            )
            if (exported != null) {
                exportedContentUri = exported.first
                savedName = exported.second
            } else {
                mediaStoreFallbackNote = "Saved in app-private storage (public Downloads export unavailable)"
            }
        }

        if (exportedContentUri.isBlank()) {
            val destDir = mediaStore.resolveLocalDirForFolder(categorizedFolder, effectiveItem.hiddenFile)
            val finalAppFile = mediaStore.uniqueFile(destDir, effectiveItem.fileName)
            val sameVolume = runCatching {
                StatFs(effectiveSource.parentFile?.path ?: activeDir.path).totalBytes ==
                    StatFs(destDir.path).totalBytes
            }.getOrDefault(false)
            val spacePermit = if (sameVolume) null else joinSpace.forOne(finalAppFile, finalSize, effectiveSource.parentFile)
            if (!sameVolume && spacePermit == null) {
                val availBytes = runCatching { destDir.usableSpace }.getOrDefault(0L)
                throw DownloadAssemblyException(
                    "Not enough storage space to save file (need ${finalSize / (1024L * 1024L)} MB, ${availBytes / (1024L * 1024L)} MB available). Source file preserved."
                )
            }
            val verifiedOk = try {
                moveOrCopyVerified(
                    sourceFile = effectiveSource,
                    destFile = finalAppFile,
                    expectedSize = finalSize,
                    expectedSha256 = sourceSha256,
                    onProgress = { written, total ->
                        val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 99) else null
                        progressTracker.updateFinalizationProgress(
                            downloadId = item.id,
                            stage = TransferStage.SAVING,
                            processedBytes = written,
                            totalBytes = total,
                            percent = pct,
                            detailText = "Saving final file"
                        )
                    }
                )
            } finally {
                spacePermit?.close()
            }
            if (!verifiedOk) {
                val availBytes = runCatching { destDir.usableSpace }.getOrDefault(0L)
                val msg = if (availBytes in 1L until finalSize) {
                    "Not enough storage space to save file (need ${finalSize / (1024L * 1024L)} MB, ${availBytes / (1024L * 1024L)} MB available). Source file preserved."
                } else {
                    "Failed to verify saved file integrity. Source file preserved — tap Resume to retry."
                }
                throw DownloadAssemblyException(msg)
            }
            // Note if renameTo relocated effectiveSource directly so we don't report missing later
            movedSourceDirectly = !effectiveSource.exists()
            finalLocalPath = finalAppFile.absolutePath
            savedName = finalAppFile.name
        }

        // R16: Commit DB FINISHED BEFORE deleting source/temp working files
        downloadDao.upsert(
            effectiveItem.copy(
                fileName = savedName,
                saveFolder = categorizedFolder,
                localPath = finalLocalPath,
                contentUri = exportedContentUri,
                downloadedBytes = finalSize,
                totalBytes = finalSize,
                speedBytesPerSec = 0L,
                status = DownloadStatus.FINISHED,
                errorMessage = mediaStoreFallbackNote
            )
        )
        progressTracker.timerStore?.markCompleted(effectiveItem.id)
        downloadDao.deleteChunks(effectiveItem.id)
        DownloadPartStore.deletePartsDir(activeDir, effectiveItem.id)

        // Delete staged/temp/source files only after final destination verification and DB commit via Maglev StagingCleanup
        val toFreeRels = buildList {
            remuxedTempFile?.let { tmp ->
                if (tmp.exists() && tmp.absolutePath != finalLocalPath && StagingCleanup.isInside(activeDir, tmp)) {
                    add(tmp.relativeTo(activeDir).path)
                }
            }
            if (!movedSourceDirectly &&
                sourcePartFile.exists() &&
                sourcePartFile.absolutePath != finalLocalPath &&
                StagingCleanup.isInside(activeDir, sourcePartFile)
            ) {
                add(sourcePartFile.relativeTo(activeDir).path)
            }
            if (!movedSourceDirectly &&
                effectiveSource.exists() &&
                effectiveSource.absolutePath != finalLocalPath &&
                effectiveSource.absolutePath != sourcePartFile.absolutePath &&
                StagingCleanup.isInside(activeDir, effectiveSource)
            ) {
                add(effectiveSource.relativeTo(activeDir).path)
            }
        }
        if (toFreeRels.isNotEmpty()) {
            StagingCleanup.free(activeDir, activeDir, toFreeRels) { _, _ -> true }
        }
        remuxedTempFile?.let { tmp ->
            if (tmp.exists() && tmp.absolutePath != finalLocalPath) {
                runCatching { tmp.delete() }
            }
        }
        if (!movedSourceDirectly &&
            sourcePartFile.exists() &&
            sourcePartFile.absolutePath != finalLocalPath
        ) {
            runCatching { sourcePartFile.delete() }
        }
        if (!movedSourceDirectly &&
            effectiveSource.exists() &&
            effectiveSource.absolutePath != finalLocalPath &&
            effectiveSource.absolutePath != sourcePartFile.absolutePath
        ) {
            runCatching { effectiveSource.delete() }
        }

        progressTracker.clearItem(effectiveItem.id)
        onDownloadFinished(effectiveItem.id)

        settingsRepository.update { s ->
            s.copy(
                totalDownloadedBytes = s.totalDownloadedBytes + finalSize,
                completedCount = s.completedCount + 1
            )
        }
        val activeSecs = runCatching {
            ((System.currentTimeMillis() - effectiveItem.createdAt).coerceAtLeast(1000L)) / 1000L
        }.getOrDefault(0L)
        runCatching { UdmStatsStore.recordFinished(context, finalSize, activeSecs) }
        DownloadForegroundService.recordBatchCompletion(
            context = context,
            downloadId = effectiveItem.id,
            fileName = savedName,
            sizeBytes = finalSize,
            isVideo = effectiveItem.isHls,
            settings = settingsRepository.getCurrent()
        )
    }

    /**
     * R17: Safely moves or copies [sourceFile] to [destFile].
     * On copy fallback, writes into a temp file first, fsyncs, verifies exact size, readability,
     * and SHA-256 against [expectedSha256], then atomically replaces [destFile].
     * Preserves [sourceFile] untouched if any verification step fails.
     */
    internal fun moveOrCopyVerified(
        sourceFile: File,
        destFile: File,
        expectedSize: Long,
        expectedSha256: String,
        onProgress: ((writtenBytes: Long, totalBytes: Long) -> Unit)? = null
    ): Boolean {
        val parent = destFile.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false

        // Prefer atomic rename on same filesystem when possible (O(1), 0 extra disk space!)
        if (sourceFile.renameTo(destFile)) {
            val ok = destFile.exists() &&
                destFile.isFile &&
                destFile.canRead() &&
                destFile.length() == expectedSize
            if (ok) {
                onProgress?.invoke(expectedSize, expectedSize)
                return true
            }
            // Attempt rollback if rename produced unexpected state
            runCatching { destFile.renameTo(sourceFile) }
            return false
        }

        val tmpDest = File(parent, ".${destFile.name}.udmtmp")
        if (tmpDest.exists()) runCatching { tmpDest.delete() }
        return try {
            val buf = ByteArray(512 * 1024)
            var writtenTotal = 0L
            var lastReported = 0L
            val reportStep = (expectedSize / 100L).coerceIn(512L * 1024L, 4L * 1024L * 1024L)
            onProgress?.invoke(0L, expectedSize)
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(tmpDest, false).use { output ->
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        output.write(buf, 0, r)
                        writtenTotal += r
                        if (onProgress != null && (writtenTotal - lastReported >= reportStep || writtenTotal == expectedSize)) {
                            lastReported = writtenTotal
                            onProgress.invoke(writtenTotal, expectedSize)
                        }
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }
            if (!tmpDest.exists() || !tmpDest.canRead() || tmpDest.length() != expectedSize) {
                runCatching { tmpDest.delete() }
                return false
            }
            if (expectedSha256.isNotBlank()) {
                val actualSha = DownloadHelpers.computeSha256(tmpDest)
                if (!actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
                    runCatching { tmpDest.delete() }
                    return false
                }
            }
            if (!StreamContainerMuxer.replaceFileSafely(tmpDest, destFile)) {
                runCatching { tmpDest.delete() }
                return false
            }
            destFile.exists() && destFile.isFile && destFile.canRead() && destFile.length() == expectedSize
        } catch (_: Exception) {
            runCatching { tmpDest.delete() }
            false
        }
    }

    private companion object {
        val MEDIA_EXTS = hashSetOf(
            "mp4", "mkv", "mov", "webm", "ts", "flv", "avi", "m4v", "m4a", "mp3", "aac", "ogg", "wav"
        )
    }
}
