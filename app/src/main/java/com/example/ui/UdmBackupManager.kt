package com.example.ui

import com.example.data.local.BookmarkEntity
import com.example.data.local.BookmarkFolderEntity
import com.example.data.local.BrowserDao
import com.example.data.local.DownloadDao
import com.example.data.preferences.SettingsRepository
import com.example.download.DownloadEngine
import com.example.download.DownloadHelpers
import com.example.download.DownloadRequestOptions
import com.example.download.DuplicateAction
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * Handles JSON backup export/restore for settings, bookmark folders, bookmarks,
 * and non-hidden downloads. Extracted from [UdmViewModel] for modularity.
 */
internal class UdmBackupManager(
    private val downloadDao: DownloadDao,
    private val browserDao: BrowserDao,
    private val settingsRepo: SettingsRepository,
    private val downloadEngine: DownloadEngine
) {
    suspend fun buildBackupJson(): String {
        // Exclude hidden vault downloads from unauthenticated backup exports
        val dlList = downloadDao.getAllOnce().filterNot { it.hiddenFile }
        val arr = JSONArray().apply {
            dlList.forEach { d ->
                put(
                    JSONObject()
                        .put("fileName", d.fileName)
                        .put("url", d.url)
                        .put("pageUrl", d.pageUrl)
                        .put("status", d.status.name)
                        .put("headersJson", d.headersJson)
                        .put("isHls", d.isHls)
                        .put("saveFolder", d.saveFolder)
                        .put("expectedChecksum", d.expectedChecksum)
                )
            }
        }
        val folders = browserDao.getBookmarkFoldersOnce()
        val folderNameById = folders.associate { it.id to it.name }
        val foldersArr = JSONArray().apply {
            folders.forEach { f -> put(JSONObject().put("name", f.name)) }
        }
        val bmArr = JSONArray().apply {
            browserDao.getBookmarksOnce().forEach { bm ->
                put(
                    JSONObject()
                        .put("title", bm.title)
                        .put("url", bm.url)
                        .put("folderName", folderNameById[bm.folderId].orEmpty())
                )
            }
        }
        val baseJson = settingsRepo.exportJson(arr)
        return JSONObject(baseJson)
            .put("bookmarkFolders", foldersArr)
            .put("bookmarks", bmArr)
            .toString(2)
    }

    suspend fun restoreFromBackupJson(raw: String): Boolean {
        val ok = settingsRepo.importJson(raw)
        if (!ok) return false
        runCatching {
            val root = JSONObject(raw)
            val folderIdByName = hashMapOf<String, Long>()
            browserDao.getBookmarkFoldersOnce().forEach { folderIdByName[it.name.lowercase()] = it.id }
            val foldersArr = root.optJSONArray("bookmarkFolders")
            if (foldersArr != null) {
                for (i in 0 until foldersArr.length()) {
                    val obj = foldersArr.optJSONObject(i) ?: continue
                    val name = obj.optString("name").trim()
                    if (name.isNotBlank() && !folderIdByName.containsKey(name.lowercase())) {
                        val newId = browserDao.insertBookmarkFolder(BookmarkFolderEntity(name = name))
                        if (newId > 0L) folderIdByName[name.lowercase()] = newId
                    }
                }
            }
            val bmArr = root.optJSONArray("bookmarks")
            if (bmArr != null) {
                val existingBmUrls = browserDao.getBookmarksOnce().map { it.url.trim().lowercase() }.toHashSet()
                for (i in 0 until bmArr.length()) {
                    val obj = bmArr.optJSONObject(i) ?: continue
                    val safeUrl = normalizeSafeBookmarkUrl(obj.optString("url")) ?: continue
                    if (existingBmUrls.add(safeUrl.lowercase())) {
                        val fName = obj.optString("folderName").trim()
                        val fId = if (fName.isNotBlank()) folderIdByName[fName.lowercase()] ?: 0L else 0L
                        browserDao.insertBookmark(
                            BookmarkEntity(
                                title = obj.optString("title").ifBlank { safeUrl },
                                url = safeUrl,
                                folderId = fId
                            )
                        )
                    }
                }
            }
            val arr = root.optJSONArray("downloads")
            if (arr != null && settingsRepo.getCurrent().backupIncludeDownloads) {
                val existingUrls = downloadDao.getAllOnce().map { it.url }.toSet()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url").trim()
                    if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
                    if (existingUrls.contains(url)) continue
                    val fileName = obj.optString("fileName")
                    val pageUrl = obj.optString("pageUrl")
                    val headersJson = obj.optString("headersJson")
                    val headers = if (headersJson.isNotBlank()) DownloadHelpers.decodeHeaders(headersJson) else emptyMap()
                    val isHls = obj.optBoolean("isHls", false) || DownloadHelpers.isHlsOrDashUrl(url)
                    val saveFolder = obj.optString("saveFolder").takeIf { it.isNotBlank() }
                    val resolvedName = fileName.takeIf { it.isNotBlank() }
                        ?: DownloadEngine.inferFileName(url, isHls)
                    // Never auto-start arbitrary URLs from an imported backup; restore paused for safety
                    downloadEngine.startNewDownload(
                        DownloadRequestOptions(
                            url = url,
                            fileName = resolvedName,
                            pageUrl = pageUrl,
                            headers = headers,
                            isHls = isHls,
                            customFolder = saveFolder,
                            startImmediately = false,
                            duplicateAction = DuplicateAction.KEEP_BOTH
                        )
                    )
                }
            }
        }
        return true
    }
}

internal fun normalizeSafeBookmarkUrl(input: String): String? {
    val raw = input.trim()
    if (raw.isEmpty() || raw.length > 4096) return null
    val candidate = if (raw.contains("://")) raw else {
        // Reject explicit non-http schemes without "//" (e.g., javascript:, data:, file:, about:)
        val colonIdx = raw.indexOf(':')
        val slashIdx = raw.indexOf('/')
        if (colonIdx > 0 && (slashIdx == -1 || colonIdx < slashIdx)) {
            val possibleScheme = raw.substring(0, colonIdx)
            val isPortOnly = possibleScheme.all { it.isLetterOrDigit() || it == '.' || it == '-' } &&
                raw.substring(colonIdx + 1).substringBefore('/').all { it.isDigit() }
            if (!isPortOnly) return null
        }
        "https://$raw"
    }
    return runCatching {
        val uri = URI(candidate)
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        if (host.any { it.isWhitespace() }) return null
        candidate
    }.getOrNull()
}
