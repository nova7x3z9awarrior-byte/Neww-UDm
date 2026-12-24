package com.example.download

import com.example.data.local.DownloadStatus
import com.example.data.preferences.PostQueueAction
import kotlinx.coroutines.CancellationException

enum class DuplicateAction {
    ASK,
    KEEP_BOTH,
    RENAME,
    OVERWRITE,
    SKIP
}

data class DuplicateFileConflict(
    val options: DownloadRequestOptions,
    val resolvedFileName: String,
    val destinationFolder: String,
    val suggestedRename: String,
    val existingDownloadId: String? = null,
    val existingStatus: DownloadStatus? = null,
    val existingSizeBytes: Long = -1L,
    val existsOnDisk: Boolean = false
)

data class DownloadRequestOptions(
    val url: String,
    val fileName: String? = null,
    val pageUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val isHls: Boolean = false,
    val customParts: Int? = null,
    val customFolder: String? = null,
    val wifiOnly: Boolean = false,
    val retry: Boolean = true,
    val useProxy: Boolean = false,
    val proxyHost: String = "",
    val proxyPort: Int = 8080,
    val hiddenFile: Boolean = false,
    val useAdvanceMethod: Boolean = true,
    val startImmediately: Boolean = true,
    val addToQueueOnly: Boolean = false,
    val useSystemDownloadManager: Boolean = false,
    val knownSizeBytes: Long = -1L,
    val duplicateAction: DuplicateAction = DuplicateAction.ASK,
    val overwriteExistingId: String? = null,
    val queuePriority: Int = 0,
    val perItemSpeedLimitBytesPerSec: Long = 0L,
    val outputContainer: String = ""
)

enum class QueueMoveAction {
    TOP,
    UP,
    DOWN
}

data class PostQueueEvent(
    val action: PostQueueAction,
    val completedInCycle: Int
)

data class DownloadMetadataProbe(
    val contentLength: Long,
    val acceptRanges: Boolean,
    val etag: String,
    val suggestedName: String?,
    val isHls: Boolean,
    val responseHeaders: Map<String, String> = emptyMap(),
    val lastModified: String = ""
)

class PauseForGuardException(val reason: String) : CancellationException(reason)

class RangeNotSupportedException : IllegalStateException("Server did not honor byte range")

internal data class ProbeResult(
    val contentLength: Long,
    val acceptRanges: Boolean,
    val etag: String,
    val suggestedName: String?,
    val responseHeaders: Map<String, String> = emptyMap(),
    val lastModified: String = "",
    val probeFailed: Boolean = false,
    val httpCode: Int = 0
)

sealed class RefreshLinkResult {
    data class Accepted(
        val downloadId: String,
        val restartedFromScratch: Boolean = false
    ) : RefreshLinkResult()

    data class ResourceMismatch(
        val downloadId: String,
        val reason: String,
        val existingBytes: Long,
        val newTotalBytes: Long,
        val suggestedFileName: String? = null
    ) : RefreshLinkResult()

    data class MissingOrFinished(
        val downloadId: String,
        val reason: String
    ) : RefreshLinkResult()

    data class InvalidUrl(
        val reason: String
    ) : RefreshLinkResult()

    data class AlreadyRefreshing(
        val downloadId: String
    ) : RefreshLinkResult()

    data class Failed(
        val downloadId: String,
        val reason: String
    ) : RefreshLinkResult()
}

