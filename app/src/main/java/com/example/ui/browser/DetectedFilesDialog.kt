package com.example.ui.browser

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.browser.DetectedMediaItem
import com.example.browser.MediaCategory
import com.example.browser.MediaMetadataResolver
import com.example.data.preferences.UdmSettings
import com.example.ui.components.BentoCard
import com.example.ui.components.dotMatrixBackground
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import com.example.ui.transfers.UdmDialogShell
import com.example.ui.transfers.formatBytes

@Composable
fun DetectedFilesDialog(
    detectedItems: List<DetectedMediaItem>,
    settings: UdmSettings,
    isRefreshLinkMode: Boolean,
    isRefreshInProgress: Boolean = false,
    currentPageUrl: String = "",
    initialCategoryOverride: String? = null,
    onDismiss: () -> Unit,
    onDownload: (DetectedMediaItem) -> Unit
) {
    val p = LocalUdmPalette.current
    var selectedCategory by remember(initialCategoryOverride, isRefreshLinkMode, settings.defaultFilesCategory) {
        mutableStateOf(
            initialCategoryOverride
                ?: if (isRefreshLinkMode) "All" else settings.defaultFilesCategory
        )
    }
    var hideSmallFiles by remember(settings.hideSmallFilesInFindVideos) {
        mutableStateOf(settings.hideSmallFilesInFindVideos)
    }

    val minVideoAudioBytes = settings.minVideoFileSizeBytes
    val minImageBytes = 50L * 1024L

    fun passesSizeFilter(item: DetectedMediaItem): Boolean {
        if (!hideSmallFiles) return true
        // Never hide HLS/DASH manifests or direct Video/Audio streams with unknown size
        if ((item.isHls || item.isDash) && item.sizeBytes <= 0L) return true
        return when (item.category) {
            MediaCategory.VIDEO, MediaCategory.AUDIO -> item.sizeBytes <= 0L || item.sizeBytes >= minVideoAudioBytes
            MediaCategory.IMAGE -> item.sizeBytes >= minImageBytes
            MediaCategory.OTHER -> item.sizeBytes <= 0L || item.sizeBytes >= minImageBytes
        }
    }

    val currentPageKey = remember(currentPageUrl) {
        com.example.browser.MediaExtractorEngine.normalizePageKey(currentPageUrl)
    }

    val sizeFiltered = remember(detectedItems, currentPageKey, hideSmallFiles, minVideoAudioBytes) {
        com.example.browser.MediaExtractorEngine.sortDetectedMedia(
            detectedItems.filter { item ->
                val matchesPage = currentPageKey.isBlank() ||
                    item.pageUrl.isBlank() ||
                    com.example.browser.MediaExtractorEngine.normalizePageKey(item.pageUrl) == currentPageKey
                matchesPage && passesSizeFilter(item)
            }
        )
    }

    val visibleItems = remember(sizeFiltered, selectedCategory) {
        when (selectedCategory) {
            "All" -> sizeFiltered
            "Video" -> sizeFiltered.filter { it.category == MediaCategory.VIDEO }
            "Image" -> sizeFiltered.filter { it.category == MediaCategory.IMAGE }
            "Audio" -> sizeFiltered.filter { it.category == MediaCategory.AUDIO }
            else -> sizeFiltered
        }
    }

    val (videoCount, imageCount, audioCount) = remember(sizeFiltered) {
        var v = 0
        var im = 0
        var a = 0
        for (it in sizeFiltered) {
            when (it.category) {
                MediaCategory.VIDEO -> v++
                MediaCategory.IMAGE -> im++
                MediaCategory.AUDIO -> a++
                MediaCategory.OTHER -> Unit
            }
        }
        Triple(v, im, a)
    }

    UdmDialogShell(
        title = if (isRefreshLinkMode) "Select Fresh Link" else "Files",
        subtitle = "${visibleItems.size} found on this page",
        icon = Icons.Rounded.Download,
        onDismiss = onDismiss
    ) {
        // Category pills
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CATEGORY_PILLS.forEach { cat ->
                val active = selectedCategory == cat
                val count = when (cat) {
                    "All" -> sizeFiltered.size
                    "Video" -> videoCount
                    "Image" -> imageCount
                    "Audio" -> audioCount
                    else -> 0
                }
                Row(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .background(if (active) p.accentSoft else p.surface)
                        .border(1.dp, if (active) p.accent else p.borderSubtle, CircleShape)
                        .clickable { selectedCategory = cat }
                        .padding(horizontal = 14.dp, vertical = 7.dp)
                        .testTag("files_cat_${cat.lowercase()}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = cat,
                        color = if (active) p.textPrimary else p.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (cat == "All" || cat == "Video" || count > 0) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (active) p.accent else p.surface2)
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = count.toString(),
                                color = if (active) p.accentFg else p.textSecondary,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        // Hide small files chip
        Row(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .background(if (hideSmallFiles) p.accentSoft else p.surface)
                .border(1.dp, if (hideSmallFiles) p.accent else p.borderSubtle, CircleShape)
                .clickable { hideSmallFiles = !hideSmallFiles }
                .padding(horizontal = 14.dp, vertical = 7.dp)
                .testTag("toggle_hide_small_files"),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Hide small files (< ${settings.minVideoFileSizeLabel})",
                color = if (hideSmallFiles) p.textPrimary else p.textSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        if (isRefreshLinkMode && isRefreshInProgress) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(p.accentSoft)
                    .border(1.dp, p.accent, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircularProgressIndicator(
                    color = p.accent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Verifying refreshed link...",
                    color = p.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        if (visibleItems.isEmpty()) {
            BentoCard(
                shape = RoundedCornerShape(18.dp),
                backgroundColor = p.input,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dotMatrixBackground(p.borderSubtle)
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(p.surface2),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("No files detected yet", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Open a webpage or play a video to detect downloadable streams.",
                        color = p.textSecondary,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(visibleItems, key = { it.id }, contentType = { it.category }) { item ->
                    DetectedMediaItemRow(
                        item = item,
                        isRefreshLinkMode = isRefreshLinkMode,
                        isRefreshInProgress = isRefreshInProgress,
                        onDownload = onDownload
                    )
                }
            }
        }
    }
}

@Composable
private fun DetectedMediaItemRow(
    item: DetectedMediaItem,
    isRefreshLinkMode: Boolean,
    isRefreshInProgress: Boolean,
    onDownload: (DetectedMediaItem) -> Unit
) {
    val p = LocalUdmPalette.current
    val qualityLabel = remember(item.id, item.resolution, item.url, item.name, item.bandwidth, item.isLive, item.format) {
        MediaMetadataResolver.resolveDisplayQualityLabel(item)
    }
    val isHighQuality = remember(qualityLabel) {
        qualityLabel == "8K" || qualityLabel == "4K" ||
            qualityLabel == "1440p" || qualityLabel == "1080p" ||
            qualityLabel == "720p" || qualityLabel == "HD" ||
            qualityLabel == "LIVE" || qualityLabel == "Lossless"
    }
    val sizeStr = remember(item.sizeBytes, item.isHls, item.isDash) {
        when {
            item.sizeBytes > 0L -> formatBytes(item.sizeBytes)
            item.isHls || item.isDash -> "Stream"
            else -> "Detecting size..."
        }
    }
    BentoCard(
        shape = RoundedCornerShape(16.dp),
        backgroundColor = p.input,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = item.name,
                    color = p.textPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (qualityLabel.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (isHighQuality) p.accentSoft else p.surface2)
                                .border(
                                    1.dp,
                                    if (isHighQuality) p.accent.copy(alpha = 0.55f) else p.borderSubtle,
                                    RoundedCornerShape(6.dp)
                                )
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                                .testTag("detected_quality_${item.id}")
                        ) {
                            Text(
                                text = qualityLabel,
                                style = UdmMonoTextStyle,
                                color = if (isHighQuality) p.accent else p.textPrimary,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    }
                    val activePart = if (item.isActiveStream) "Playing • " else ""
                    Text(
                        text = "$activePart${item.format} • $sizeStr",
                        style = UdmMonoTextStyle,
                        color = if (item.isActiveStream) p.accent else if (item.sizeBytes > 0L) p.textPrimary else p.textSecondary,
                        fontSize = 11.sp,
                        fontWeight = if (item.sizeBytes > 0L) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Button(
                onClick = { onDownload(item) },
                enabled = !(isRefreshLinkMode && isRefreshInProgress),
                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                shape = RoundedCornerShape(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .height(34.dp)
            ) {
                Text(
                    text = when {
                        isRefreshLinkMode && isRefreshInProgress -> "Verifying..."
                        isRefreshLinkMode -> "Use Link"
                        else -> "Download"
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

private val CATEGORY_PILLS = listOf("All", "Video", "Image", "Audio")


