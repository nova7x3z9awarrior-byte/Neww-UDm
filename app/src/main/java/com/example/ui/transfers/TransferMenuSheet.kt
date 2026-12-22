package com.example.ui.transfers

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.ui.theme.LocalUdmPalette

@Composable
internal fun TransferMenuRightSheet(
    item: DownloadEntity?,
    onDismiss: () -> Unit,
    onOpen: (DownloadEntity) -> Unit,
    onShare: (DownloadEntity) -> Unit,
    onOpenFolder: (DownloadEntity) -> Unit,
    onRefreshLink: (DownloadEntity) -> Unit,
    onRedownload: (DownloadEntity) -> Unit,
    onRedownloadOptions: (DownloadEntity) -> Unit,
    onCopyLink: (DownloadEntity) -> Unit,
    onRename: (DownloadEntity) -> Unit,
    onFileOps: (DownloadEntity) -> Unit,
    onProperties: (DownloadEntity) -> Unit,
    onMoveToTop: (DownloadEntity) -> Unit,
    onMoveUp: (DownloadEntity) -> Unit,
    onMoveDown: (DownloadEntity) -> Unit,
    onSpeedCap: (DownloadEntity) -> Unit,
    onOutputContainer: (DownloadEntity) -> Unit,
    onRemove: (DownloadEntity) -> Unit,
    onDeleteAndRemove: (DownloadEntity) -> Unit
) {
    val p = LocalUdmPalette.current
    var dragAccum by remember { mutableFloatStateOf(0f) }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(visible = item != null, enter = fadeIn(), exit = fadeOut()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.62f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onDismiss() }
            )
        }

        AnimatedVisibility(
            visible = item != null,
            enter = fadeIn() + slideInHorizontally(initialOffsetX = { it / 2 }),
            exit = fadeOut() + slideOutHorizontally(targetOffsetX = { it / 2 }),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 16.dp, top = 16.dp, bottom = 16.dp)
        ) {
            item?.let { target ->
                val sheetShape = RoundedCornerShape(16.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth(0.76f)
                        .wrapContentHeight()
                        .heightIn(max = 580.dp)
                        .clip(sheetShape)
                        .background(p.surface2, sheetShape)
                        .border(1.dp, p.borderStrong, sheetShape)
                        .pointerInput(Unit) {
                            detectHorizontalDragGestures(
                                onDragStart = { dragAccum = 0f },
                                onHorizontalDrag = { _, dragAmount ->
                                    dragAccum += dragAmount
                                    if (dragAccum > 80f) {
                                        dragAccum = 0f
                                        onDismiss()
                                    }
                                }
                            )
                        }
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 10.dp)
                        .testTag("transfer_right_sheet")
                ) {
                    MenuActionRow("Open") { onOpen(target) }
                    MenuActionRow("Share") { onShare(target) }
                    MenuActionRow("Open folder") { onOpenFolder(target) }
                    if (target.status != DownloadStatus.FINISHED && target.pageUrl.isNotBlank()) {
                        MenuActionRow(
                            label = "Refresh link",
                            textColor = p.accent,
                            testTag = "menu_action_refresh_link"
                        ) { onRefreshLink(target) }
                    }
                    MenuActionRow("Redownload") { onRedownload(target) }
                    MenuActionRow("Redownload with additional options") { onRedownloadOptions(target) }
                    MenuActionRow("Copy download link") { onCopyLink(target) }
                    MenuActionRow("Rename", testTag = "menu_action_rename") { onRename(target) }
                    MenuActionRow("Copy/Move/Rename file(s)") { onFileOps(target) }
                    if (target.status != DownloadStatus.FINISHED) {
                        MenuActionRow("Move to top of queue") { onMoveToTop(target) }
                        MenuActionRow("Move up in queue") { onMoveUp(target) }
                        MenuActionRow("Move down in queue") { onMoveDown(target) }
                        MenuActionRow("Per-item speed limit") { onSpeedCap(target) }
                        MenuActionRow("Output format (FFmpeg)") { onOutputContainer(target) }
                    }
                    MenuActionRow("Properties") { onProperties(target) }
                    MenuActionRow("Remove", textColor = p.danger) { onRemove(target) }
                    MenuActionRow("Delete file & remove", textColor = p.danger) { onDeleteAndRemove(target) }
                }
            }
        }
    }
}

@Composable
private fun MenuActionRow(
    label: String,
    textColor: Color? = null,
    testTag: String? = null,
    onClick: () -> Unit
) {
    val p = LocalUdmPalette.current
    Text(
        text = label,
        color = textColor ?: p.textPrimary,
        fontSize = 15.sp,
        fontWeight = FontWeight.Normal,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clickable { onClick() }
            .padding(horizontal = 22.dp, vertical = 14.dp)
    )
}
