package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.TypeConverter
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

class UdmTypeConverters {
    @TypeConverter
    fun fromStatus(status: DownloadStatus): String = status.name

    @TypeConverter
    fun toStatus(value: String): DownloadStatus =
        runCatching { DownloadStatus.valueOf(value) }.getOrDefault(DownloadStatus.PAUSED)
}

@Dao
interface DownloadDao {
    @Query("SELECT * FROM downloads ORDER BY queuePriority DESC, createdAt DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads ORDER BY queuePriority DESC, createdAt DESC")
    suspend fun getAllOnce(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE status = 'PAUSED' ORDER BY queuePriority DESC, createdAt DESC")
    suspend fun getPausedDownloads(): List<DownloadEntity>

    @Query("SELECT COUNT(*) FROM downloads WHERE status = 'PAUSED' AND errorMessage LIKE 'Scheduled for%'")
    suspend fun countScheduledPaused(): Int

    @Query("SELECT id FROM downloads WHERE status IN ('DOWNLOADING', 'QUEUED', 'MUXING')")
    suspend fun getActiveAndQueuedIds(): List<String>

    @Query("SELECT id FROM downloads WHERE status = 'FINISHED'")
    suspend fun getFinishedIds(): List<String>

    @Query("SELECT perItemSpeedLimitBytesPerSec FROM downloads WHERE id = :id LIMIT 1")
    suspend fun getPerItemSpeedLimit(id: String): Long?

    @Query("SELECT * FROM downloads WHERE LOWER(fileName) = LOWER(:fileName) AND hiddenFile = :hiddenFile")
    suspend fun findByFileNameAndHidden(fileName: String, hiddenFile: Boolean): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE status = 'QUEUED' ORDER BY queuePriority DESC, createdAt DESC")
    suspend fun getQueuedDownloads(): List<DownloadEntity>

    @Query("SELECT fileName FROM downloads WHERE LOWER(saveFolder) = LOWER(:saveFolder) AND hiddenFile = :hiddenFile")
    suspend fun getFileNamesInFolder(saveFolder: String, hiddenFile: Boolean): List<String>

    @Query("SELECT * FROM downloads WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): DownloadEntity?

    @Upsert
    suspend fun upsert(item: DownloadEntity)

    @Query(
        "UPDATE downloads SET downloadedBytes = :downloadedBytes, totalBytes = :totalBytes, speedBytesPerSec = :speed, status = :status, errorMessage = :error WHERE id = :id"
    )
    suspend fun updateProgress(
        id: String,
        downloadedBytes: Long,
        totalBytes: Long,
        speed: Long,
        status: DownloadStatus,
        error: String = ""
    )

    @Query("UPDATE downloads SET status = :status, speedBytesPerSec = 0, errorMessage = :error WHERE id = :id")
    suspend fun updateStatus(id: String, status: DownloadStatus, error: String = "")

    @Query("UPDATE downloads SET downloadedBytes = :downloadedBytes, speedBytesPerSec = 0 WHERE id = :id")
    suspend fun updateDownloadedBytesOnly(id: String, downloadedBytes: Long)

    @Query("UPDATE downloads SET etag = :etag, lastModified = :lastModified WHERE id = :id")
    suspend fun updateValidators(id: String, etag: String, lastModified: String)

    @Query("UPDATE downloads SET retryCount = :retryCount WHERE id = :id")
    suspend fun updateRetryCount(id: String, retryCount: Int)

    @Query(
        "UPDATE downloads SET url = :newUrl, headersJson = :headersJson, isHls = :isHls, mimeType = :mimeType, " +
            "pageUrl = CASE WHEN :newPageUrl != '' THEN :newPageUrl ELSE pageUrl END, " +
            "etag = '', lastModified = '', retryCount = 0, speedBytesPerSec = 0, " +
            "status = :status, errorMessage = '' WHERE id = :id"
    )
    suspend fun refreshUrl(
        id: String,
        newUrl: String,
        headersJson: String,
        isHls: Boolean,
        mimeType: String,
        newPageUrl: String = "",
        status: DownloadStatus
    )

    @Query("UPDATE downloads SET fileName = :fileName, localPath = :localPath, contentUri = :contentUri WHERE id = :id")
    suspend fun updateFileLocation(id: String, fileName: String, localPath: String, contentUri: String)

    @Query("UPDATE downloads SET queuePriority = :priority WHERE id = :id")
    suspend fun updateQueuePriority(id: String, priority: Int)

    @Query("SELECT COALESCE(MAX(queuePriority), 0) FROM downloads")
    suspend fun getMaxQueuePriority(): Int

    @Query("UPDATE downloads SET perItemSpeedLimitBytesPerSec = :bytesPerSec WHERE id = :id")
    suspend fun updatePerItemSpeedLimit(id: String, bytesPerSec: Long)

    @Query("UPDATE downloads SET outputContainer = :container WHERE id = :id")
    suspend fun updateOutputContainer(id: String, container: String)

    @Query("UPDATE downloads SET status = 'QUEUED', speedBytesPerSec = 0, errorMessage = '' WHERE status = 'PAUSED'")
    suspend fun resumeAllPaused()

    @Query("DELETE FROM downloads WHERE status = 'FINISHED'")
    suspend fun deleteFinished()

    @Query("DELETE FROM downloads WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT * FROM download_chunks WHERE downloadId = :downloadId ORDER BY startByte ASC")
    suspend fun getChunks(downloadId: String): List<DownloadChunkEntity>

    @Query("SELECT * FROM download_chunks WHERE downloadId = :downloadId ORDER BY startByte ASC")
    fun observeChunks(downloadId: String): Flow<List<DownloadChunkEntity>>

    @Upsert
    suspend fun upsertChunks(chunks: List<DownloadChunkEntity>)

    @Query("UPDATE download_chunks SET currentByte = :currentByte, completed = :completed WHERE downloadId = :downloadId AND chunkIndex = :chunkIndex")
    suspend fun updateChunk(downloadId: String, chunkIndex: Int, currentByte: Long, completed: Boolean)

    @Query("DELETE FROM download_chunks WHERE downloadId = :downloadId")
    suspend fun deleteChunks(downloadId: String)
}

@Dao
interface BrowserDao {
    @Query("SELECT * FROM bookmarks ORDER BY createdAt DESC")
    fun observeBookmarks(): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks ORDER BY createdAt DESC")
    suspend fun getBookmarksOnce(): List<BookmarkEntity>

    @Query("SELECT * FROM bookmarks WHERE LOWER(TRIM(url)) = LOWER(TRIM(:url)) LIMIT 1")
    suspend fun getBookmarkByUrl(url: String): BookmarkEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity)

    @Query("UPDATE bookmarks SET title = :title, url = :url, folderId = :folderId WHERE id = :id")
    suspend fun updateBookmark(id: Long, title: String, url: String, folderId: Long)

    @Query("UPDATE bookmarks SET folderId = :folderId WHERE id = :id")
    suspend fun moveBookmarkToFolder(id: Long, folderId: Long)

    @Query("UPDATE bookmarks SET folderId = 0 WHERE folderId = :folderId")
    suspend fun moveBookmarksToRoot(folderId: Long)

    @Query("DELETE FROM bookmarks WHERE url = :url")
    suspend fun deleteBookmarkByUrl(url: String)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun deleteBookmarkById(id: Long)

    @Query("SELECT * FROM bookmark_folders ORDER BY name COLLATE NOCASE ASC, createdAt ASC")
    fun observeBookmarkFolders(): Flow<List<BookmarkFolderEntity>>

    @Query("SELECT * FROM bookmark_folders ORDER BY name COLLATE NOCASE ASC, createdAt ASC")
    suspend fun getBookmarkFoldersOnce(): List<BookmarkFolderEntity>

    @Query("SELECT * FROM bookmark_folders WHERE LOWER(TRIM(name)) = LOWER(TRIM(:name)) LIMIT 1")
    suspend fun getBookmarkFolderByName(name: String): BookmarkFolderEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBookmarkFolder(folder: BookmarkFolderEntity): Long

    @Query("UPDATE bookmark_folders SET name = :name WHERE id = :id")
    suspend fun renameBookmarkFolder(id: Long, name: String)

    @Query("DELETE FROM bookmark_folders WHERE id = :id")
    suspend fun deleteBookmarkFolderById(id: Long)

    @Query("SELECT * FROM history ORDER BY visitedAt DESC LIMIT 200")
    fun observeHistory(): Flow<List<HistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertHistory(entry: HistoryEntity)

    @Query("DELETE FROM history WHERE url = :url")
    suspend fun deleteHistoryByUrl(url: String)

    @Query("DELETE FROM history WHERE id = :id")
    suspend fun deleteHistoryById(id: Long)

    @Query("UPDATE history SET title = :title WHERE url = :url")
    suspend fun updateHistoryTitleByUrl(url: String, title: String)

    @Query("DELETE FROM history WHERE id NOT IN (SELECT id FROM history ORDER BY visitedAt DESC LIMIT 500)")
    suspend fun pruneHistory()

    @Query("DELETE FROM history")
    suspend fun clearHistory()

    @Query("SELECT * FROM saved_credentials ORDER BY updatedAt DESC")
    fun observeCredentials(): Flow<List<SavedCredentialEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCredential(credential: SavedCredentialEntity)

    @Query("DELETE FROM saved_credentials WHERE id = :id")
    suspend fun deleteCredential(id: Long)
}
