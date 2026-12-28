package com.example.ui.browser

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.HistoryEntity
import com.example.data.local.SavedCredentialEntity
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import com.example.ui.transfers.UdmDialogShell
import com.example.ui.transfers.copyToClipboard

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BrowserHistoryDialog(
    history: List<HistoryEntity>,
    viewModel: UdmViewModel,
    onDismiss: () -> Unit,
    onLongPressEntry: (HistoryEntity) -> Unit
) {
    val p = LocalUdmPalette.current
    val haptic = LocalHapticFeedback.current
    var showClearConfirm by remember { mutableStateOf(false) }
    UdmDialogShell(
        title = "History",
        subtitle = "${history.size} visited pages",
        icon = Icons.Rounded.History,
        onDismiss = onDismiss
    ) {
        if (history.isEmpty()) {
            Text(
                "No browsing history yet.",
                color = p.textSecondary,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp)
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(history, key = { it.id }) { h ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(p.input)
                            .border(1.dp, p.borderSubtle, RoundedCornerShape(14.dp))
                            .combinedClickable(
                                onClick = {
                                    onDismiss()
                                    viewModel.openUrlInActiveOrNewTab(h.url)
                                },
                                onLongClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onLongPressEntry(h)
                                }
                            )
                            .padding(12.dp)
                    ) {
                        Column {
                            Text(h.title, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(h.url, style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Button(
                onClick = { showClearConfirm = true },
                colors = ButtonDefaults.buttonColors(containerColor = p.dangerBg, contentColor = p.danger),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) {
                Text("Clear history", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    if (showClearConfirm) {
        com.example.ui.components.ConfirmDestructiveDialog(
            title = "Clear browsing history?",
            message = "This will permanently delete all ${history.size} visited page entries.",
            confirmLabel = "Delete",
            cancelLabel = "Cancel",
            onConfirm = {
                showClearConfirm = false
                viewModel.clearHistory()
                onDismiss()
            },
            onDismiss = { showClearConfirm = false }
        )
    }
}

@Composable
internal fun BrowserHistoryItemMenuDialog(
    entry: HistoryEntity,
    activeTabIncognito: Boolean,
    viewModel: UdmViewModel,
    onDismiss: () -> Unit,
    onCloseHistoryModal: () -> Unit
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    UdmDialogShell(
        title = entry.title.ifBlank { "History item" },
        subtitle = entry.url,
        icon = Icons.Rounded.History,
        onDismiss = onDismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BentoCard(
                shape = RoundedCornerShape(12.dp),
                backgroundColor = p.input,
                onClick = {
                    onDismiss()
                    onCloseHistoryModal()
                    viewModel.openUrlInActiveOrNewTab(entry.url)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Open in current tab", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
            }
            BentoCard(
                shape = RoundedCornerShape(12.dp),
                backgroundColor = p.input,
                onClick = {
                    onDismiss()
                    onCloseHistoryModal()
                    viewModel.addBrowserTab(entry.url, incognito = activeTabIncognito, switchToTab = true)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Open in new tab", color = p.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
            }
            BentoCard(
                shape = RoundedCornerShape(12.dp),
                backgroundColor = p.input,
                onClick = {
                    onDismiss()
                    viewModel.addBrowserTab(entry.url, incognito = activeTabIncognito, switchToTab = false)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Open in background tab", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
            }
            BentoCard(
                shape = RoundedCornerShape(12.dp),
                backgroundColor = p.input,
                onClick = {
                    onDismiss()
                    copyToClipboard(context, entry.url)
                    viewModel.showToast("Link copied")
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Copy link", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
            }
            BentoCard(
                shape = RoundedCornerShape(12.dp),
                backgroundColor = p.dangerBg,
                onClick = {
                    onDismiss()
                    viewModel.deleteHistoryEntry(entry.id)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Delete from history", color = p.danger, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
            }
        }
    }
}

@Composable
internal fun BrowserPasswordManagerDialog(
    activeTabUrl: String,
    credentials: List<SavedCredentialEntity>,
    viewModel: UdmViewModel,
    onDismiss: () -> Unit
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    var vaultUnlocked by remember { mutableStateOf(!viewModel.isVaultLocked()) }
    var pinAttempt by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf(false) }
    var pinErrorMsg by remember { mutableStateOf("") }
    var host by remember(activeTabUrl) { mutableStateOf(viewModel.adBlockEngine.extractHost(activeTabUrl) ?: "") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }

    UdmDialogShell(
        title = "Password Manager",
        subtitle = if (!vaultUnlocked) "PIN locked" else "${credentials.size} saved entries",
        icon = if (!vaultUnlocked) Icons.Rounded.Lock else Icons.Rounded.Key,
        onDismiss = onDismiss
    ) {
        if (!vaultUnlocked) {
            OutlinedTextField(
                value = pinAttempt,
                onValueChange = { pinAttempt = it; pinError = false; pinErrorMsg = "" },
                label = { Text("Enter Vault PIN", fontSize = 12.sp) },
                isError = pinError,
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
            if (pinError) {
                Text(pinErrorMsg.ifBlank { "Incorrect PIN" }, color = p.danger, fontSize = 11.sp)
            }
            Button(
                onClick = {
                    val remainingMs = viewModel.getVaultPinLockoutRemainingMs()
                    if (remainingMs > 0L) {
                        pinError = true
                        pinErrorMsg = "Too many attempts. Try again in ${(remainingMs / 1000L).coerceAtLeast(1L)}s"
                    } else if (viewModel.verifyVaultPin(pinAttempt)) {
                        vaultUnlocked = true
                        pinAttempt = ""
                    } else {
                        val nextWait = viewModel.getVaultPinLockoutRemainingMs()
                        pinError = true
                        pinErrorMsg = if (nextWait > 0L) {
                            "Locked for ${(nextWait / 1000L).coerceAtLeast(1L)}s due to failed attempts"
                        } else "Incorrect PIN"
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("Unlock", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
        } else {
            OutlinedTextField(
                value = host, onValueChange = { host = it },
                label = { Text("Site domain", fontSize = 12.sp) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = user, onValueChange = { user = it },
                    label = { Text("Username", fontSize = 12.sp) },
                    singleLine = true, modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                )
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it },
                    label = { Text("Password", fontSize = 12.sp) },
                    singleLine = true, modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                )
            }
            Button(
                onClick = {
                    if (host.isNotBlank() && user.isNotBlank() && pass.isNotBlank()) {
                        viewModel.saveCredential(host.trim(), user.trim(), pass)
                        user = ""; pass = ""
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("Save Credential", fontWeight = FontWeight.Bold, fontSize = 12.sp) }

            if (credentials.isNotEmpty()) {
                LazyColumn(modifier = Modifier.heightIn(max = 180.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(credentials, key = { it.id }) { c ->
                        BentoCard(shape = RoundedCornerShape(12.dp), backgroundColor = p.input) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(c.host, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    Text(c.username, color = p.textSecondary, fontSize = 11.sp)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Icon(
                                        Icons.Rounded.ContentCopy,
                                        contentDescription = "Copy password",
                                        tint = p.accent,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .size(18.dp)
                                            .clickable {
                                                val decoded = viewModel.decryptCredentialPassword(c.encryptedPassword)
                                                copyToClipboard(context, decoded, isSensitive = true)
                                                viewModel.showToast("Password copied")
                                            }
                                    )
                                    Icon(
                                        Icons.Rounded.DeleteOutline,
                                        contentDescription = "Delete credential",
                                        tint = p.textSecondary,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .size(18.dp)
                                            .clickable { viewModel.deleteCredential(c.id) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
