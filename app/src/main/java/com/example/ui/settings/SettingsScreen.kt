package com.example.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.RssFeed
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.data.local.DownloadEntity
import com.example.data.local.HistoryEntity
import com.example.data.preferences.UdmSettings
import com.example.ui.SettingsPage
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette
import kotlinx.coroutines.launch

private data class SettingRowMeta(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val value: String
)

private data class SettingGroupMeta(
    val section: String,
    val items: List<SettingRowMeta>
)

@Composable
fun SettingsScreen(
    viewModel: UdmViewModel,
    settings: UdmSettings,
    settingsPage: SettingsPage,
    transfers: List<DownloadEntity>,
    history: List<HistoryEntity>,
    modifier: Modifier = Modifier
) {
    when (settingsPage) {
        SettingsPage.APPEARANCE -> AppearanceSettingsPage(settings, viewModel) { viewModel.setSettingsPage(SettingsPage.MAIN) }
        SettingsPage.BROWSER -> BrowserSettingsPage(settings, history, viewModel) { viewModel.setSettingsPage(SettingsPage.MAIN) }
        SettingsPage.BROWSER_GENERAL -> BrowserGeneralPage(settings, viewModel) { viewModel.setSettingsPage(SettingsPage.BROWSER) }
        SettingsPage.BROWSER_POPUPS -> BrowserPopupsPage(settings, viewModel) { viewModel.setSettingsPage(SettingsPage.BROWSER) }
        SettingsPage.BROWSER_FILTER_LISTS -> FilterListsPage(settings, viewModel) { viewModel.setSettingsPage(SettingsPage.BROWSER_POPUPS) }
        SettingsPage.BROWSER_REDIRECT_RULES -> RedirectRulesPage(settings, viewModel) { viewModel.setSettingsPage(SettingsPage.BROWSER_POPUPS) }
        SettingsPage.BROWSER_MORE -> BrowserMorePage(settings, viewModel) { viewModel.setSettingsPage(SettingsPage.BROWSER) }
        SettingsPage.MAIN -> MainSettingsList(viewModel, settings, transfers, modifier)
    }
}

