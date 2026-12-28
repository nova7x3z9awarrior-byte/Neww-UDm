package com.example.download

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.example.data.local.DownloadEntity
import java.io.File
import java.io.FileInputStream
import java.io.IOException

internal class DownloadMediaStore(
    private val context: Context,
    private val activeDirProvider: () -> File,
    private val hiddenDownloadsDirProvider: () -> File,
    private val fallbackDownloadsDirProvider: () -> File
) {
    fun resolveLocalDirForFolder(folder: String, hiddenFile: Boolean): File {
        if (hiddenFile) return hiddenDownloadsDirProvider()
        val sub = DownloadHelpers.toMediaStoreRelativeSubfolder(folder)
        return File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, sub)
            .apply { if (!exists()) mkdirs() }
    }

    fun exportToMediaStoreDownloads(
        srcFile: File,
        fileName: String,
        mimeType: String,
        saveFolder: String,
        expectedSha256: String = ""
    ): Pair<String, String>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val expectedSize = srcFile.length()
        if (!srcFile.exists() || expectedSize <= 0L) return null
        val resolver = context.contentResolver
        val subFolder = DownloadHelpers.toMediaStoreRelativeSubfolder(saveFolder)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$subFolder")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull()
            ?: return null
        return try {
            val outStream = resolver.openOutputStream(uri)
                ?: throw IOException("Failed to open MediaStore output stream")
            outStream.use { out ->
                FileInputStream(srcFile).use { input -> input.copyTo(out, bufferSize = 256 * 1024) }
                out.flush()
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            if (!verifyExportedUri(uri.toString(), expectedSize, expectedSha256)) {
                throw IOException("MediaStore export verification failed (size/readability/checksum)")
            }

            val actualName = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: fileName
            uri.toString() to actualName
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    fun verifyExportedUri(
        contentUri: String,
        expectedSize: Long,
        expectedSha256: String = ""
    ): Boolean {
        if (!contentUri.startsWith("content://")) return false
        return runCatching {
            val uri = Uri.parse(contentUri)
            val resolver = context.contentResolver
            val reportedSize = resolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else -1L
            } ?: -1L
            if (expectedSize > 0L && reportedSize > 0L && reportedSize != expectedSize) {
                return@runCatching false
            }
            if (expectedSha256.isNotBlank()) {
                val md = java.security.MessageDigest.getInstance("SHA-256")
                var totalRead = 0L
                val buf = ByteArray(64 * 1024)
                val stream = resolver.openInputStream(uri) ?: return@runCatching false
                stream.use { input ->
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        md.update(buf, 0, r)
                        totalRead += r
                    }
                }
                if (expectedSize > 0L && totalRead != expectedSize) return@runCatching false
                val actualSha = md.digest().joinToString("") { "%02x".format(it) }
                actualSha.equals(expectedSha256.trim(), ignoreCase = true)
            } else {
                val stream = resolver.openInputStream(uri) ?: return@runCatching false
                stream.use { input ->
                    val probe = ByteArray(1)
                    val firstRead = input.read(probe)
                    firstRead > 0 || expectedSize == 0L
                }
            }
        }.getOrDefault(false)
    }

    fun findMediaStoreFileSize(fileName: String, saveFolder: String): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1L
        val subFolder = DownloadHelpers.toMediaStoreRelativeSubfolder(saveFolder)
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$subFolder/"
        return runCatching {
            val projection = arrayOf(MediaStore.MediaColumns.SIZE)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            val args = arrayOf(fileName, relPath)
            context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, null)?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else -1L
            } ?: -1L
        }.getOrDefault(-1L)
    }

    fun listMediaStoreNamesInFolder(saveFolder: String): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val subFolder = DownloadHelpers.toMediaStoreRelativeSubfolder(saveFolder)
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$subFolder/"
        return runCatching {
            val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            val args = arrayOf(relPath)
            buildList {
                context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, null)?.use { c ->
                    while (c.moveToNext()) {
                        c.getString(0)?.takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun deleteMediaStoreDuplicates(fileName: String, saveFolder: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val subFolder = DownloadHelpers.toMediaStoreRelativeSubfolder(saveFolder)
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$subFolder/"
        runCatching {
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            context.contentResolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, selection, arrayOf(fileName, relPath))
        }
    }

    fun openFileIntent(item: DownloadEntity): Intent? {
        val uri = resolvePlayableOrShareUri(item) ?: return null
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun shareFileIntent(item: DownloadEntity): Intent? {
        val uri = resolvePlayableOrShareUri(item) ?: return null
        return Intent(Intent.ACTION_SEND).apply {
            type = item.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun openFolderIntent(item: DownloadEntity): Intent {
        val sub = DownloadHelpers.toMediaStoreRelativeSubfolder(item.saveFolder)
        val docId = "primary:Download/$sub"
        val docTreeUri = Uri.parse(
            "content://com.android.externalstorage.documents/document/${Uri.encode(docId)}"
        )
        val viewDirIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docTreeUri, "vnd.android.document/directory")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (viewDirIntent.resolveActivity(context.packageManager) != null) {
            return viewDirIntent
        }
        return Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun resolvePlayableOrShareUri(item: DownloadEntity): Uri? {
        if (item.contentUri.startsWith("content://")) {
            return Uri.parse(item.contentUri)
        }
        if (item.localPath.isNotBlank()) {
            val file = File(item.localPath)
            if (file.exists()) {
                return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }
        }
        return null
    }

    fun cleanupWorkingFiles(id: String) {
        val activeDir = activeDirProvider()
        DownloadPartStore.deletePartsDir(activeDir, id)
        runCatching { File(activeDir, "$id.part").delete() }
        runCatching { File(activeDir, "$id.part.assembling").delete() }
        runCatching { File(activeDir, "$id.part.prefix").delete() }
        runCatching { File(activeDir, "${id}_muxed.mp4").delete() }
        runCatching { File(activeDir, "${id}_dash_muxed.mp4").delete() }
        runCatching { File(activeDir, "${id}_dash_muxed.webm").delete() }
        runCatching { File(activeDir, "${id}_dash_muxed.m4a").delete() }
        runCatching { File(activeDir, "hls_$id").deleteRecursively() }
        runCatching { File(activeDir, "dash_$id").deleteRecursively() }
    }

    fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$i$ext")
            i++
        }
        return candidate
    }

    fun fallbackDir(): File = fallbackDownloadsDirProvider()
}
