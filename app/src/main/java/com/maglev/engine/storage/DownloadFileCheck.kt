package com.maglev.engine.storage

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * Looks at the file of a finished link download: is it still where Maglev left it? It only reads; it never creates,
 * moves or deletes anything.
 *
 * The file lives at `folder/name` for the default folder, a direct custom folder, and staging before the copy. Once
 * the copy into a custom folder is done the staged file is freed, and the file is the document the copy created.
 *
 * "Can't look" is its own answer, never "absent": an unmounted volume, an SD card that is out, a revoked folder
 * permission or a folder that is itself gone all read as [Seen.UNKNOWN], so the row keeps what it showed and the
 * storage screens explain the folder problem.
 */
object DownloadFileCheck {
    enum class Seen { PRESENT, ABSENT, UNKNOWN }

    /**
     * Per-pass cache for SAF tree permission and root document existence checks, so checking many finished downloads in
     * the same tree verifies the tree once. Create one per pass and discard it afterwards.
     */
    class TreeCheckCache {
        private val readableTrees = HashMap<String, Boolean>()

        /** Returns the cached readability for [treeKey], or null if it has not been checked in this pass yet. */
        fun get(treeKey: String): Boolean? = readableTrees[treeKey]

        /** Records whether [treeKey] is readable for the remainder of this pass. */
        fun put(treeKey: String, readable: Boolean) {
            readableTrees[treeKey] = readable
        }    }

    /** Blocking (a content query for a copied file), call from IO. */
    fun look(
        context: Context,
        folder: String,
        name: String,
        copyUri: String?,
        treeCache: TreeCheckCache? = null,
    ): Seen {
        if (name.isEmpty()) return Seen.UNKNOWN
        val dir = File(folder)
        if (File(dir, name).isFile) return Seen.PRESENT
        if (copyUri != null) return lookDocument(context, Uri.parse(copyUri), treeCache)
        return if (folderReadable(dir)) Seen.ABSENT else Seen.UNKNOWN
    }

    /**
     * True when [dir] exists on mounted storage and can be listed, so a file missing from it is really gone.
     * A path outside shared storage (the app's own folder) reports MEDIA_UNKNOWN and is judged by the listing.
     */
    private fun folderReadable(dir: File): Boolean {
        val state = try {
            Environment.getExternalStorageState(dir)
        } catch (_: Exception) {
            Environment.MEDIA_UNKNOWN
        }
        if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY &&
            state != Environment.MEDIA_UNKNOWN
        ) return false
        return try {
            dir.isDirectory && dir.list() != null
        } catch (_: SecurityException) {
            false
        }
    }

    /** Pure helper for [lookDocument] so per-pass tree caching is unit-tested on the JVM. */
    internal fun checkDocumentWithCache(
        treeKey: String,
        treeCache: TreeCheckCache?,
        checkTreeAccessible: () -> Boolean,
        checkDocExists: () -> Boolean?,
    ): Seen {
        val cachedTreeOk = treeCache?.get(treeKey)
        val treeOk = cachedTreeOk ?: checkTreeAccessible().also { treeCache?.put(treeKey, it) }
        if (!treeOk) return Seen.UNKNOWN
        return when (checkDocExists()) {
            true -> Seen.PRESENT
            false -> {
                // Re-check once when readability came from cache so a mid-pass unmount or delete reads as UNKNOWN.
                if (cachedTreeOk == true && !checkTreeAccessible()) {
                    treeCache.put(treeKey, false)
                    Seen.UNKNOWN
                } else {
                    Seen.ABSENT
                }
            }
            null -> Seen.UNKNOWN
        }
    }

    /**
     * The document Maglev's copy created in the user's folder. Its folder must still be granted and readable first:
     * the documents provider answers "no such document" for a whole volume that is gone, too.
     */
    private fun lookDocument(context: Context, doc: Uri, treeCache: TreeCheckCache? = null): Seen {
        val tree = try {
            DocumentsContract.buildTreeDocumentUri(doc.authority, DocumentsContract.getTreeDocumentId(doc))
        } catch (_: Exception) {
            return Seen.UNKNOWN
        }
        return checkDocumentWithCache(
            treeKey = tree.toString(),
            treeCache = treeCache,
            checkTreeAccessible = { isTreeAccessible(context, tree) },
            checkDocExists = { exists(context, doc) },
        )
    }

    private fun isTreeAccessible(context: Context, tree: Uri): Boolean {
        val hasPerm = context.contentResolver.persistedUriPermissions.any {
            it.uri == tree && it.isReadPermission && it.isWritePermission
        }
        if (!hasPerm) return false
        val root = try {
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        } catch (_: Exception) {
            return false
        }
        return exists(context, root) == true
    }

    /**
     * True when the provider returns a row for [uri], false when it says there is no such document (a null cursor,
     * no row, FileNotFoundException, or the IllegalArgumentException the external storage provider throws for a
     * path that no longer exists), null when it refused or failed some other way.
     */
    private fun exists(context: Context, uri: Uri): Boolean? = try {
        context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.moveToFirst() } ?: false
    } catch (_: java.io.FileNotFoundException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: SecurityException) {
        null
    } catch (_: Exception) {
        null
    }
}
