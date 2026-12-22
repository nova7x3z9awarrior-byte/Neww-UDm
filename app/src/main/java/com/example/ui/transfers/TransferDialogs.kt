package com.example.ui.transfers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.UdmSettings
import com.example.download.DownloadEngine
import com.example.download.DownloadHelpers
import com.example.download.FfmpegMediaEngine
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.UdmSwitch
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private val SPEED_CAP_OPTIONS = listOf(
    0L to "Unlimited (use global limit)",
    256L * 1024L to "256 KB/s",
    512L * 1024L to "512 KB/s",
    1024L * 1024L to "1 MB/s",
    2L * 1024L * 1024L to "2 MB/s",
    5L * 1024L * 1024L to "5 MB/s",
    10L * 1024L * 1024L to "10 MB/s"
)

private val OUTPUT_FORMAT_ROWS = listOf("auto", "mp4", "mkv", "mov", "webm", "ts", "m4a", "mp3").chunked(4)

@Composable
internal fun VaultUnlockDialog(
    viewModel: UdmViewModel,
    onDismiss: () -> Unit,
    onUnlocked: () -> Unit
) {
    val p = LocalUdmPalette.current
    var pinInput by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf("") }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = p.surface,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, p.borderStrong),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Unlock Hidden Vault", color = p.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { pinInput = it; pinError = "" },
                    label = { Text("Enter Vault PIN", fontSize = 12.sp) },
                    isError = pinError.isNotBlank(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = p.accent,
                        unfocusedBorderColor = p.borderSubtle,
                        focusedTextColor = p.textPrimary,
                        unfocusedTextColor = p.textPrimary
                    )
                )
                if (pinError.isNotBlank()) {
                    Text(pinError, color = p.danger, fontSize = 11.sp)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onDismiss,
                        colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) { Text("Cancel", fontSize = 12.sp) }
                    Button(
                        onClick = {
                            val waitMs = viewModel.getVaultPinLockoutRemainingMs()
                            if (waitMs > 0L) {
                                pinError = "Try again in ${(waitMs / 1000L).coerceAtLeast(1L)}s"
                            } else if (viewModel.verifyVaultPin(pinInput)) {
                                onUnlocked()
                            } else {
                                val nextWait = viewModel.getVaultPinLockoutRemainingMs()
                                pinError = if (nextWait > 0L) {
                                    "Locked for ${(nextWait / 1000L).coerceAtLeast(1L)}s"
                                } else "Incorrect PIN"
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) { Text("Unlock", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
}

@Composable
internal fun SpeedCapDialog(
    item: DownloadEntity,
    viewModel: UdmViewModel,
    onDismiss: () -> Unit
) {
    val p = LocalUdmPalette.current
    UdmDialogShell(
        title = "Per-item speed limit",
        subtitle = item.fileName,
        icon = Icons.Rounded.Tune,
        onDismiss = onDismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SPEED_CAP_OPTIONS.forEach { (bps, label) ->
                val active = item.perItemSpeedLimitBytesPerSec == bps
                BentoCard(
                    shape = RoundedCornerShape(12.dp),
                    backgroundColor = if (active) p.accentSoft else p.input,
                    borderColor = if (active) p.accent else p.borderSubtle,
                    onClick = {
                        viewModel.setDownloadSpeedLimit(item.id, bps)
                        onDismiss()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("speed_cap_opt_$bps")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            label,
                            color = if (active) p.accent else p.textPrimary,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                        )
                        if (active) Icon(Icons.Rounded.Check, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun OutputContainerDialog(
    item: DownloadEntity,
    viewModel: UdmViewModel,
    onDismiss: () -> Unit
) {
    val p = LocalUdmPalette.current
    val current = remember(item.outputContainer) {
        FfmpegMediaEngine.normalizeOutputContainer(item.outputContainer).ifBlank { "auto" }
    }
    UdmDialogShell(
        title = "Output format (FFmpeg)",
        subtitle = item.fileName,
        icon = Icons.Rounded.Tune,
        onDismiss = onDismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OUTPUT_FORMAT_ROWS.forEach { rowFmt ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    rowFmt.forEach { fmt ->
                        val active = current == fmt
                        BentoCard(
                            shape = RoundedCornerShape(10.dp),
                            backgroundColor = if (active) p.accentSoft else p.input,
                            borderColor = if (active) p.accent else p.borderSubtle,
                            onClick = {
                                viewModel.setDownloadOutputContainer(item.id, fmt)
                                onDismiss()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("item_container_opt_$fmt")
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    if (fmt == "auto") "Auto" else fmt.uppercase(),
                                    style = UdmMonoTextStyle,
                                    color = if (active) p.accent else p.textPrimary,
                                    fontSize = 11.sp,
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

@Composable
internal fun RenameFileDialog(
    item: DownloadEntity,
    viewModel: UdmViewModel,
    onDismiss: () -> Unit
) {
    val p = LocalUdmPalette.current
    var newName by remember(item.id) { mutableStateOf(item.fileName) }
    val trimmed = newName.trim()
    val isValid = trimmed.isNotBlank()

    UdmDialogShell(
        title = "Rename file",
        subtitle = item.fileName,
        icon = Icons.Rounded.Edit,
        onDismiss = onDismiss
    ) {
        OutlinedTextField(
            value = newName,
            onValueChange = { newName = it },
            label = { Text("New file name", fontSize = 12.sp) },
            singleLine = true,
            isError = !isValid,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("rename_file_input"),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = p.accent,
                unfocusedBorderColor = p.borderSubtle,
                focusedTextColor = p.textPrimary,
                unfocusedTextColor = p.textPrimary
            )
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
            ) {
                Text("Cancel", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            Button(
                onClick = {
                    if (isValid) {
                        if (trimmed != item.fileName) {
                            viewModel.downloadEngine.renameDownload(item.id, trimmed)
                            viewModel.showToast("File renamed")
                        }
                        onDismiss()
                    }
                },
                enabled = isValid,
                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("rename_confirm_btn")
            ) {
                Text("Rename", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
internal fun FileOpsDialog(
    item: DownloadEntity,
    viewModel: UdmViewModel,
    coroutineScope: CoroutineScope,
    onDismiss: () -> Unit
) {
    val p = LocalUdmPalette.current
    var newName by remember(item.id) { mutableStateOf(item.fileName) }
    var targetFolder by remember(item.id) { mutableStateOf(item.saveFolder) }
    UdmDialogShell(
        title = "Copy / Move / Rename",
        subtitle = item.fileName,
        icon = Icons.Rounded.Folder,
        onDismiss = onDismiss
    ) {
        OutlinedTextField(
            value = newName,
            onValueChange = { newName = it },
            label = { Text("File name", fontSize = 12.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = p.accent,
                unfocusedBorderColor = p.borderSubtle,
                focusedTextColor = p.textPrimary,
                unfocusedTextColor = p.textPrimary
            )
        )
        OutlinedTextField(
            value = targetFolder,
            onValueChange = { targetFolder = it },
            label = { Text("Target folder", fontSize = 12.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = p.accent,
                unfocusedBorderColor = p.borderSubtle,
                focusedTextColor = p.textPrimary,
                unfocusedTextColor = p.textPrimary
            )
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    if (newName.isNotBlank()) {
                        viewModel.downloadEngine.renameDownload(item.id, newName.trim())
                        viewModel.showToast("File renamed")
                    }
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("Rename", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }

            Button(
                onClick = {
                    val folder = targetFolder.trim()
                    if (folder.isNotBlank()) {
                        coroutineScope.launch {
                            val ok = viewModel.downloadEngine.moveDownloadToFolder(item.id, folder)
                            viewModel.showToast(if (ok) "File moved" else "Move failed or file unavailable")
                        }
                    }
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("Move", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }

            Button(
                onClick = {
                    val folder = targetFolder.trim()
                    val copyName = newName.trim().ifBlank { item.fileName }
                    if (folder.isNotBlank()) {
                        coroutineScope.launch {
                            val ok = viewModel.downloadEngine.copyDownloadToFolder(
                                item.id,
                                folder,
                                copyName
                            )
                            viewModel.showToast(if (ok) "File copied" else "Copy failed or file unavailable")
                        }
                    }
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("Copy", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
fun UdmDialogShell(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val p = LocalUdmPalette.current
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = p.surface,
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(1.dp, p.borderSubtle),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(p.accentSoft)
                                .border(1.dp, p.accent, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(icon, contentDescription = null, tint = p.accent, modifier = Modifier.size(18.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(title, color = p.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (subtitle.isNotBlank()) {
                                Text(subtitle, color = p.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(p.surface2)
                            .clickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = p.textSecondary, modifier = Modifier.size(16.dp))
                    }
                }
                content()
            }
        }
    }
}
