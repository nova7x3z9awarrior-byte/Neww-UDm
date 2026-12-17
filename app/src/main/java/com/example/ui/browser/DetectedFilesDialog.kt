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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
    initialCategoryOverride: String? = null,
    onDismiss: () -> Unit,
    onPreview: (DetectedMediaItem) -> Unit,
    onDownload: (DetectedMediaItem) -> Unit
) {
    val p = LocalUdmPalette.current
    var selectedCategory by remember(initialCategoryOverride, settings.defaultFilesCategory) {
        mutableStateOf(initialCategoryOverride ?: settings.defaultFilesCategory)
    }
    var hideSmallFiles by remember(settings.hideSmallFilesInFindVideos) {
        mutableStateOf(settings.hideSmallFilesInFindVideos)
    }

    val minVideoAudioBytes = settings.minVideoFileSizeBytes
    val minImageBytes = 50L * 1024L

    fun passesSizeFilter(item: DetectedMediaItem): Boolean {
        if (!hideSmallFiles) return true
        // Never hide HLS/DASH manifests with unknown size since playlists are stream indexes
        if ((item.isHls || item.isDash) && item.sizeBytes <= 0L) return true
        if (item.sizeBytes <= 0L) return true
        return when (item.category) {
            MediaCategory.VIDEO, MediaCategory.AUDIO -> item.sizeBytes >= minVideoAudioBytes
            MediaCategory.IMAGE -> item.sizeBytes >= minImageBytes
            MediaCategory.OTHER -> item.sizeBytes >= minImageBytes
        }
    }

    val sizeFiltered = remember(detectedItems, hideSmallFiles, minVideoAudioBytes) {
        com.example.browser.MediaExtractorEngine.sortDetectedMedia(
            detectedItems.filter(::passesSizeFilter)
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

    val counts = remember(sizeFiltered) {
        mapOf(
            "All" to sizeFiltered.size,
            "Video" to sizeFiltered.count { it.category == MediaCategory.VIDEO },
            "Image" to sizeFiltered.count { it.category == MediaCategory.IMAGE },
            "Audio" to sizeFiltered.count { it.category == MediaCategory.AUDIO }
        )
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
            listOf("All", "Video", "Image", "Audio").forEach { cat ->
                val active = selectedCategory == cat
                val count = counts[cat] ?: 0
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
                items(visibleItems, key = { it.id }) { item ->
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
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.name,
                                    color = p.textPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val sizeStr = if (item.sizeBytes > 0L) formatBytes(item.sizeBytes) else if (item.isHls) "Stream" else "Unknown size"
                                val resPart = if (item.resolution.isNotBlank()) " • ${item.resolution}" else ""
                                Text(
                                    text = "${item.format}$resPart • $sizeStr",
                                    style = UdmMonoTextStyle,
                                    color = p.textSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (item.category == MediaCategory.VIDEO || item.category == MediaCategory.AUDIO) {
                                Box(
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .size(34.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(p.surface2)
                                        .border(1.dp, p.borderStrong, RoundedCornerShape(10.dp))
                                        .clickable { onPreview(item) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.PlayArrow,
                                        contentDescription = "Preview stream",
                                        tint = p.textPrimary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            Button(
                                onClick = { onDownload(item) },
                                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .height(34.dp)
                            ) {
                                Text(
                                    text = if (isRefreshLinkMode) "Use Link" else "Download",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
