package com.example.ui.browser

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle

internal fun isDownloadableHttpUrl(url: String?): Boolean {
    val clean = url?.trim().orEmpty()
    return clean.startsWith("http://", ignoreCase = true) ||
        clean.startsWith("https://", ignoreCase = true)
}

data class BrowserLongPressTarget(
    val linkUrl: String? = null,
    val imageUrl: String? = null,
    val videoUrl: String? = null,
    val posterUrl: String? = null,
    val title: String? = null,
    val hasBlobVideo: Boolean = false
) {
    val primaryUrl: String
        get() = linkUrl?.takeIf(::isDownloadableHttpUrl)
            ?: videoUrl?.takeIf(::isDownloadableHttpUrl)
            ?: imageUrl?.takeIf(::isDownloadableHttpUrl)
            ?: posterUrl?.takeIf(::isDownloadableHttpUrl)
            ?: ""
    val hasLink: Boolean get() = isDownloadableHttpUrl(linkUrl)
    val hasImage: Boolean get() = isDownloadableHttpUrl(imageUrl)
    val hasDownloadableVideo: Boolean get() = isDownloadableHttpUrl(videoUrl)
    val hasVideo: Boolean get() = hasDownloadableVideo || hasBlobVideo
    val hasAnyTarget: Boolean get() = hasLink || hasImage || hasVideo
}

