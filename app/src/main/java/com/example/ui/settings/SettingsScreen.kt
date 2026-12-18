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
import androidx.compose.material.icons.rounded.Check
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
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
import com.example.data.local.DownloadStatus
import com.example.data.local.HistoryEntity
import com.example.data.preferences.SettingsRepository
import com.example.data.preferences.UdmSettings
import com.example.ui.SettingsPage
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import com.example.ui.transfers.formatBytes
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
                    SettingRowMeta("assistant", "Assistant", Icons.Rounded.AutoAwesome, "${settings.assistantMode} · ${if (settings.assistantEnabled) "On" else "Off"}"),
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
        else catalog.map { g ->
            g.copy(items = g.items.filter {
                it.label.lowercase().contains(q) || it.value.lowercase().contains(q) || g.section.lowercase().contains(q)
            })
        }.filter { it.items.isNotEmpty() }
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

@Composable
private fun InlineSettingDetailPanel(
    id: String,
    settings: UdmSettings,
    transfers: List<DownloadEntity>,
    viewModel: UdmViewModel,
    onRequestNotifPermission: () -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit
) {
    val p = LocalUdmPalette.current
    when (id) {
        "about" -> {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("App", color = p.textSecondary, fontSize = 12.sp)
                    Text("UDM Universal Download Manager", color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Version", color = p.textSecondary, fontSize = 12.sp)
                    Text("${settings.appVersion} (Build ${settings.buildNumber})", style = UdmMonoTextStyle, color = p.accent, fontSize = 12.sp)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Engine", color = p.textSecondary, fontSize = 12.sp)
                    Text("32-Part HTTP/S + HLS Muxer", style = UdmMonoTextStyle, color = p.textPrimary, fontSize = 12.sp)
                }
            }
        }
        "updates" -> {
            val opts = listOf("Checks daily", "Checks weekly", "Manual only")
            Text("Last checked: ${settings.lastCheckedUpdates}", color = p.textSecondary, fontSize = 11.sp)
            opts.forEach { o ->
                val active = settings.updateFrequency == o
                BentoCard(
                    shape = RoundedCornerShape(14.dp),
                    backgroundColor = if (active) p.accentSoft else p.surface,
                    borderColor = if (active) p.accent else p.borderSubtle,
                    onClick = { viewModel.updateSettings { it.copy(updateFrequency = o) } },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(o, color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        if (active) Icon(Icons.Rounded.Check, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
                    }
                }
            }
            Button(
                onClick = { viewModel.refreshFilterListsNow() },
                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Check for updates now", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
        }
        "stats" -> {
            val finishedNow = transfers.count { it.status == DownloadStatus.FINISHED }
            val activeSpeed = transfers.filter { it.status == DownloadStatus.DOWNLOADING }.sumOf { it.speedBytesPerSec }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatBox("TOTAL", formatBytes(settings.totalDownloadedBytes), p.accent, Modifier.weight(1f))
                StatBox("COMPLETED", maxOf(settings.completedCount, finishedNow).toString(), p.textPrimary, Modifier.weight(1f))
                StatBox("LIVE SPEED", if (activeSpeed > 0) "${activeSpeed / (1024 * 1024)} MB/s" else "0 MB/s", p.textPrimary, Modifier.weight(1f))
            }
        }
        "tips" -> {
            TipBox("32-Part Acceleration", "Supports up to 32 simultaneous byte-range connections and concurrent HLS segment muxing.")
            TipBox("Refresh Expired Links", "If a download fails with HTTP 403/410, use Refresh link in the card menu to resume from saved bytes.")
            TipBox("Ad & Redirect Shield", "Built-in AdBlock removes ads/trackers and blocks or learns redirects automatically.")
        }
        "assistant" -> {
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                SwitchSettingRow("Enable smart filename helper", "Clean up extracted media titles and extensions locally.", settings.assistantEnabled) { v ->
                    viewModel.updateSettings { it.copy(assistantEnabled = v) }
                }
            }
        }
        "notifications" -> {
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                Column {
                    SwitchSettingRow("Allow notifications", null, settings.notificationsEnabled) { onRequestNotifPermission() }
                    HairlineDivider()
                    SwitchSettingRow("Download completed", null, settings.notifyOnComplete) { v ->
                        viewModel.updateSettings { it.copy(notifyOnComplete = v) }
                    }
                    HairlineDivider()
                    SwitchSettingRow("Download failed / error", null, settings.notifyOnError) { v ->
                        viewModel.updateSettings { it.copy(notifyOnError = v) }
                    }
                }
            }
        }
        "backup" -> {
            Text("Last backup: ${settings.lastBackupLabel}", color = p.textSecondary, fontSize = 11.sp)
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                SwitchSettingRow("Include downloads list", null, settings.backupIncludeDownloads) { v ->
                    viewModel.updateSettings { it.copy(backupIncludeDownloads = v) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onExportBackup,
                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("Export backup", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                Button(
                    onClick = onImportBackup,
                    colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("Restore", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
        "search_sources" -> {
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                Column {
                    settings.searchSources.forEachIndexed { idx, src ->
                        if (idx > 0) HairlineDivider()
                        SwitchSettingRow(src.name, null, src.enabled) { v ->
                            viewModel.updateSettings { s ->
                                s.copy(searchSources = s.searchSources.mapIndexed { i, item -> if (i == idx) item.copy(enabled = v) else item })
                            }
                        }
                    }
                }
            }
        }
        "auto_download" -> {
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                Column {
                    SwitchSettingRow("Enable auto-download", null, settings.autoDownloadEnabled) { v ->
                        viewModel.updateSettings { it.copy(autoDownloadEnabled = v) }
                    }
                    HairlineDivider()
                    SwitchSettingRow("Wi-Fi only", null, settings.autoDownloadWifiOnly) { v ->
                        viewModel.updateSettings { it.copy(autoDownloadWifiOnly = v) }
                    }
                }
            }
        }
        "subtitles" -> {
            val langs = listOf("English (EN)", "Urdu (UR)", "Spanish (ES)", "Arabic (AR)")
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                SwitchSettingRow("Fetch subtitles automatically", null, settings.subtitlesEnabled) { v ->
                    viewModel.updateSettings { it.copy(subtitlesEnabled = v) }
                }
            }
            langs.chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEach { l ->
                        val active = settings.subtitlesLanguage == l
                        BentoCard(
                            shape = RoundedCornerShape(12.dp),
                            backgroundColor = if (active) p.accentSoft else p.surface,
                            borderColor = if (active) p.accent else p.borderSubtle,
                            onClick = { viewModel.updateSettings { it.copy(subtitlesLanguage = l) } },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(l, color = if (active) p.textPrimary else p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(12.dp))
                        }
                    }
                }
            }
        }
        "adding_finishing" -> {
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                Column(Modifier.padding(14.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Download parts (max 32)", color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text("${settings.partsCount}", style = UdmMonoTextStyle, color = p.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = settings.partsCount.toFloat(),
                        onValueChange = { v -> viewModel.updateSettings { it.copy(partsCount = v.toInt().coerceIn(1, 32)) } },
                        valueRange = 1f..32f,
                        colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Buffer chunks", color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text("${settings.chunksPerPart}", style = UdmMonoTextStyle, color = p.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = settings.chunksPerPart.toFloat(),
                        onValueChange = { v -> viewModel.updateSettings { it.copy(chunksPerPart = v.toInt().coerceIn(1, 16)) } },
                        valueRange = 1f..16f,
                        colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
                    )
                }
            }
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                SwitchSettingRow("Auto-retry failed parts", null, settings.autoRetry) { v ->
                    viewModel.updateSettings { it.copy(autoRetry = v) }
                }
            }
        }
        "video_sites" -> {
            val quals = listOf("2160p", "1080p", "720p", "480p")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Video", "Audio").forEach { m ->
                    val active = settings.videoSiteMode == m
                    BentoCard(
                        shape = RoundedCornerShape(12.dp),
                        backgroundColor = if (active) p.accentSoft else p.surface,
                        borderColor = if (active) p.accent else p.borderSubtle,
                        onClick = { viewModel.updateSettings { it.copy(videoSiteMode = m) } },
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                            Text(m, color = if (active) p.textPrimary else p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            quals.chunked(2).forEach { rowQ ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowQ.forEach { q ->
                        val active = settings.videoSiteQuality == q
                        BentoCard(
                            shape = RoundedCornerShape(12.dp),
                            backgroundColor = if (active) p.accentSoft else p.surface,
                            borderColor = if (active) p.accent else p.borderSubtle,
                            onClick = { viewModel.updateSettings { it.copy(videoSiteQuality = q) } },
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                                Text(q, style = UdmMonoTextStyle, color = if (active) p.textPrimary else p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
        "speed_slots" -> {
            val limits = listOf("Unlimited", "10 MB/s", "5 MB/s", "2 MB/s")
            limits.chunked(2).forEach { rowL ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowL.forEach { l ->
                        val active = settings.speedLimitLabel == l
                        BentoCard(
                            shape = RoundedCornerShape(12.dp),
                            backgroundColor = if (active) p.accentSoft else p.surface,
                            borderColor = if (active) p.accent else p.borderSubtle,
                            onClick = {
                                val bps = SettingsRepository.parseSpeedLimitBytes(l)
                                viewModel.updateSettings { it.copy(speedLimitLabel = l, speedLimitBytesPerSec = bps) }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                                Text(l, color = if (active) p.textPrimary else p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                Column(Modifier.padding(14.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Concurrent transfers", color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text("${settings.maxConcurrentDownloads}", style = UdmMonoTextStyle, color = p.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = settings.maxConcurrentDownloads.toFloat(),
                        onValueChange = { v -> viewModel.updateSettings { it.copy(maxConcurrentDownloads = v.toInt().coerceIn(1, 8)) } },
                        valueRange = 1f..8f,
                        colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
                    )
                }
            }
        }
        "storage" -> {
            val paths = listOf("Download/UDM", "Download/Media", "Download/Videos")
            paths.forEach { path ->
                val active = settings.storagePath == path
                BentoCard(
                    shape = RoundedCornerShape(14.dp),
                    backgroundColor = if (active) p.accentSoft else p.surface,
                    borderColor = if (active) p.accent else p.borderSubtle,
                    onClick = { viewModel.updateSettings { it.copy(storagePath = path) } },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(path, style = UdmMonoTextStyle, color = p.textPrimary, fontSize = 12.sp)
                        if (active) Icon(Icons.Rounded.Check, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
        "scheduling" -> {
            var start by remember(settings.scheduleStartTime) { mutableStateOf(settings.scheduleStartTime) }
            var end by remember(settings.scheduleEndTime) { mutableStateOf(settings.scheduleEndTime) }
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                SwitchSettingRow("Enable download schedule", null, settings.schedulingEnabled) { v ->
                    viewModel.updateSettings { it.copy(schedulingEnabled = v) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = start, onValueChange = { start = it; viewModel.updateSettings { s -> s.copy(scheduleStartTime = it) } },
                    label = { Text("Start (HH:MM)", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                )
                OutlinedTextField(
                    value = end, onValueChange = { end = it; viewModel.updateSettings { s -> s.copy(scheduleEndTime = it) } },
                    label = { Text("End (HH:MM)", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                )
            }
        }
        "watches" -> {
            var watchUrl by remember { mutableStateOf("") }
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                SwitchSettingRow("Clipboard link monitor", null, settings.clipboardWatch) { v ->
                    viewModel.updateSettings { it.copy(clipboardWatch = v) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = watchUrl, onValueChange = { watchUrl = it }, placeholder = { Text("Add URL watch...", fontSize = 12.sp) },
                    singleLine = true, modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                )
                Button(
                    onClick = {
                        if (watchUrl.isNotBlank()) {
                            viewModel.updateSettings { it.copy(watchedUrls = it.watchedUrls + watchUrl.trim()) }
                            watchUrl = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                    shape = RoundedCornerShape(12.dp)
                ) { Text("Add", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
            }
            settings.watchedUrls.forEach { w ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.surface2).padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(w, color = p.textPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Remove",
                        tint = p.textSecondary,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(16.dp)
                            .clickable {
                                viewModel.updateSettings { it.copy(watchedUrls = it.watchedUrls - w) }
                            }
                    )
                }
            }
            if (settings.watchedUrls.isNotEmpty()) {
                Button(
                    onClick = { viewModel.checkWatchedUrlsNow() },
                    colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.accent),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Check watched URLs now", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
            }
        }
        "network" -> {
            val modes = listOf("Any network", "Wi-Fi only", "Unmetered only")
            modes.forEach { m ->
                val active = settings.networkMode == m
                BentoCard(
                    shape = RoundedCornerShape(14.dp),
                    backgroundColor = if (active) p.accentSoft else p.surface,
                    borderColor = if (active) p.accent else p.borderSubtle,
                    onClick = { viewModel.updateSettings { it.copy(networkMode = m) } },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(m, color = if (active) p.textPrimary else p.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        if (active) Icon(Icons.Rounded.Check, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
                    }
                }
            }
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                SwitchSettingRow("Warn on metered mobile data", null, settings.meteredWarning) { v ->
                    viewModel.updateSettings { it.copy(meteredWarning = v) }
                }
            }
        }
        "power" -> {
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                Column(Modifier.padding(14.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Pause transfers below battery", color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text("${settings.pauseBelowBatteryPct}%", style = UdmMonoTextStyle, color = p.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = settings.pauseBelowBatteryPct.toFloat(),
                        onValueChange = { v -> viewModel.updateSettings { it.copy(pauseBelowBatteryPct = ((v.toInt() + 2) / 5) * 5) } },
                        valueRange = 5f..50f,
                        colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
                    )
                }
            }
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                SwitchSettingRow("Download only while charging", null, settings.onlyWhenCharging) { v ->
                    viewModel.updateSettings { it.copy(onlyWhenCharging = v) }
                }
            }
        }
    }
}

@Composable
private fun StatBox(label: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
    val p = LocalUdmPalette.current
    BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface, modifier = modifier) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(label, color = p.textSecondary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(value, style = UdmMonoTextStyle, color = valueColor, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
private fun TipBox(title: String, body: String) {
    val p = LocalUdmPalette.current
    BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(body, color = p.textSecondary, fontSize = 12.sp)
        }
    }
}
