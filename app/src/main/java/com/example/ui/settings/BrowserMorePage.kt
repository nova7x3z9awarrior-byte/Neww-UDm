package com.example.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.preferences.SettingsRepository
import com.example.data.preferences.UdmSettings
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette

private val MORE_SIZE_PRESETS = listOf("256 KB", "512 KB", "1 MB", "2 MB", "5 MB", "10 MB", "25 MB", "50 MB", "Custom")
private val MORE_FILE_CATS = listOf("Video", "All", "Image", "Audio")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BrowserMorePage(
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onBack: () -> Unit
) {
    val p = LocalUdmPalette.current
    var showCustomSizeDialog by remember { mutableStateOf(false) }

    BackHandler { onBack() }

    Column(modifier = Modifier.fillMaxSize()) {
        SettingsSubHeader("More", onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Found files")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            SwitchSettingRow(
                                title = "Hide small files in Find videos",
                                subtitle = "Hides video and audio under ${settings.minVideoFileSizeLabel} and images under 50 KB in the list of found files.",
                                checked = settings.hideSmallFilesInFindVideos,
                                onToggle = { v -> viewModel.updateSettings { it.copy(hideSmallFilesInFindVideos = v) } }
                            )
                            HairlineDivider()
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Minimum video & file size", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Text("Current threshold: ${settings.minVideoFileSizeLabel}. Files below this size are hidden when filtering is on.", color = p.textSecondary, fontSize = 12.sp)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MORE_SIZE_PRESETS.forEach { sz ->
                                        val isCustomActive = sz == "Custom" && !MORE_SIZE_PRESETS.dropLast(1).contains(settings.minVideoFileSizeLabel)
                                        val active = settings.minVideoFileSizeLabel == sz || isCustomActive
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clip(CircleShape)
                                                .background(if (active) p.accentSoft else p.surface2)
                                                .border(1.dp, if (active) p.accent else p.borderSubtle, CircleShape)
                                                .clickable {
                                                    if (sz == "Custom") {
                                                        showCustomSizeDialog = !showCustomSizeDialog
                                                    } else {
                                                        showCustomSizeDialog = false
                                                        val bytes = SettingsRepository.parseSizeBytes(sz)
                                                        viewModel.updateSettings { it.copy(minVideoFileSizeLabel = sz, minVideoFileSizeBytes = bytes) }
                                                    }
                                                }
                                                .padding(horizontal = 14.dp, vertical = 7.dp)
                                        ) {
                                            Text(sz, color = if (active) p.textPrimary else p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                                AnimatedVisibility(visible = showCustomSizeDialog) {
                                    var customMb by remember { mutableStateOf("3") }
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        OutlinedTextField(
                                            value = customMb, onValueChange = { customMb = it }, label = { Text("Custom size (MB)", fontSize = 12.sp) }, singleLine = true, modifier = Modifier.weight(1f),
                                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                                        )
                                        Button(
                                            onClick = {
                                                val v = customMb.toDoubleOrNull()?.coerceAtLeast(0.1) ?: 1.0
                                                val label = if (v == v.toInt().toDouble()) "${v.toInt()} MB" else "$v MB"
                                                val bytes = (v * 1024L * 1024L).toLong()
                                                viewModel.updateSettings { it.copy(minVideoFileSizeLabel = label, minVideoFileSizeBytes = bytes) }
                                                showCustomSizeDialog = false
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.heightIn(min = 48.dp)
                                        ) { Text("Save", fontWeight = FontWeight.Bold) }
                                    }
                                }
                            }
                            HairlineDivider()
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Default category in Files", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Text("Initial filter selected when opening detected page files.", color = p.textSecondary, fontSize = 12.sp)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MORE_FILE_CATS.forEach { c ->
                                        val active = settings.defaultFilesCategory == c
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clip(CircleShape)
                                                .background(if (active) p.accentSoft else p.surface2)
                                                .border(1.dp, if (active) p.accent else p.borderSubtle, CircleShape)
                                                .clickable { viewModel.updateSettings { it.copy(defaultFilesCategory = c) } }
                                                .padding(horizontal = 16.dp, vertical = 7.dp)
                                        ) {
                                            Text(c, color = if (active) p.textPrimary else p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Security")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            SwitchSettingRow(
                                title = "Cloudflare DNS (1.1.1.1)",
                                subtitle = "Resolves extractor & download hosts using encrypted Cloudflare 1.1.1.1 DoH.",
                                checked = settings.cloudflareDns,
                                onToggle = { v -> viewModel.updateSettings { it.copy(cloudflareDns = v) } }
                            )
                            HairlineDivider()
                            SwitchSettingRow(
                                title = "Try https first",
                                subtitle = "Opens the secure version of a site when there is one.",
                                checked = settings.tryHttpsFirst,
                                onToggle = { v -> viewModel.updateSettings { it.copy(tryHttpsFirst = v) } }
                            )
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Navigation")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        SwitchSettingRow(
                            title = "Pull to refresh page",
                            subtitle = "Swipe down at the top of a web page in Browser to reload it.",
                            checked = settings.pullToRefresh,
                            onToggle = { v -> viewModel.updateSettings { it.copy(pullToRefresh = v) } }
                        )
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Video & fullscreen")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            SwitchSettingRow(
                                title = "Auto-rotate fullscreen video",
                                subtitle = "Follow phone orientation in fullscreen (portrait stays portrait, landscape rotates).",
                                checked = settings.autoRotateFullscreen,
                                onToggle = { v -> viewModel.updateSettings { it.copy(autoRotateFullscreen = v) } }
                            )
                            HairlineDivider()
                            SwitchSettingRow(
                                title = "Smart video orientation",
                                subtitle = "Automatically open landscape videos in landscape and portrait videos in portrait.",
                                checked = settings.smartVideoOrientation,
                                onToggle = { v -> viewModel.updateSettings { it.copy(smartVideoOrientation = v) } }
                            )
                        }
                    }
                }
            }
        }
    }
}