@Composable
fun BrowserLinkContextSheet(
    target: BrowserLongPressTarget,
    onDismiss: () -> Unit,
    onOpenInNewTab: (String) -> Unit,
    onOpenInBackgroundTab: (String) -> Unit,
    onCopyLink: (String) -> Unit,
    onDownloadLink: (String) -> Unit,
    onShareLink: (String) -> Unit
) {
    val p = LocalUdmPalette.current
    val primaryUrl = target.primaryUrl
    val hostLabel = runCatching {
        Uri.parse(primaryUrl).host?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    }.getOrNull()
    val headerBadgeText = when {
        target.hasVideo && target.hasLink -> "VIDEO & LINK"
        target.hasVideo -> "VIDEO OPTIONS"
        target.hasLink && target.hasImage -> "LINK & IMAGE"
        target.hasImage -> "IMAGE OPTIONS"
        else -> "LINK OPTIONS"
    }
    val headerIcon = when {
        target.hasVideo -> Icons.Rounded.Videocam
        !target.hasLink && target.hasImage -> Icons.Rounded.Image
        else -> Icons.Rounded.Link
    }
    val outerInteraction = remember { MutableInteractionSource() }
    val innerInteraction = remember { MutableInteractionSource() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f))
                .clickable(
                    interactionSource = outerInteraction,
                    indication = null,
                    onClick = onDismiss
                )
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            BentoCard(
                shape = RoundedCornerShape(24.dp),
                backgroundColor = p.surface,
                borderColor = p.borderStrong,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 360.dp)
                    .heightIn(max = 560.dp)
                    .clickable(
                        interactionSource = innerInteraction,
                        indication = null,
                        onClick = {}
                    )
                    .testTag("browser_context_menu_sheet")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(p.accentSoft)
                                .border(1.dp, p.accent.copy(alpha = 0.45f), RoundedCornerShape(11.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = headerIcon,
                                contentDescription = headerBadgeText,
                                tint = p.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = if (hostLabel != null) "$headerBadgeText · $hostLabel" else headerBadgeText,
                                color = p.accent,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 1.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = primaryUrl.ifBlank {
                                    target.title?.takeIf { it.isNotBlank() } ?: "Streaming / Blob Video"
                                },
                                style = UdmMonoTextStyle,
                                color = p.textPrimary,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    HairlineDivider()

                    if (target.hasLink) {
                        val link = target.linkUrl.orEmpty()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.Add,
                            label = "Open in new tab",
                            accented = true,
                            testTag = "context_open_new_tab",
                            onClick = {
                                onDismiss()
                                onOpenInNewTab(link)
                            }
                        )
                        HairlineDivider()
                        ContextMenuActionRow(
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            label = "Open in background tab",
                            testTag = "context_open_background_tab",
                            onClick = {
                                onDismiss()
                                onOpenInBackgroundTab(link)
                            }
                        )
                        HairlineDivider()
                    }

                    if (target.hasDownloadableVideo) {
                        val vid = target.videoUrl.orEmpty()
                        if (!target.hasLink) {
                            ContextMenuActionRow(
                                icon = Icons.Rounded.PlayArrow,
                                label = "Open in new tab",
                                accented = true,
                                testTag = "context_open_video_new_tab",
                                onClick = {
                                    onDismiss()
                                    onOpenInNewTab(vid)
                                }
                            )
                            HairlineDivider()
                            ContextMenuActionRow(
                                icon = Icons.AutoMirrored.Rounded.OpenInNew,
                                label = "Open in background tab",
                                testTag = "context_open_video_background_tab",
                                onClick = {
                                    onDismiss()
                                    onOpenInBackgroundTab(vid)
                                }
                            )
                            HairlineDivider()
                        }
                        ContextMenuActionRow(
                            icon = Icons.Rounded.Download,
                            label = "Download video",
                            accented = true,
                            testTag = "context_download_video",
                            onClick = {
                                onDismiss()
                                onDownloadLink(vid)
                            }
                        )
                        HairlineDivider()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.ContentCopy,
                            label = "Copy video link",
                            testTag = "context_copy_video_link",
                            onClick = {
                                onDismiss()
                                onCopyLink(vid)
                            }
                        )
                        HairlineDivider()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.Share,
                            label = "Share video link",
                            testTag = "context_share_video",
                            onClick = {
                                onDismiss()
                                onShareLink(vid)
                            }
                        )
                        if (target.hasLink || target.hasImage) {
                            HairlineDivider()
                        }
                    } else if (target.hasBlobVideo) {
                        Text(
                            text = "This player uses a temporary blob stream. Use the detected media badge in the toolbar to download the underlying stream.",
                            color = p.textSecondary,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp)
                        )
                        val poster = target.posterUrl
                        if (isDownloadableHttpUrl(poster) && poster != null) {
                            HairlineDivider()
                            ContextMenuActionRow(
                                icon = Icons.Rounded.Download,
                                label = "Download video poster",
                                testTag = "context_download_poster",
                                onClick = {
                                    onDismiss()
                                    onDownloadLink(poster)
                                }
                            )
                        }
                        if (target.hasLink || target.hasImage) {
                            HairlineDivider()
                        }
                    }

                    if (target.hasLink) {
                        val link = target.linkUrl.orEmpty()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.ContentCopy,
                            label = "Copy link",
                            testTag = "context_copy_link",
                            onClick = {
                                onDismiss()
                                onCopyLink(link)
                            }
                        )
                        HairlineDivider()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.Download,
                            label = "Download link",
                            accented = !target.hasDownloadableVideo,
                            testTag = "context_download_link",
                            onClick = {
                                onDismiss()
                                onDownloadLink(link)
                            }
                        )
                        HairlineDivider()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.Share,
                            label = "Share link",
                            testTag = "context_share_link",
                            onClick = {
                                onDismiss()
                                onShareLink(link)
                            }
                        )

                        if (target.hasImage) {
                            val img = target.imageUrl.orEmpty()
                            if (isDownloadableHttpUrl(img)) {
                                HairlineDivider()
                                ContextMenuActionRow(
                                    icon = Icons.Rounded.Image,
                                    label = "Open image in new tab",
                                    testTag = "context_open_image_new_tab",
                                    onClick = {
                                        onDismiss()
                                        onOpenInNewTab(img)
                                    }
                                )
                                HairlineDivider()
                                ContextMenuActionRow(
                                    icon = Icons.AutoMirrored.Rounded.OpenInNew,
                                    label = "Open image in background tab",
                                    testTag = "context_open_image_background_tab",
                                    onClick = {
                                        onDismiss()
                                        onOpenInBackgroundTab(img)
                                    }
                                )
                                HairlineDivider()
                                ContextMenuActionRow(
                                    icon = Icons.Rounded.ContentCopy,
                                    label = "Copy image link",
                                    testTag = "context_copy_image_link",
                                    onClick = {
                                        onDismiss()
                                        onCopyLink(img)
                                    }
                                )
                                HairlineDivider()
                                ContextMenuActionRow(
                                    icon = Icons.Rounded.Download,
                                    label = "Download image",
                                    testTag = "context_download_image",
                                    onClick = {
                                        onDismiss()
                                        onDownloadLink(img)
                                    }
                                )
                                HairlineDivider()
                                ContextMenuActionRow(
                                    icon = Icons.Rounded.Share,
                                    label = "Share image",
                                    testTag = "context_share_image",
                                    onClick = {
                                        onDismiss()
                                        onShareLink(img)
                                    }
                                )
                            }
                        }
                    } else if (target.hasImage) {
                        val img = target.imageUrl.orEmpty()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.Image,
                            label = "Open image in new tab",
                            accented = !target.hasDownloadableVideo,
                            testTag = "context_open_image_new_tab",
                            onClick = {
                                onDismiss()
                                onOpenInNewTab(img)
                            }
                        )
                        HairlineDivider()
                        ContextMenuActionRow(
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            label = "Open image in background tab",
                            testTag = "context_open_image_background_tab",
                            onClick = {
                                onDismiss()
                                onOpenInBackgroundTab(img)
                            }
                        )
                        HairlineDivider()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.ContentCopy,
                            label = "Copy image link",
                            testTag = "context_copy_image_link",
                            onClick = {
                                onDismiss()
                                onCopyLink(img)
                            }
                        )
                        HairlineDivider()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.Download,
                            label = "Download image",
                            accented = !target.hasDownloadableVideo,
                            testTag = "context_download_image",
                            onClick = {
                                onDismiss()
                                onDownloadLink(img)
                            }
                        )
                        HairlineDivider()
                        ContextMenuActionRow(
                            icon = Icons.Rounded.Share,
                            label = "Share image",
                            testTag = "context_share_image",
                            onClick = {
                                onDismiss()
                                onShareLink(img)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextMenuActionRow(
    icon: ImageVector,
    label: String,
    testTag: String,
    accented: Boolean = false,
    onClick: () -> Unit
) {
    val p = LocalUdmPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (accented) p.accentSoft else p.surface2)
                .border(
                    1.dp,
                    if (accented) p.accent.copy(alpha = 0.45f) else p.borderSubtle,
                    RoundedCornerShape(10.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (accented) p.accent else p.textPrimary,
                modifier = Modifier.size(18.dp)
            )
        }
        Text(
            text = label,
            color = p.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = p.textSecondary,
            modifier = Modifier.size(18.dp)
        )
    }
}