@Composable
private fun MainSettingsList(
    viewModel: UdmViewModel,
    settings: UdmSettings,
    transfers: List<DownloadEntity>,
    modifier: Modifier = Modifier
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var searchQuery by remember { mutableStateOf("") }
    var expandedSettingId by remember { mutableStateOf<String?>(null) }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.updateSettings { it.copy(notificationsEnabled = granted) }
    }

    val exportBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            scope.launch {
                val json = viewModel.buildBackupJson()
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) }
                }
                viewModel.updateSettings { it.copy(lastBackupLabel = "Just now") }
            }
        }
    }

    val importBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val text = runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
                }.getOrNull()
                if (!text.isNullOrBlank()) {
                    viewModel.restoreFromBackupJson(text)
                }
            }
        }
    }

    val catalog = remember(settings) {
        val onSources = settings.searchSources.count { it.enabled }
        listOf(
            SettingGroupMeta(
                "App",
                listOf(
                    SettingRowMeta("about", "About", Icons.Rounded.Info, settings.appVersion),
                    SettingRowMeta("updates", "Updates", Icons.Rounded.Download, settings.updateFrequency),
                    SettingRowMeta("stats", "Stats", Icons.Rounded.GridView, "Your downloads, by..."),
                    SettingRowMeta("tips", "Tips", Icons.Rounded.Lightbulb, "Guides to what UDM...")
                )
            ),
            SettingGroupMeta(
                "General",
                listOf(
                    SettingRowMeta("appearance", "Appearance", Icons.Rounded.Palette, "${settings.themeMode.label} · ${settings.accentPreset.label}"),
                    SettingRowMeta("assistant", "Assistant", Icons.Rounded.AutoAwesome, if (settings.assistantEnabled) "Smart helper · On" else "Off"),
                    SettingRowMeta("browser", "Browser", Icons.Rounded.Language, "${settings.searchEngine} · ${settings.textSizePct}%"),
                    SettingRowMeta("notifications", "Notifications", Icons.Rounded.Notifications, if (settings.notificationsEnabled) "On" else "Off"),
                    SettingRowMeta("backup", "Backup and restore", Icons.Rounded.Upload, if (settings.backupIncludeDownloads) "Settings and downl..." else "Settings only")
                )
            ),
            SettingGroupMeta(
                "Finding things",
                listOf(
                    SettingRowMeta("search_sources", "Search sources", Icons.Rounded.Search, "$onSources on"),
                    SettingRowMeta("auto_download", "Auto-download", Icons.Rounded.RssFeed, if (settings.autoDownloadEnabled) "On" else "Off"),
                    SettingRowMeta("subtitles", "Subtitles", Icons.Rounded.ClosedCaption, if (settings.subtitlesEnabled) "On" else "Off")
                )
            ),
            SettingGroupMeta(
                "Transfers",
                listOf(
                    SettingRowMeta("adding_finishing", "Adding and finishing", Icons.Rounded.CreateNewFolder, "${settings.partsCount} parts · ${settings.chunksPerPart} chunks"),
                    SettingRowMeta("video_sites", "Video sites", Icons.Rounded.Videocam, "${settings.videoSiteMode} · ${settings.videoSiteQuality}"),
                    SettingRowMeta("speed_slots", "Speed and slots", Icons.Rounded.Speed, "${settings.speedLimitLabel} · ${settings.maxConcurrentDownloads} at a ti..."),
                    SettingRowMeta("storage", "Storage", Icons.Rounded.Folder, settings.storagePath),
                    SettingRowMeta("scheduling", "Scheduling", Icons.Rounded.Schedule, if (settings.schedulingEnabled) "${settings.scheduleStartTime}–${settings.scheduleEndTime}" else "Off"),
                    SettingRowMeta("watches", "Watches", Icons.Rounded.CalendarToday, if (settings.watchedUrls.isEmpty()) "None" else "${settings.watchedUrls.size} active")
                )
            ),
            SettingGroupMeta(
                "Network and power",
                listOf(
                    SettingRowMeta("cloudflare_dns", "Cloudflare DNS (1.1.1.1)", Icons.Rounded.Language, if (settings.cloudflareDns) "Enabled" else "Off"),
                    SettingRowMeta("network", "Network", Icons.Rounded.Wifi, settings.networkMode),
                    SettingRowMeta("power", "Power", Icons.Rounded.BatteryChargingFull, "Pause below ${settings.pauseBelowBatteryPct}%")
                )
            )
        )
    }

    val filtered = remember(catalog, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) catalog
        else catalog.mapNotNull { g ->
            val matching = g.items.filter {
                it.label.contains(q, ignoreCase = true) ||
                    it.value.contains(q, ignoreCase = true) ||
                    g.section.contains(q, ignoreCase = true)
            }
            if (matching.isEmpty()) null else g.copy(items = matching)
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
            Text(
                text = buildAnnotatedString {
                    append("SETTINGS")
                    withStyle(SpanStyle(color = p.accent)) { append(".") }
                },
                color = p.textPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 2.sp
            )
            Spacer(Modifier.height(12.dp))
            BentoCard(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search settings", color = p.textSecondary, fontSize = 14.sp) },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear", tint = p.textSecondary, modifier = Modifier.size(18.dp))
                            }
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        focusedTextColor = p.textPrimary,
                        unfocusedTextColor = p.textPrimary,
                        cursorColor = p.accent
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (filtered.isEmpty()) {
                item {
                    BentoCard(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                        Text("No matching settings found.", color = p.textSecondary, fontSize = 13.sp, modifier = Modifier.padding(24.dp))
                    }
                }
            } else {
                filtered.forEach { group ->
                    item(key = group.section) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionLabel(group.section)
                            BentoCard(shape = RoundedCornerShape(24.dp)) {
                                Column {
                                    group.items.forEachIndexed { idx, item ->
                                        if (idx > 0) HairlineDivider()
                                        if (item.id == "cloudflare_dns") {
                                            Box(modifier = Modifier.testTag("setting_switch_cloudflare_dns")) {
                                                SwitchSettingRow(
                                                    title = "Cloudflare DNS (1.1.1.1)",
                                                    subtitle = "Resolves download hosts & page queries over encrypted 1.1.1.1 DoH",
                                                    checked = settings.cloudflareDns,
                                                    onToggle = { next -> viewModel.updateSettings { it.copy(cloudflareDns = next) } }
                                                )
                                            }
                                        } else {
                                            val isNavPage = item.id == "appearance" || item.id == "browser"
                                            val isExpanded = expandedSettingId == item.id
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable {
                                                        when (item.id) {
                                                            "appearance" -> viewModel.setSettingsPage(SettingsPage.APPEARANCE)
                                                            "browser" -> viewModel.setSettingsPage(SettingsPage.BROWSER)
                                                            else -> expandedSettingId = if (isExpanded) null else item.id
                                                        }
                                                    }
                                                    .padding(horizontal = 16.dp, vertical = 12.dp)
                                                    .testTag("setting_row_${item.id}"),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Row(
                                                    modifier = Modifier.weight(1f),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(32.dp)
                                                            .clip(RoundedCornerShape(10.dp))
                                                            .background(if (isExpanded) p.accentSoft else p.surface2)
                                                            .border(1.dp, if (isExpanded) p.accent else p.borderSubtle, RoundedCornerShape(10.dp)),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Icon(
                                                            item.icon,
                                                            contentDescription = null,
                                                            tint = if (isExpanded) p.accent else p.textPrimary,
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                    }
                                                    Text(item.label, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                }
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    modifier = Modifier.padding(start = 8.dp)
                                                ) {
                                                    Text(item.value, color = p.textSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    Icon(
                                                        imageVector = when {
                                                            isNavPage -> Icons.Rounded.ChevronRight
                                                            isExpanded -> Icons.Rounded.KeyboardArrowUp
                                                            else -> Icons.Rounded.KeyboardArrowDown
                                                        },
                                                        contentDescription = null,
                                                        tint = if (isExpanded) p.accent else p.textSecondary,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                            }

                                            AnimatedVisibility(visible = isExpanded) {
                                                Column(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .background(p.input)
                                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                                ) {
                                                    InlineSettingDetailPanel(
                                                        id = item.id,
                                                        settings = settings,
                                                        transfers = transfers,
                                                        viewModel = viewModel,
                                                        onRequestNotifPermission = {
                                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                                            ) {
                                                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                                            } else {
                                                                viewModel.updateSettings { it.copy(notificationsEnabled = !it.notificationsEnabled) }
                                                            }
                                                        },
                                                        onExportBackup = { exportBackupLauncher.launch("udm-backup.json") },
                                                        onImportBackup = { importBackupLauncher.launch(arrayOf("application/json", "*/*")) }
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
            }
        }
    }
}
