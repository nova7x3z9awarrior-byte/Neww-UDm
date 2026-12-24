package com.example.download

import android.content.Context
import android.os.Build
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.SettingsRepository
import java.io.File

/**
 * Handles post-download finalization: optional FFmpeg container remuxing/conversion,
 * media plausibility & SHA-256 verification, MediaStore export (or app-private fallback),
 * DB completion commit, temp cleanup, and completion notification.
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
    suspend fun finalizeCompletedFile(item: DownloadEntity, sourcePartFile: File) {
        val activeDir = activeDirProvider()
        val settings = settingsRepository.getCurrent()
        val latestDb = downloadDao.getById(item.id)
        var effectiveItem = if (latestDb != null) {
            item.copy(
                outputContainer = latestDb.outputContainer,
                saveFolder = latestDb.saveFolder
            )
        } else {
            item
        }
        var effectiveSource = sourcePartFile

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
                effectiveItem = item.copy(
                    fileName = nextName,
                    mimeType = remuxResult.mimeType,
                    outputContainer = desiredExt
                )
                effectiveSource = remuxedFile
                runCatching { sourcePartFile.delete() }
            }
        }

        val finalSize = effectiveSource.length()
        progressTracker.updateFinalizationProgress(
            downloadId = item.id,
            stage = TransferStage.VERIFYING,
            processedBytes = finalSize,
            totalBytes = finalSize,
            percent = 99,
            detailText = "Verifying"
        )
        if (!StreamContainerMuxer.isPlausibleMediaOutput(effectiveSource, effectiveItem.fileName)) {
            throw IllegalStateException("Downloaded file appears invalid or is an HTML error page instead of media.")
        }
        if (effectiveItem.expectedChecksum.isNotBlank()) {
            val actualSha = DownloadHelpers.computeSha256(effectiveSource)
            if (!actualSha.equals(effectiveItem.expectedChecksum.trim(), ignoreCase = true)) {
                throw IllegalStateException("Checksum verification failed. Part files preserved — tap Resume to verify.")
            }
        }
        progressTracker.updateFinalizationProgress(
            downloadId = item.id,
            stage = TransferStage.SAVING,
            processedBytes = finalSize,
            totalBytes = finalSize,
            percent = 99,
            detailText = "Saving"
        )
        val categorizedFolder = DownloadHelpers.resolveCategorizedFolder(
            effectiveItem.saveFolder,
            effectiveItem.fileName,
            effectiveItem.isHls
        )
        var finalLocalPath = ""
        var exportedContentUri = ""
        var savedName = effectiveItem.fileName

        var mediaStoreFallbackNote = ""
        if (!effectiveItem.hiddenFile && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val exported = mediaStore.exportToMediaStoreDownloads(
                effectiveSource,
                effectiveItem.fileName,
                effectiveItem.mimeType,
                categorizedFolder
            )
            if (exported != null) {
                exportedContentUri = exported.first
                savedName = exported.second
                effectiveSource.delete()
            } else {
                mediaStoreFallbackNote = "Saved in app-private storage (public Downloads export unavailable)"
            }
        }

        if (exportedContentUri.isBlank()) {
            val destDir = mediaStore.resolveLocalDirForFolder(categorizedFolder, effectiveItem.hiddenFile)
            val finalAppFile = mediaStore.uniqueFile(destDir, effectiveItem.fileName)
            if (!effectiveSource.renameTo(finalAppFile)) {
                effectiveSource.inputStream().use { input ->
                    finalAppFile.outputStream().use { output ->
                        input.copyTo(output, bufferSize = 65536)
                    }
                }
                effectiveSource.delete()
            }
            finalLocalPath = finalAppFile.absolutePath
            savedName = finalAppFile.name
        }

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
        downloadDao.deleteChunks(effectiveItem.id)
        DownloadPartStore.deletePartsDir(activeDir, effectiveItem.id)
        progressTracker.clearItem(effectiveItem.id)
        onDownloadFinished(effectiveItem.id)

        settingsRepository.update { s ->
            s.copy(
                totalDownloadedBytes = s.totalDownloadedBytes + finalSize,
                completedCount = s.completedCount + 1
            )
        }
        DownloadForegroundService.notifyCompletion(context, savedName, settingsRepository.getCurrent())
    }

    private companion object {
        val MEDIA_EXTS = hashSetOf(
            "mp4", "mkv", "mov", "webm", "ts", "flv", "avi", "m4v", "m4a", "mp3", "aac", "ogg", "wav"
        )
    }
}
