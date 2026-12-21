package com.example.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class DownloadStatus {
    DOWNLOADING,
    PAUSED,
    QUEUED,
    MUXING,
    FINISHED,
    ERROR
}

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val id: String,
    val fileName: String,
    val url: String,
    val pageUrl: String = "",
    val headersJson: String = "{}",
    val mimeType: String = "application/octet-stream",
    val isHls: Boolean = false,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val speedBytesPerSec: Long = 0L,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val localPath: String = "",
    val contentUri: String = "",
    val saveFolder: String = "Download/UDM",
    val etag: String = "",
    val lastModified: String = "",
    val expectedChecksum: String = "",
    val retryCount: Int = 0,
    val partsCount: Int = 32,
    val supportsRange: Boolean = false,
    val wifiOnly: Boolean = false,
    val autoRetryOverride: Boolean = true,
    val hiddenFile: Boolean = false,
    val useAdvanceMethod: Boolean = true,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val errorMessage: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val queuePriority: Int = 0,
    val perItemSpeedLimitBytesPerSec: Long = 0L,
    val outputContainer: String = ""
)

@Entity(
    tableName = "download_chunks",
    primaryKeys = ["downloadId", "chunkIndex"],
    foreignKeys = [
        ForeignKey(
            entity = DownloadEntity::class,
            parentColumns = ["id"],
            childColumns = ["downloadId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("downloadId")]
)
data class DownloadChunkEntity(
    val downloadId: String,
    val chunkIndex: Int,
    val startByte: Long,
    val endByte: Long,
    val currentByte: Long,
    val completed: Boolean = false,
    val retryCount: Int = 0
)

@Entity(tableName = "bookmark_folders")
data class BookmarkFolderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "bookmarks")
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val url: String,
    val createdAt: Long = System.currentTimeMillis(),
    val folderId: Long = 0L
)

@Entity(tableName = "history")
data class HistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val url: String,
    val visitedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "saved_credentials")
data class SavedCredentialEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val host: String,
    val username: String,
    val encryptedPassword: String,
    val updatedAt: Long = System.currentTimeMillis()
)
