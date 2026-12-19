package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.TypeConverter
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
    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    suspend fun getAllOnce(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): DownloadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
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

    @Query("UPDATE downloads SET url = :newUrl, headersJson = :headersJson, isHls = :isHls, mimeType = :mimeType, status = :status, errorMessage = '' WHERE id = :id")
    suspend fun refreshUrl(id: String, newUrl: String, headersJson: String, isHls: Boolean, mimeType: String, status: DownloadStatus)

    @Query("UPDATE downloads SET fileName = :fileName, localPath = :localPath, contentUri = :contentUri WHERE id = :id")
    suspend fun updateFileLocation(id: String, fileName: String, localPath: String, contentUri: String)

    @Query("DELETE FROM downloads WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT * FROM download_chunks WHERE downloadId = :downloadId ORDER BY startByte ASC")
    suspend fun getChunks(downloadId: String): List<DownloadChunkEntity>

    @Query("SELECT * FROM download_chunks WHERE downloadId = :downloadId ORDER BY startByte ASC")
    fun observeChunks(downloadId: String): Flow<List<DownloadChunkEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity)

    @Query("DELETE FROM bookmarks WHERE url = :url")
    suspend fun deleteBookmarkByUrl(url: String)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun deleteBookmarkById(id: Long)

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
