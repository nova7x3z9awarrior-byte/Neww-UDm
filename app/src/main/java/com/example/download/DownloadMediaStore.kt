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
        expectedSha256: String = "",
        verifyContentChecksum: Boolean = expectedSha256.isNotBlank(),
        onProgress: ((writtenBytes: Long, totalBytes: Long) -> Unit)? = null,
        onVerifyProgress: ((readBytes: Long, totalBytes: Long) -> Unit)? = null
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
            val digest = if (verifyContentChecksum && expectedSha256.isBlank()) {
                java.security.MessageDigest.getInstance("SHA-256")
            } else null
            val buf = ByteArray(1024 * 1024)
            var writtenTotal = 0L
            var lastReported = 0L
            val reportStep = (expectedSize / 100L).coerceIn(512L * 1024L, 4L * 1024L * 1024L)
            onProgress?.invoke(0L, expectedSize)
            outStream.use { out ->
                FileInputStream(srcFile).use { input ->
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                        digest?.update(buf, 0, r)
                        writtenTotal += r
                        if (onProgress != null && (writtenTotal - lastReported >= reportStep || writtenTotal == expectedSize)) {
                            lastReported = writtenTotal
                            onProgress.invoke(writtenTotal, expectedSize)
                        }
                    }
                }
                out.flush()
            }
            if (writtenTotal != expectedSize) {
                throw IOException("MediaStore copy byte count mismatch ($writtenTotal != $expectedSize)")
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            val shaToVerify = if (verifyContentChecksum) {
                expectedSha256.ifBlank { digest?.digest()?.joinToString("") { "%02x".format(it) }.orEmpty() }
            } else {
                ""
            }
            if (!verifyExportedUri(uri.toString(), expectedSize, shaToVerify, onVerifyProgress)) {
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
        expectedSha256: String = "",
        onProgress: ((readBytes: Long, totalBytes: Long) -> Unit)? = null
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
                var lastReported = 0L
                val step = (expectedSize / 100L).coerceIn(512L * 1024L, 4L * 1024L * 1024L)
                val buf = ByteArray(1024 * 1024)
                val stream = resolver.openInputStream(uri) ?: return@runCatching false
                onProgress?.invoke(0L, expectedSize)
                stream.use { input ->
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        md.update(buf, 0, r)
                        totalRead += r
                        if (onProgress != null && expectedSize > 0L && (totalRead - lastReported >= step || totalRead == expectedSize)) {
                            lastReported = totalRead
                            onProgress.invoke(totalRead, expectedSize)
                        }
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

    data class FileDeleteOutcome(
        val allRemoved: Boolean,
        val removedFiles: Int,
        val removedMediaStoreEntries: Int,
        val remainingPaths: List<String> = emptyList()
    )

    /**
     * Completely removes all known copies of a download: explicit localPath, MediaStore contentUri,
     * MediaStore Downloads entry by (DISPLAY_NAME, RELATIVE_PATH), app/folder/hidden/fallback/public
     * Downloads copies, and all working/part/remux/temp artifacts belonging to [item.id].
     */
    fun deleteAllCopiesForDownload(item: DownloadEntity): FileDeleteOutcome {
        var removedFiles = 0
        var removedMediaStore = 0
        val remaining = mutableListOf<String>()

        fun tryDeleteFile(file: File) {
            if (!file.exists()) return
            val deleted = runCatching {
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }.getOrDefault(false)
            if (deleted || !file.exists()) {
                removedFiles++
            } else {
                remaining.add(file.absolutePath)
            }
        }

        // 1. Explicit local path saved in DB
        if (item.localPath.isNotBlank()) {
            tryDeleteFile(File(item.localPath))
        }

        // 2. Explicit MediaStore content URI saved in DB
        if (item.contentUri.startsWith("content://")) {
            val uri = runCatching { Uri.parse(item.contentUri) }.getOrNull()
            if (uri != null) {
                val deletedRows = runCatching {
                    context.contentResolver.delete(uri, null, null)
                }.getOrDefault(0)
                if (deletedRows > 0) {
                    removedMediaStore += deletedRows
                } else {
                    val stillExists = runCatching {
                        context.contentResolver.query(
                            uri,
                            arrayOf(MediaStore.MediaColumns._ID),
                            null,
                            null,
                            null
                        )?.use { it.moveToFirst() } == true
                    }.getOrDefault(false)
                    if (stillExists) {
                        remaining.add(item.contentUri)
                    }
                }
            }
        }

        // 3. Matching MediaStore Downloads entries by (DISPLAY_NAME, RELATIVE_PATH)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && item.fileName.isNotBlank()) {
            val subFolder = DownloadHelpers.toMediaStoreRelativeSubfolder(item.saveFolder)
            val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$subFolder/"
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            val args = arrayOf(item.fileName, relPath)
            val rows = runCatching {
                context.contentResolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, selection, args)
            }.getOrDefault(0)
            removedMediaStore += rows
        }

        // 4. Known file-system directories (saveFolder, app-scoped Downloads dir, fallback dir, hidden dir, public Downloads)
        if (item.fileName.isNotBlank()) {
            val candidateDirs = linkedSetOf<File>()
            if (item.saveFolder.isNotBlank()) {
                val sf = File(item.saveFolder)
                if (sf.isAbsolute) candidateDirs.add(sf)
            }
            runCatching { candidateDirs.add(resolveLocalDirForFolder(item.saveFolder, hiddenFile = false)) }
            runCatching { candidateDirs.add(hiddenDownloadsDirProvider()) }
            runCatching { candidateDirs.add(fallbackDownloadsDirProvider()) }
            runCatching {
                val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val sub = DownloadHelpers.toMediaStoreRelativeSubfolder(item.saveFolder)
                if (pub != null) {
                    candidateDirs.add(File(pub, sub))
                    candidateDirs.add(pub)
                }
            }
            for (dir in candidateDirs) {
                tryDeleteFile(File(dir, item.fileName))
            }
        }

        // 5. All working chunks, partial files, remux/mux temp artifacts
        cleanupWorkingFiles(item.id)

        return FileDeleteOutcome(
            allRemoved = remaining.isEmpty(),
            removedFiles = removedFiles,
            removedMediaStoreEntries = removedMediaStore,
            remainingPaths = remaining
        )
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
        runCatching { File(activeDir, "${id}_remux.mp4").delete() }
        runCatching { File(activeDir, "${id}.udmtmp").delete() }
        runCatching { File(activeDir, "hls_$id").deleteRecursively() }
        runCatching { File(activeDir, "dash_$id").deleteRecursively() }
        runCatching {
            activeDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("${id}_") || f.name.startsWith("${id}.muxtmp") || f.name.startsWith("${id}.udmtmp")) {
                    if (f.isDirectory) f.deleteRecursively() else f.delete()
                }
            }
        }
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
