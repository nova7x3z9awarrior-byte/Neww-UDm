package com.example.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.PostQueueAction
import com.example.data.preferences.SettingsRepository
import com.example.data.preferences.UdmSettings
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import com.example.ui.transfers.formatBytes

@Composable
internal fun InlineSettingDetailPanel(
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
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("Check for updates now", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
        }
        "stats" -> {
            val ctx = LocalContext.current
            val (finishedNow, activeSpeed) = remember(transfers) {
                var finished = 0
                var speed = 0L
                for (item in transfers) {
                    when (item.status) {
                        DownloadStatus.FINISHED -> finished++
                        DownloadStatus.DOWNLOADING -> speed += item.speedBytesPerSec
                        else -> Unit
                    }
                }
                finished to speed
            }
            val maglevStats = remember(transfers, settings.completedCount, settings.totalDownloadedBytes) {
                com.example.download.UdmStatsStore.snapshot(ctx)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatBox("TOTAL", formatBytes(settings.totalDownloadedBytes), p.accent, Modifier.weight(1f))
                StatBox("COMPLETED", maxOf(settings.completedCount, finishedNow).toString(), p.textPrimary, Modifier.weight(1f))
                StatBox("LIVE SPEED", if (activeSpeed > 0) "${activeSpeed / (1024 * 1024)} MB/s" else "0 MB/s", p.textPrimary, Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatBox(
                    "AVG SPEED",
                    if (maglevStats.avgSpeedBps > 0.0) com.maglev.engine.stats.MaglevStats.fmtSpeed(maglevStats.avgSpeedBps) else "—",
                    p.textPrimary,
                    Modifier.weight(1f)
                )
                StatBox(
                    "STREAK",
                    com.maglev.engine.stats.MaglevStats.fmtDays(maglevStats.currentStreakDays),
                    p.accent,
                    Modifier.weight(1f)
                )
                StatBox(
                    "BEST STREAK",
                    com.maglev.engine.stats.MaglevStats.fmtDays(maglevStats.longestStreakDays),
                    p.textPrimary,
                    Modifier.weight(1f)
                )
            }
            if (maglevStats.milestones.isNotEmpty()) {
                BentoCard(shape = RoundedCornerShape(14.dp), backgroundColor = p.surface) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("MILESTONES", color = p.accent, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        maglevStats.milestones.forEach { m ->
                            Text("• ${m.label}", color = p.textPrimary, fontSize = 12.sp)
                        }
                    }
                }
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
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) { Text("Export backup", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                Button(
                    onClick = onImportBackup,
                    colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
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
            val ctx = LocalContext.current
            var feedConfig by remember { mutableStateOf(com.maglev.engine.feeds.FeedStore.config(ctx)) }
            var feedStatus by remember { mutableStateOf(com.maglev.engine.feeds.FeedStore.status(ctx)) }
            var newFeedUrl by remember { mutableStateOf("") }
            var includeFilter by remember { mutableStateOf(feedConfig.rules.firstOrNull()?.include.orEmpty()) }
            var excludeFilter by remember { mutableStateOf(feedConfig.rules.firstOrNull()?.exclude.orEmpty()) }

            fun persistConfig(next: com.maglev.engine.feeds.FeedConfig) {
                feedConfig = next
                com.maglev.engine.feeds.FeedStore.saveConfig(ctx, next)
                com.example.download.UdmFeedScheduler.setWifiOnly(ctx, settings.autoDownloadWifiOnly)
                com.example.download.UdmFeedScheduler.apply(ctx)
            }

            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                Column {
                    SwitchSettingRow("Enable auto-download", "Also enables background RSS feed checking.", settings.autoDownloadEnabled) { v ->
                        viewModel.updateSettings { it.copy(autoDownloadEnabled = v) }
                        persistConfig(feedConfig.copy(enabled = v))
                    }
                    HairlineDivider()
                    SwitchSettingRow("Wi-Fi only", null, settings.autoDownloadWifiOnly) { v ->
                        viewModel.updateSettings { it.copy(autoDownloadWifiOnly = v) }
                        com.example.download.UdmFeedScheduler.setWifiOnly(ctx, v)
                        com.example.download.UdmFeedScheduler.apply(ctx)
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(15, 30, 60).forEach { mins ->
                    val active = feedConfig.intervalMins == mins
                    BentoCard(
                        shape = RoundedCornerShape(12.dp),
                        backgroundColor = if (active) p.accentSoft else p.surface,
                        borderColor = if (active) p.accent else p.borderSubtle,
                        onClick = { persistConfig(feedConfig.copy(intervalMins = mins)) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text("${mins}m", color = if (active) p.accent else p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newFeedUrl,
                    onValueChange = { newFeedUrl = it },
                    placeholder = { Text("Add RSS/Atom feed URL...", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = p.accent,
                        unfocusedBorderColor = p.borderSubtle,
                        focusedTextColor = p.textPrimary,
                        unfocusedTextColor = p.textPrimary
                    )
                )
                Button(
                    onClick = {
                        val trimmed = newFeedUrl.trim()
                        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
                            val src = com.maglev.engine.feeds.FeedSource(
                                id = "f_${System.currentTimeMillis()}",
                                url = trimmed,
                                name = trimmed.substringAfter("://").substringBefore('/')
                            )
                            val rules = feedConfig.rules.ifEmpty {
                                listOf(
                                    com.maglev.engine.feeds.FeedRule(
                                        id = "r_default",
                                        name = "Default rule",
                                        feedIds = emptySet(),
                                        include = includeFilter.trim(),
                                        exclude = excludeFilter.trim(),
                                        episodes = "new_only",
                                        startPaused = false,
                                        enabled = true
                                    )
                                )
                            }
                            persistConfig(feedConfig.copy(enabled = settings.autoDownloadEnabled || true, feeds = feedConfig.feeds + src, rules = rules))
                            newFeedUrl = ""
                            viewModel.showToast("RSS feed saved")
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Add", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = includeFilter,
                    onValueChange = {
                        includeFilter = it
                        val rule = com.maglev.engine.feeds.FeedRule("r_default", "Default rule", emptySet(), it.trim(), excludeFilter.trim(), "new_only", false, true)
                        persistConfig(feedConfig.copy(rules = listOf(rule)))
                    },
                    label = { Text("Include words", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = p.accent,
                        unfocusedBorderColor = p.borderSubtle,
                        focusedTextColor = p.textPrimary,
                        unfocusedTextColor = p.textPrimary
                    )
                )
                OutlinedTextField(
                    value = excludeFilter,
                    onValueChange = {
                        excludeFilter = it
                        val rule = com.maglev.engine.feeds.FeedRule("r_default", "Default rule", emptySet(), includeFilter.trim(), it.trim(), "new_only", false, true)
                        persistConfig(feedConfig.copy(rules = listOf(rule)))
                    },
                    label = { Text("Exclude words", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = p.accent,
                        unfocusedBorderColor = p.borderSubtle,
                        focusedTextColor = p.textPrimary,
                        unfocusedTextColor = p.textPrimary
                    )
                )
            }

            feedConfig.feeds.forEach { f ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.surface2).padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(f.url, color = p.textPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Remove feed",
                        tint = p.textSecondary,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(16.dp)
                            .clickable {
                                persistConfig(feedConfig.copy(feeds = feedConfig.feeds.filterNot { it.id == f.id }))
                            }
                    )
                }
            }

            if (feedConfig.feeds.isNotEmpty()) {
                Button(
                    onClick = {
                        com.example.download.UdmFeedScheduler.runNow(ctx)
                        feedStatus = com.maglev.engine.feeds.FeedStore.status(ctx)
                        viewModel.showToast("Checking RSS feeds in background...")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.accent),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text("Check RSS feeds now", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                feedStatus.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(err, color = p.danger, fontSize = 11.sp)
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
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Global HTTP requests", color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text("${settings.maxHttpRequests}", style = UdmMonoTextStyle, color = p.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = settings.maxHttpRequests.toFloat(),
                        onValueChange = { v ->
                            val nextGlobal = v.toInt().coerceIn(4, 32)
                            viewModel.updateSettings {
                                it.copy(
                                    maxHttpRequests = nextGlobal,
                                    maxHttpRequestsPerHost = it.maxHttpRequestsPerHost.coerceAtMost(nextGlobal)
                                )
                            }
                        },
                        valueRange = 4f..32f,
                        colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("HTTP requests per host", color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text("${settings.maxHttpRequestsPerHost}", style = UdmMonoTextStyle, color = p.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = settings.maxHttpRequestsPerHost.toFloat(),
                        onValueChange = { v ->
                            val maxHost = settings.maxHttpRequests.coerceAtMost(16)
                            viewModel.updateSettings {
                                it.copy(maxHttpRequestsPerHost = v.toInt().coerceIn(2, maxHost.coerceAtLeast(2)))
                            }
                        },
                        valueRange = 2f..16f,
                        colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
                    )
                }
            }
            Text(
                "After queue finishes",
                color = p.textSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 6.dp)
            )
            PostQueueAction.entries.chunked(2).forEach { rowActions ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowActions.forEach { action ->
                        val active = settings.postQueueAction == action
                        BentoCard(
                            shape = RoundedCornerShape(12.dp),
                            backgroundColor = if (active) p.accentSoft else p.surface,
                            borderColor = if (active) p.accent else p.borderSubtle,
                            onClick = { viewModel.updateSettings { it.copy(postQueueAction = action) } },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("post_queue_${action.name.lowercase()}")
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    action.label,
                                    color = if (active) p.textPrimary else p.textSecondary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
            Text(
                "FFmpeg engine & formats",
                color = p.textSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 6.dp)
            )
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                SwitchSettingRow(
                    title = "Enable FFmpeg protocols & remuxing",
                    subtitle = "RTMP, RTSP, Smooth Streaming, MKV/MOV/TS/MP3",
                    checked = settings.ffmpegEngineEnabled
                ) { v ->
                    viewModel.updateSettings { it.copy(ffmpegEngineEnabled = v) }
                }
            }
            val remuxContainers = listOf("auto", "mp4", "mkv", "mov", "ts")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                remuxContainers.forEach { fmt ->
                    val active = settings.defaultRemuxContainer.equals(fmt, ignoreCase = true)
                    BentoCard(
                        shape = RoundedCornerShape(10.dp),
                        backgroundColor = if (active) p.accentSoft else p.surface,
                        borderColor = if (active) p.accent else p.borderSubtle,
                        onClick = { viewModel.updateSettings { it.copy(defaultRemuxContainer = fmt) } },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("default_container_$fmt")
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (fmt == "auto") "Auto" else fmt.uppercase(),
                                style = UdmMonoTextStyle,
                                color = if (active) p.accent else p.textSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    }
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
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.heightIn(min = 48.dp)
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
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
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
