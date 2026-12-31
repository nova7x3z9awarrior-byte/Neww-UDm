package com.example.ui.transfers

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.DownloadPageStyle
import com.example.data.preferences.UdmSettings
import com.example.download.DownloadHelpers
import com.example.download.DownloadLiveTelemetry
import com.example.download.DownloadProgressTracker
import com.example.download.DownloadTimerStore
import com.example.download.FfmpegMediaEngine
import com.example.download.TransferStage
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HatchedProgressBar
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle

@Composable
internal fun TransferItemCard(
    item: DownloadEntity,
    settings: UdmSettings,
    telemetry: DownloadLiveTelemetry? = null,
    finishedElapsedMs: Long = 0L,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
    onTogglePauseResume: () -> Unit,
    onOpenMenu: () -> Unit,
    onCardClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    val p = LocalUdmPalette.current
    val isMuxing = item.status == DownloadStatus.MUXING
    val isNetworkDownloading = item.status == DownloadStatus.DOWNLOADING
    val isFinished = item.status == DownloadStatus.FINISHED
    val isError = item.status == DownloadStatus.ERROR
    val isDownloading = isNetworkDownloading || isMuxing || item.status == DownloadStatus.QUEUED

    val displayDownloadedBytes = when {
        isMuxing && telemetry != null -> telemetry.processedBytes
        isNetworkDownloading && telemetry != null && telemetry.isNetworkActive && telemetry.processedBytes > 0L -> telemetry.processedBytes
        else -> item.downloadedBytes
    }
    val displayTotalBytes = when {
        isMuxing && telemetry != null && telemetry.totalBytes > 0L -> telemetry.totalBytes
        isNetworkDownloading && telemetry != null && telemetry.totalBytes > 0L -> telemetry.totalBytes
        else -> item.totalBytes
    }
    val isPausing = isNetworkDownloading && telemetry?.stage == TransferStage.PAUSING
    val displaySpeedBps = when {
        isMuxing || isPausing -> 0L
        isNetworkDownloading && telemetry != null && telemetry.isNetworkActive -> telemetry.networkSpeedBps
        else -> item.speedBytesPerSec
    }

    val muxStageLabel = remember(item.status, telemetry?.stage, telemetry?.detailText, item.errorMessage) {
        telemetry?.detailText?.takeIf { it.isNotBlank() }
            ?: telemetry?.stage?.label
            ?: item.errorMessage.takeIf { it.isNotBlank() }
            ?: "Merging"
    }

    val pct: Int? = when {
        isFinished -> 100
        isMuxing -> telemetry?.percent?.coerceIn(0, 99)
            ?: if (displayTotalBytes > 0L && displayDownloadedBytes > 0L) {
                ((displayDownloadedBytes * 100L) / displayTotalBytes).toInt().coerceIn(0, 99)
            } else {
                null
            }
        isNetworkDownloading -> telemetry?.percent?.coerceIn(0, 99)
            ?: if (displayTotalBytes > 0L) {
                ((displayDownloadedBytes * 100L) / displayTotalBytes).toInt().coerceIn(0, 99)
            } else {
                null
            }
        displayTotalBytes > 0L -> ((displayDownloadedBytes * 100L) / displayTotalBytes).toInt().coerceIn(0, 99)
        else -> 0
    }

    val barColor = when {
        isFinished -> p.textPrimary
        isError -> p.danger
        isDownloading -> p.accent
        else -> p.textSecondary
    }

    val totStr = when {
        displayTotalBytes > 0L -> formatBytes(displayTotalBytes)
        item.isHls -> "Stream"
        else -> "Unknown"
    }
    val sizeProgressStr = if (displayTotalBytes > 0L && pct != null) {
        "${formatBytes(displayDownloadedBytes)} / $totStr ($pct%)"
    } else if (displayTotalBytes > 0L) {
        "${formatBytes(displayDownloadedBytes)} / $totStr"
    } else {
        "${formatBytes(displayDownloadedBytes)} / $totStr"
    }

    val muxMeta = buildString {
        append(muxStageLabel)
        if (pct != null) {
            append(" • $pct%")
        }
        if (displayTotalBytes > 0L && displayDownloadedBytes > 0L) {
            append(" • ${formatBytes(displayDownloadedBytes)} / ${formatBytes(displayTotalBytes)}")
        } else if (displayDownloadedBytes > 0L) {
            append(" • ${formatBytes(displayDownloadedBytes)}")
        }
        val stageElapsed = telemetry?.stageElapsedMs ?: 0L
        val totalElapsed = telemetry?.totalElapsedMs ?: 0L
        if (stageElapsed > 0L) {
            append(" • ${DownloadTimerStore.formatCompactDuration(stageElapsed)} elapsed")
        }
        if (telemetry != null) {
            val etaMs = telemetry.etaMs
            if (etaMs != null && etaMs > 0L) {
                append(" • ${DownloadTimerStore.formatCompactDuration(etaMs)} left")
            } else if (telemetry.stage != TransferStage.PAUSING) {
                append(" • Estimating remaining time...")
            }
        }
        if (totalElapsed > stageElapsed + 1_000L) {
            append(" • ${DownloadTimerStore.formatCompactDuration(totalElapsed)} total")
        }
    }

    val downloadingElapsedSuffix = telemetry?.totalElapsedMs
        ?.takeIf { it > 0L }
        ?.let { " • ${DownloadTimerStore.formatCompactDuration(it)}" }
        .orEmpty()
    val finishedElapsedSuffix = finishedElapsedMs
        .takeIf { it > 0L }
        ?.let { " • ${DownloadTimerStore.formatCompactDuration(it)}" }
        .orEmpty()

    val leftMeta = if (isPausing) {
        "$sizeProgressStr • Pausing..."
    } else if (settings.downloadPageStyle == DownloadPageStyle.COMPACT) {
        when (item.status) {
            DownloadStatus.FINISHED -> "${formatBytes(item.totalBytes.coerceAtLeast(item.downloadedBytes))} • Finished$finishedElapsedSuffix"
            DownloadStatus.DOWNLOADING -> "$sizeProgressStr • ${formatSpeed(displaySpeedBps)} • ${formatEta(displayDownloadedBytes, displayTotalBytes, displaySpeedBps)}$downloadingElapsedSuffix"
            DownloadStatus.MUXING -> muxMeta
            DownloadStatus.QUEUED -> "$sizeProgressStr • Queued"
            DownloadStatus.ERROR -> item.errorMessage.ifBlank { "Error • Tap menu to Refresh link" }
            DownloadStatus.PAUSED -> if (item.errorMessage.isNotBlank()) item.errorMessage else "$sizeProgressStr • Paused"
        }
    } else {
        when (item.status) {
            DownloadStatus.FINISHED -> "${formatBytes(item.totalBytes.coerceAtLeast(item.downloadedBytes))} • Finished$finishedElapsedSuffix"
            DownloadStatus.DOWNLOADING -> "$sizeProgressStr • ${formatSpeed(displaySpeedBps)} • ${formatEta(displayDownloadedBytes, displayTotalBytes, displaySpeedBps)}$downloadingElapsedSuffix"
            DownloadStatus.MUXING -> muxMeta
            DownloadStatus.QUEUED -> "$sizeProgressStr • Queued"
            DownloadStatus.ERROR -> item.errorMessage.ifBlank { "Failed • Tap Refresh link" }
            DownloadStatus.PAUSED -> if (item.errorMessage.isNotBlank()) item.errorMessage else "$sizeProgressStr • Paused"
        }
    }

    val isFfmpegProto = remember(item.url) { FfmpegMediaEngine.isFfmpegProtocolUrl(item.url) }
    val fileCategory = remember(item.fileName, item.isHls, item.mimeType, item.outputContainer) {
        resolveTransferFileCategory(item)
    }
    val fileTypeIcon = remember(fileCategory) { fileCategoryIcon(fileCategory) }

    BentoCard(
        shape = RoundedCornerShape(16.dp),
        backgroundColor = if (isSelected) p.accentSoft else null,
        borderColor = when {
            isSelected -> p.accent
            isError -> p.dangerBorder
            else -> p.borderSubtle
        },
        onClick = onCardClick,
        onLongClick = onLongClick,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_card_${item.id}")
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (isSelectionMode) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isSelected) p.accent else p.surface2)
                            .border(
                                width = 1.5.dp,
                                color = if (isSelected) p.accent else p.borderStrong,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .testTag("transfer_select_badge_${item.id}"),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Selected",
                                tint = p.accentFg,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                } else if (settings.showFileIcons) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isDownloading) p.accentSoft else p.surface2)
                            .border(
                                1.dp,
                                if (isDownloading) p.accent else if (isError) p.danger else p.borderSubtle,
                                RoundedCornerShape(10.dp)
                            )
                            .testTag("transfer_file_icon_${item.id}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = fileTypeIcon,
                            contentDescription = "$fileCategory file (${item.status.name})",
                            tint = if (isDownloading) p.accent else if (isError) p.danger else p.textPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = item.fileName,
                        color = p.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = settings.nameLines.maxLines,
                        overflow = TextOverflow.Ellipsis
                    )
                    val hasPriority = item.queuePriority > 0 && !isFinished
                    val hasSpeedCap = item.perItemSpeedLimitBytesPerSec > 0L && !isFinished
                    val hasCustomFmt = item.outputContainer.isNotBlank()
                    if (hasPriority || hasSpeedCap || hasCustomFmt || isFfmpegProto) {
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (hasPriority) {
                                Text(
                                    text = "P+${item.queuePriority}",
                                    style = UdmMonoTextStyle,
                                    color = p.accent,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            if (hasSpeedCap) {
                                Text(
                                    text = "Cap ${DownloadHelpers.formatSpeedCapLabel(item.perItemSpeedLimitBytesPerSec)}",
                                    style = UdmMonoTextStyle,
                                    color = p.textSecondary,
                                    fontSize = 9.5.sp
                                )
                            }
                            if (hasCustomFmt) {
                                Text(
                                    text = item.outputContainer.uppercase(),
                                    style = UdmMonoTextStyle,
                                    color = p.textSecondary,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            if (isFfmpegProto) {
                                Text(
                                    text = "FFMPEG",
                                    style = UdmMonoTextStyle,
                                    color = p.accent,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                if (!isSelectionMode) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (!isFinished) {
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .size(30.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(p.surface2)
                                    .clickable { onTogglePauseResume() }
                                    .testTag("toggle_transfer_${item.id}"),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isDownloading) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (isDownloading) "Pause" else "Resume",
                                    tint = if (isDownloading) p.accent else p.textPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onOpenMenu() }
                                .testTag("menu_transfer_${item.id}"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = "More options",
                                tint = p.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            HatchedProgressBar(progress = (pct ?: 0) / 100f, fillColor = barColor)
            Spacer(Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = leftMeta,
                    style = UdmMonoTextStyle,
                    color = if (isError) p.danger else p.textSecondary,
                    fontSize = 11.sp,
                    maxLines = if (isMuxing) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (item.status != DownloadStatus.DOWNLOADING) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (pct != null) "$pct%" else "…",
                        style = UdmMonoTextStyle,
                        color = when {
                            isFinished -> p.textPrimary
                            isError -> p.danger
                            isMuxing -> p.accent
                            else -> p.textSecondary
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

internal fun openCompletedItem(context: Context, viewModel: UdmViewModel, item: DownloadEntity) {
    if (item.status != DownloadStatus.FINISHED) {
        viewModel.showToast("Download not finished yet")
        return
    }
    val intent = viewModel.downloadEngine.openFileIntent(item)
    if (intent != null) {
        runCatching { context.startActivity(intent) }.onFailure {
            viewModel.showToast("No app found to open ${item.fileName}")
        }
    } else {
        viewModel.showToast("File unavailable on disk")
    }
}

fun copyToClipboard(context: Context, text: String, isSensitive: Boolean = false) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = ClipData.newPlainText("UDM", text).apply {
        if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
    }
    cm?.setPrimaryClip(clip)
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> "%.2f GB".format(gb)
        mb >= 1.0 -> "%.1f MB".format(mb)
        kb >= 1.0 -> "%.0f KB".format(kb)
        else -> "$bytes B"
    }
}

fun formatSpeed(bytesPerSec: Long): String =
    DownloadProgressTracker.formatSpeed(bytesPerSec)

private fun formatEta(downloadedBytes: Long, totalBytes: Long, speedBytesPerSec: Long): String {
    if (speedBytesPerSec <= 0L || totalBytes <= 0L) return "Calculating"
    val rem = (totalBytes - downloadedBytes).coerceAtLeast(0L)
    val sec = (rem / speedBytesPerSec).coerceAtLeast(1L)
    val m = sec / 60L
    val s = sec % 60L
    return if (m > 0L) "${m}m ${s}s" else "${s}s"
}

internal fun resolveTransferFileCategory(item: DownloadEntity): String {
    val container = FfmpegMediaEngine.normalizeOutputContainer(item.outputContainer)
    if (container in AUDIO_CONTAINERS) return "Audio"
    if (container in VIDEO_CONTAINERS) return "Video"

    val byName = DownloadHelpers.resolveCategoryForFile(item.fileName, item.isHls)
    if (byName != "Others") return byName

    val mime = item.mimeType.trim().lowercase()
    return when {
        mime.startsWith("video/") -> "Video"
        mime.startsWith("audio/") -> "Audio"
        mime.startsWith("image/") -> "Images"
        mime == "application/vnd.android.package-archive" -> "Apps"
        mime.contains("zip") || mime.contains("rar") || mime.contains("7z") || mime.contains("tar") || mime.contains("gzip") -> "Compressed"
        mime == "application/pdf" || mime.startsWith("text/") || mime.contains("document") || mime.contains("spreadsheet") -> "Documents"
        else -> "Others"
    }
}

internal fun fileCategoryIcon(category: String): ImageVector = when (category) {
    "Video" -> Icons.Rounded.Movie
    "Audio" -> Icons.Rounded.MusicNote
    "Images" -> Icons.Rounded.Image
    "Documents" -> Icons.Rounded.Description
    "Compressed" -> Icons.Rounded.FolderZip
    "Apps" -> Icons.Rounded.Android
    else -> Icons.AutoMirrored.Rounded.InsertDriveFile
}

private val AUDIO_CONTAINERS = hashSetOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
private val VIDEO_CONTAINERS = hashSetOf("mp4", "mkv", "mov", "webm", "ts", "flv", "avi", "m4v")
