package com.example.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.browser.MediaExtractorEngine
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

/**
 * Focused helper for download file renaming, folder moves/copies, saved working-file
 * inspection, and resource-identity checks. Extracted from [DownloadEngine].
 */
internal class DownloadFileManager(
    private val context: Context,
    private val downloadDao: DownloadDao,
    private val mediaStore: DownloadMediaStore,
    private val activeDirProvider: () -> File,
    private val fallbackDownloadsDirProvider: () -> File
) {
    fun hasSavedWorkingFiles(id: String): Boolean {
        val activeDir = activeDirProvider()
        val singlePart = File(activeDir, "$id.part")
        if (singlePart.exists() && singlePart.length() > 0L) return true
        val partsDir = DownloadPartStore.partsDirFor(activeDir, id)
        if (partsDir.exists() && partsDir.listFiles()?.any { it.isFile && it.name.endsWith(".bin") && it.length() > 0L } == true) {
            return true
        }
        val hlsDir = File(activeDir, "hls_$id")
        if (hlsDir.exists() && hlsDir.listFiles()?.isNotEmpty() == true) return true
        val dashDir = File(activeDir, "dash_$id")
        if (dashDir.exists() && dashDir.listFiles()?.isNotEmpty() == true) return true
        return false
    }

    fun computeSavedHttpBytes(id: String, fallbackDbBytes: Long): Long {
        val activeDir = activeDirProvider()
        val singlePart = File(activeDir, "$id.part")
        val singleBytes = if (singlePart.exists()) singlePart.length().coerceAtLeast(0L) else 0L
        val partsDir = DownloadPartStore.partsDirFor(activeDir, id)
        val partBytes = if (partsDir.exists()) {
            partsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".bin") }?.sumOf { it.length().coerceAtLeast(0L) } ?: 0L
        } else 0L
        return maxOf(singleBytes, partBytes, fallbackDbBytes.coerceAtLeast(0L))
    }

    fun isDistinctResourceFileName(existingName: String, candidateName: String?): Boolean {
        val cand = candidateName?.trim()?.takeIf { it.isNotBlank() } ?: return false
        val orig = existingName.trim().takeIf { it.isNotBlank() } ?: return false
        val cleanOrig = DownloadHelpers.sanitizeFileName(orig).lowercase()
        val cleanCand = DownloadHelpers.sanitizeFileName(cand).lowercase()
        if (cleanOrig == cleanCand) return false
        if (cleanOrig.startsWith("download_") || cleanCand.startsWith("download_")) return false
        if (cleanOrig.startsWith("stream_") || cleanCand.startsWith("stream_")) return false
        if (MediaExtractorEngine.isGenericOrRandomFileName(cleanOrig) ||
            MediaExtractorEngine.isGenericOrRandomFileName(cleanCand)
        ) {
            return false
        }
        return true
    }

    fun isPermanentHttpErrorMessage(msg: String): Boolean =
        msg.contains("Link expired", ignoreCase = true) ||
            msg.contains("Signed link expired", ignoreCase = true) ||
            msg.contains("Access denied", ignoreCase = true) ||
            msg.contains("Access restricted", ignoreCase = true) ||
            msg.contains("Sign-in or session required", ignoreCase = true) ||
            msg.contains("Missing or expired browser cookies", ignoreCase = true) ||
            msg.contains("hotlink/Referer", ignoreCase = true) ||
            msg.contains("anti-bot check", ignoreCase = true) ||
            msg.contains("rejected URL signature", ignoreCase = true) ||
            msg.contains("rejected byte-range request", ignoreCase = true) ||
            msg.contains("HTTP 401", ignoreCase = true) ||
            msg.contains("HTTP 403", ignoreCase = true) ||
            msg.contains("HTTP 404", ignoreCase = true) ||
            msg.contains("HTTP 410", ignoreCase = true) ||
            msg.contains("File not found", ignoreCase = true)

    suspend fun renameDownload(id: String, newName: String) = withContext(Dispatchers.IO) {
        val item = downloadDao.getById(id) ?: return@withContext
        val sanitized = DownloadHelpers.sanitizeFileName(newName)
        var finalDisplayName = sanitized
        var updatedLocal = item.localPath
        val updatedUri = item.contentUri

        if (item.localPath.isNotBlank()) {
            val oldFile = File(item.localPath)
            if (oldFile.exists()) {
                val dstFile = mediaStore.uniqueFile(oldFile.parentFile ?: fallbackDownloadsDirProvider(), sanitized)
                if (oldFile.renameTo(dstFile)) {
                    updatedLocal = dstFile.absolutePath
                    finalDisplayName = dstFile.name
                }
            }
        }
        if (item.contentUri.startsWith("content://")) {
            runCatching {
                val uri = Uri.parse(item.contentUri)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, finalDisplayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, DownloadHelpers.guessMimeType(finalDisplayName))
                }
                context.contentResolver.update(uri, values, null, null)
            }
        }
        downloadDao.updateFileLocation(id, finalDisplayName, updatedLocal, updatedUri)
    }

    suspend fun moveDownloadToFolder(id: String, targetFolderInput: String): Boolean = withContext(Dispatchers.IO) {
        val item = downloadDao.getById(id) ?: return@withContext false
        val normalizedTarget = DownloadHelpers.normalizeDisplayFolder(targetFolderInput)
        val relSub = DownloadHelpers.toMediaStoreRelativeSubfolder(normalizedTarget)
        var updatedLocal = item.localPath
        val updatedUri = item.contentUri
        var moved = false

        if (item.contentUri.startsWith("content://") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            moved = runCatching {
                val uri = Uri.parse(item.contentUri)
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$relSub")
                }
                context.contentResolver.update(uri, values, null, null) > 0
            }.getOrDefault(false)
        }

        if (item.localPath.isNotBlank()) {
            val oldFile = File(item.localPath)
            if (oldFile.exists()) {
                val targetDir = mediaStore.resolveLocalDirForFolder(normalizedTarget, item.hiddenFile)
                val dstFile = mediaStore.uniqueFile(targetDir, item.fileName)
                if (oldFile.renameTo(dstFile) || runCatching { oldFile.copyTo(dstFile, true); oldFile.delete() }.getOrDefault(false)) {
                    updatedLocal = dstFile.absolutePath
                    moved = true
                }
            }
        }

        if (moved || item.status != DownloadStatus.FINISHED) {
            downloadDao.upsert(item.copy(saveFolder = normalizedTarget, localPath = updatedLocal, contentUri = updatedUri))
            true
        } else false
    }

    suspend fun copyDownloadToFolder(
        id: String,
        targetFolderInput: String,
        newFileName: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val item = downloadDao.getById(id) ?: return@withContext false
        val normalizedTarget = DownloadHelpers.normalizeDisplayFolder(targetFolderInput)
        val targetName = DownloadHelpers.sanitizeFileName(newFileName?.takeIf { it.isNotBlank() } ?: item.fileName)
        val relSub = DownloadHelpers.toMediaStoreRelativeSubfolder(normalizedTarget)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !item.hiddenFile) {
            val copiedUri = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, targetName)
                    put(MediaStore.Downloads.MIME_TYPE, DownloadHelpers.guessMimeType(targetName))
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$relSub")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val dstUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
                val inputStream = when {
                    item.contentUri.startsWith("content://") -> resolver.openInputStream(Uri.parse(item.contentUri))
                    item.localPath.isNotBlank() && File(item.localPath).exists() -> FileInputStream(File(item.localPath))
                    else -> null
                } ?: return@runCatching null

                inputStream.use { input ->
                    resolver.openOutputStream(dstUri)?.use { output -> input.copyTo(output) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(dstUri, values, null, null)
                dstUri.toString()
            }.getOrNull()
            if (copiedUri != null) return@withContext true
        }

        if (item.localPath.isNotBlank()) {
            val srcFile = File(item.localPath)
            if (srcFile.exists()) {
                val targetDir = mediaStore.resolveLocalDirForFolder(normalizedTarget, item.hiddenFile)
                val dstFile = mediaStore.uniqueFile(targetDir, targetName)
                return@withContext runCatching { srcFile.copyTo(dstFile, overwrite = false); true }.getOrDefault(false)
            }
        }
        false
    }
}
