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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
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
import androidx.compose.runtime.setValue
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.HistoryEntity
import com.example.data.preferences.AccentPreset
import com.example.data.preferences.CustomSearchEngine
import com.example.data.preferences.DownloadPageStyle
import com.example.data.preferences.NameLinesOption
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.SettingsRepository
import com.example.data.preferences.ThemeMode
import com.example.data.preferences.UdmSettings
import com.example.ui.SettingsPage
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.MainNavTab
import com.example.ui.components.UdmSwitch
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import com.example.ui.theme.accentColorsFor
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

@Composable
fun SettingsSubHeader(title: String, onBack: () -> Unit) {
    val p = LocalUdmPalette.current
    Column(modifier = Modifier.fillMaxWidth().background(p.canvas)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            BentoCard(
                shape = RoundedCornerShape(12.dp),
                onClick = onBack,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(38.dp)
                    .testTag("settings_back_btn")
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = p.textPrimary, modifier = Modifier.size(18.dp))
                }
            }
            Text(title, color = p.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(p.borderSubtle))
    }
}

@Composable
fun AppearanceSettingsPage(
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onBack: () -> Unit
) {
    val p = LocalUdmPalette.current
    BackHandler { onBack() }

    Column(modifier = Modifier.fillMaxSize()) {
        SettingsSubHeader("Appearance", onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Mode
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Mode")
                    BentoCard(shape = CircleShape) {
                        Row(modifier = Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            ThemeMode.entries.forEach { m ->
                                val active = settings.themeMode == m
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(CircleShape)
                                        .background(if (active) p.accent else Color.Transparent)
                                        .clickable { viewModel.updateSettings { it.copy(themeMode = m) } }
                                        .padding(vertical = 9.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(m.label, color = if (active) p.accentFg else p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                    Text("System follows your phone's dark or light setting.", color = p.textSecondary, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 4.dp))
                }
            }

            // 8 Accents
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Accent")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            AccentPreset.entries.chunked(4).forEach { rowPresets ->
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    rowPresets.forEach { preset ->
                                        val ac = accentColorsFor(preset)
                                        val active = settings.accentPreset == preset
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .clickable { viewModel.updateSettings { it.copy(accentPreset = preset) } }
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(44.dp)
                                                    .clip(RoundedCornerShape(16.dp))
                                                    .background(ac.hex)
                                                    .border(2.dp, if (active) p.textPrimary else Color.Transparent, RoundedCornerShape(16.dp)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                if (active) {
                                                    Icon(Icons.Rounded.Check, contentDescription = preset.label, tint = ac.fg, modifier = Modifier.size(20.dp))
                                                }
                                            }
                                            Text(preset.label, color = if (active) p.textPrimary else p.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Transfers layout
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Transfers")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val next = if (settings.downloadPageStyle == DownloadPageStyle.COMPACT) DownloadPageStyle.DETAILED else DownloadPageStyle.COMPACT
                                        viewModel.updateSettings { it.copy(downloadPageStyle = next) }
                                    }
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Download page", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    val sub = if (settings.downloadPageStyle == DownloadPageStyle.COMPACT) "Compact: speed and time left" else "Detailed: full size, speed and ETA"
                                    Text(sub, color = p.textSecondary, fontSize = 12.sp)
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(p.surface2)
                                        .border(1.dp, p.borderStrong, RoundedCornerShape(12.dp))
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(settings.downloadPageStyle.label, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }

                            HairlineDivider()

                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Transfer name lines", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    NameLinesOption.entries.forEach { opt ->
                                        val active = settings.nameLines == opt
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clip(CircleShape)
                                                .background(if (active) p.accentSoft else p.surface2)
                                                .border(1.dp, if (active) p.accent else p.borderSubtle, CircleShape)
                                                .clickable { viewModel.updateSettings { it.copy(nameLines = opt) } }
                                                .padding(horizontal = 14.dp, vertical = 7.dp)
                                        ) {
                                            Text(
                                                text = if (opt == NameLinesOption.FULL) "Full name" else opt.label,
                                                color = if (active) p.textPrimary else p.textSecondary,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                                Text("How many lines a long name can use on each card in Transfers. Full name shows all of it.", color = p.textSecondary, fontSize = 12.sp)
                            }

                            HairlineDivider()

                            SwitchSettingRow(
                                title = "Speed totals",
                                subtitle = "Shows total download speed above your transfers, with Pause all.",
                                checked = settings.speedTotals,
                                onToggle = { v -> viewModel.updateSettings { it.copy(speedTotals = v) } }
                            )

                            HairlineDivider()

                            SwitchSettingRow(
                                title = "Show file type icons in Transfers",
                                subtitle = "Show an icon for the kind of file on each download.",
                                checked = settings.showFileIcons,
                                onToggle = { v -> viewModel.updateSettings { it.copy(showFileIcons = v) } }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun BrowserSettingsPage(
    settings: UdmSettings,
    history: List<HistoryEntity>,
    viewModel: UdmViewModel,
    onBack: () -> Unit
) {
    val p = LocalUdmPalette.current
    var expandStartPage by remember { mutableStateOf(false) }
    var expandPrivacy by remember { mutableStateOf(false) }
    var expandHistory by remember { mutableStateOf(false) }

    BackHandler { onBack() }

    Column(modifier = Modifier.fillMaxSize()) {
        SettingsSubHeader("Browser", onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Browsing")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            NavSettingRow(
                                icon = Icons.Rounded.Settings,
                                title = "General",
                                subtitle = "${settings.searchEngine} · Text ${settings.textSizePct}% · Dark pages ${if (settings.darkPages) "on" else "off"}",
                                onClick = { viewModel.setSettingsPage(SettingsPage.BROWSER_GENERAL) }
                            )
                            HairlineDivider()
                            NavSettingRow(
                                icon = Icons.Rounded.GridView,
                                title = "Start page",
                                subtitle = settings.startPageMode,
                                onClick = { expandStartPage = !expandStartPage }
                            )
                            AnimatedVisibility(visible = expandStartPage) {
                                val opts = listOf("Often visited sites · Bookmarks", "Bookmarks only", "Blank page")
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(p.input)
                                        .padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    opts.forEach { o ->
                                        val active = settings.startPageMode == o
                                        BentoCard(
                                            shape = RoundedCornerShape(14.dp),
                                            backgroundColor = if (active) p.accentSoft else p.surface,
                                            borderColor = if (active) p.accent else p.borderSubtle,
                                            onClick = {
                                                viewModel.updateSettings { it.copy(startPageMode = o) }
                                                expandStartPage = false
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                Modifier.fillMaxWidth().padding(12.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(o, color = if (active) p.textPrimary else p.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                                if (active) Icon(Icons.Rounded.Check, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
                                            }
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
                    SectionLabel("Privacy and safety")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            NavSettingRow(
                                icon = Icons.Rounded.Lock,
                                title = "Privacy and site data",
                                subtitle = "Private browsing ${if (settings.privateBrowsingDefault) "on" else "off"} · History ${if (settings.saveHistory) "saved" else "off"}",
                                onClick = { expandPrivacy = !expandPrivacy }
                            )
                            AnimatedVisibility(visible = expandPrivacy) {
                                var pinInput by remember(expandPrivacy) { mutableStateOf("") }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(p.input)
                                        .padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.surface) {
                                        Column {
                                            SwitchSettingRow("Private browsing by default", null, settings.privateBrowsingDefault) { v ->
                                                viewModel.updateSettings { it.copy(privateBrowsingDefault = v) }
                                            }
                                            HairlineDivider()
                                            SwitchSettingRow("Save browsing history", null, settings.saveHistory) { v ->
                                                viewModel.updateSettings { it.copy(saveHistory = v) }
                                            }
                                        }
                                    }
                                    OutlinedTextField(
                                        value = pinInput,
                                        onValueChange = { pinInput = it },
                                        label = { Text("Set new Vault PIN (use Remove PIN to clear)", fontSize = 12.sp) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = p.accent,
                                            unfocusedBorderColor = p.borderSubtle,
                                            focusedTextColor = p.textPrimary,
                                            unfocusedTextColor = p.textPrimary
                                        )
                                    )
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = {
                                                viewModel.updateVaultPin(pinInput)
                                                pinInput = ""
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Save PIN", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                        if (settings.vaultPin.isNotBlank()) {
                                            Button(
                                                onClick = {
                                                    pinInput = ""
                                                    viewModel.updateVaultPin("")
                                                },
                                                colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                                                shape = RoundedCornerShape(12.dp),
                                                modifier = Modifier.weight(1f)
                                            ) { Text("Remove PIN", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                                        }
                                    }
                                }
                            }
                            HairlineDivider()
                            NavSettingRow(
                                icon = Icons.Rounded.Shield,
                                title = "Pop-ups and redirects",
                                subtitle = "${if (settings.adBlocking) "Ads blocked" else "Ads allowed"} · Redirects: ${settings.redirectProtectionMode.label} · Pop-ups: ${settings.popupPolicy.label}",
                                onClick = { viewModel.setSettingsPage(SettingsPage.BROWSER_POPUPS) }
                            )
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Your pages")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            NavSettingRow(
                                icon = Icons.Rounded.BookmarkBorder,
                                title = "Bookmarks",
                                subtitle = "",
                                onClick = { viewModel.openBookmarksStartPage() }
                            )
                            HairlineDivider()
                            NavSettingRow(
                                icon = Icons.Rounded.History,
                                title = "History",
                                subtitle = if (history.isEmpty()) "" else "${history.size} visited pages",
                                onClick = { expandHistory = !expandHistory }
                            )
                            AnimatedVisibility(visible = expandHistory) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(p.input)
                                        .padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (history.isEmpty()) {
                                        Text("No browsing history yet.", color = p.textSecondary, fontSize = 12.sp)
                                    } else {
                                        history.take(15).forEach { h ->
                                            BentoCard(shape = RoundedCornerShape(12.dp), backgroundColor = p.surface) {
                                                Column(Modifier.fillMaxWidth().padding(10.dp)) {
                                                    Text(h.title, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    Text(h.url, style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                        }
                                        Button(
                                            onClick = { viewModel.clearHistory(); expandHistory = false },
                                            colors = ButtonDefaults.buttonColors(containerColor = p.dangerBg, contentColor = p.danger),
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text("Clear history", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("More")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        NavSettingRow(
                            icon = Icons.Rounded.Tune,
                            title = "More",
                            subtitle = "",
                            onClick = { viewModel.setSettingsPage(SettingsPage.BROWSER_MORE) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun BrowserGeneralPage(
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onBack: () -> Unit
) {
    val p = LocalUdmPalette.current
    var showAddEngine by remember { mutableStateOf(false) }
    val engines = listOf(
        CustomSearchEngine("Google", "www.google.com"),
        CustomSearchEngine("Brave", "search.brave.com"),
        CustomSearchEngine("Bing", "www.bing.com"),
        CustomSearchEngine("DuckDuckGo", "html.duckduckgo.com")
    ) + settings.customSearchEngines

    val sizes = listOf(80, 90, 100, 115, 130, 150, 175, 200)
    BackHandler { onBack() }

    Column(modifier = Modifier.fillMaxSize()) {
        SettingsSubHeader("General", onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Search engine")
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        engines.forEach { eng ->
                            val active = settings.searchEngine == eng.name
                            val isCustom = settings.customSearchEngines.any { it.name == eng.name && it.urlTemplate == eng.urlTemplate }
                            BentoCard(
                                shape = RoundedCornerShape(16.dp),
                                backgroundColor = if (active) p.accentSoft else p.surface,
                                borderColor = if (active) p.accent else p.borderSubtle,
                                onClick = { viewModel.updateSettings { it.copy(searchEngine = eng.name) } },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.weight(1f)) {
                                        Box(
                                            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(p.surface2),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(Icons.Rounded.Search, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(16.dp))
                                        }
                                        Column {
                                            Text(eng.name, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                            Text(eng.urlTemplate, style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp)
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (isCustom) {
                                            IconButton(
                                                onClick = {
                                                    viewModel.updateSettings { s ->
                                                        val remaining = s.customSearchEngines.filterNot { it.name == eng.name }
                                                        val nextActive = if (s.searchEngine == eng.name) "Google" else s.searchEngine
                                                        s.copy(customSearchEngines = remaining, searchEngine = nextActive)
                                                    }
                                                }
                                            ) {
                                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete search engine", tint = p.textSecondary, modifier = Modifier.size(18.dp))
                                            }
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(20.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .border(1.5.dp, if (active) p.accent else p.borderStrong, RoundedCornerShape(6.dp)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (active) {
                                                Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(p.accent))
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        BentoCard(
                            shape = RoundedCornerShape(16.dp),
                            onClick = { showAddEngine = !showAddEngine },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Box(
                                            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(p.surface2),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(Icons.Rounded.Add, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp))
                                        }
                                        Column {
                                            Text("Add search engine", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                            Text("Use a site such as SearXNG or Kagi.", color = p.textSecondary, fontSize = 12.sp)
                                        }
                                    }
                                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp))
                                }
                                AnimatedVisibility(visible = showAddEngine) {
                                    var name by remember { mutableStateOf("") }
                                    var url by remember { mutableStateOf("") }
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(p.input)
                                            .padding(14.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedTextField(
                                            value = name, onValueChange = { name = it }, label = { Text("Name (e.g. Kagi)", fontSize = 12.sp) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                                        )
                                        OutlinedTextField(
                                            value = url, onValueChange = { url = it }, label = { Text("kagi.com/search?q=%s", fontSize = 12.sp) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                                        )
                                        Button(
                                            onClick = {
                                                val cleanName = name.trim()
                                                val cleanUrl = url.trim()
                                                val alreadyExists = engines.any { it.name.equals(cleanName, ignoreCase = true) }
                                                if (cleanName.isNotBlank() && cleanUrl.isNotBlank() && !alreadyExists) {
                                                    viewModel.updateSettings {
                                                        it.copy(
                                                            customSearchEngines = it.customSearchEngines + CustomSearchEngine(cleanName, cleanUrl),
                                                            searchEngine = cleanName
                                                        )
                                                    }
                                                    showAddEngine = false
                                                }
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text("Add engine", fontWeight = FontWeight.Bold) }
                                    }
                                }
                            }
                        }
                    }
                    Text("Used when you type words instead of an address.", color = p.textSecondary, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 4.dp))
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Text size")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Text size", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Text("${settings.textSizePct}%", style = UdmMonoTextStyle, color = p.accent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            }
                            Slider(
                                value = settings.textSizePct.toFloat(),
                                onValueChange = { v -> viewModel.updateSettings { it.copy(textSizePct = (v.toInt() / 5) * 5) } },
                                valueRange = 80f..200f,
                                colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
                            )
                            sizes.chunked(4).forEach { rowSizes ->
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    rowSizes.forEach { sz ->
                                        val active = settings.textSizePct == sz
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .minimumInteractiveComponentSize()
                                                .clip(CircleShape)
                                                .background(if (active) p.accentSoft else p.surface2)
                                                .border(1.dp, if (active) p.accent else p.borderSubtle, CircleShape)
                                                .clickable { viewModel.updateSettings { it.copy(textSizePct = sz) } }
                                                .padding(vertical = 7.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text("$sz%", style = UdmMonoTextStyle, color = if (active) p.textPrimary else p.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                            Text(
                                text = "The quick brown fox jumps over the lazy dog.",
                                color = p.textSecondary,
                                fontSize = (13f * (settings.textSizePct / 100f)).sp
                            )
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Pages")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            SwitchSettingRow(
                                title = "Dark pages",
                                subtitle = "Darken pages that only have a light look, when UDM is dark.",
                                checked = settings.darkPages,
                                onToggle = { v -> viewModel.updateSettings { it.copy(darkPages = v) } }
                            )
                            HairlineDivider()
                            SwitchSettingRow(
                                title = "Desktop site by default",
                                subtitle = "Ask sites for their desktop version by default.",
                                checked = settings.desktopSiteByDefault,
                                onToggle = { v -> viewModel.updateSettings { it.copy(desktopSiteByDefault = v) } }
                            )
                        }
                    }
                }
            }
        }
    }

}

@Composable
fun BrowserPopupsPage(
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onBack: () -> Unit
) {
    val p = LocalUdmPalette.current
    var expandAllowedSites by remember { mutableStateOf(false) }
    BackHandler { onBack() }

    val enabledListsCount = settings.filterLists.count { it.enabled }
    val activeRulesLabel = remember(settings.filterLists) {
        NumberFormat.getIntegerInstance().format(viewModel.adBlockEngine.activeRuleCount(settings.filterLists))
    }
    val redirectRulesCount = remember(
        settings.allowedRedirectPairs,
        settings.blockedRedirectPairs,
        settings.allowedRedirectDomains,
        settings.blockedRedirectDomains
    ) {
        settings.allowedRedirectPairs.values.sumOf { it.size } +
            settings.blockedRedirectPairs.values.sumOf { it.size } +
            settings.allowedRedirectDomains.size +
            settings.blockedRedirectDomains.size
    }

    val policies = listOf(
        Triple(PopupPolicy.ASK_ME, "A card above the footer asks before a pop-up or redirect opens.", Icons.Rounded.Notifications),
        Triple(PopupPolicy.ALWAYS_BLOCK, "Pop-ups and ad redirects never open automatically.", Icons.Rounded.Shield),
        Triple(PopupPolicy.ALWAYS_ALLOW, "Pop-ups open in a new tab.", Icons.AutoMirrored.Rounded.OpenInNew)
    )

    Column(modifier = Modifier.fillMaxSize()) {
        SettingsSubHeader("Ads and pop-ups", onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Protection mode")
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ProtectionMode.entries.forEach { mode ->
                            val active = settings.protectionMode == mode
                            BentoCard(
                                shape = RoundedCornerShape(16.dp),
                                backgroundColor = if (active) p.accentSoft else p.surface,
                                borderColor = if (active) p.accent else p.borderSubtle,
                                onClick = { viewModel.setProtectionMode(mode) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("protection_mode_${mode.name.lowercase()}")
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Box(
                                            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(p.surface2),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Shield,
                                                contentDescription = null,
                                                tint = if (active) p.accent else p.textSecondary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        Column {
                                            Text(mode.label, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                            Text(mode.description, color = p.textSecondary, fontSize = 12.sp)
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(20.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .border(1.5.dp, if (active) p.accent else p.borderStrong, RoundedCornerShape(6.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (active) Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(p.accent))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Redirect protection")
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        RedirectProtectionMode.entries.forEach { rMode ->
                            val active = settings.redirectProtectionMode == rMode
                            BentoCard(
                                shape = RoundedCornerShape(16.dp),
                                backgroundColor = if (active) p.accentSoft else p.surface,
                                borderColor = if (active) p.accent else p.borderSubtle,
                                onClick = { viewModel.setRedirectProtectionMode(rMode) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("redirect_mode_${rMode.name.lowercase()}")
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Box(
                                            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(p.surface2),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                                contentDescription = null,
                                                tint = if (active) p.accent else p.textSecondary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        Column {
                                            Text(rMode.label, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                            Text(rMode.description, color = p.textSecondary, fontSize = 12.sp)
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(20.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .border(1.5.dp, if (active) p.accent else p.borderStrong, RoundedCornerShape(6.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (active) Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(p.accent))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Ads & exceptions")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            SwitchSettingRow(
                                title = "Ad blocking",
                                subtitle = "Blocks ads, pop-unders, and trackers on the pages you open.",
                                checked = settings.adBlocking && settings.protectionMode != ProtectionMode.DISABLED,
                                onToggle = { v ->
                                    viewModel.setProtectionMode(if (v) ProtectionMode.STANDARD else ProtectionMode.DISABLED)
                                }
                            )
                            HairlineDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { viewModel.setSettingsPage(SettingsPage.BROWSER_FILTER_LISTS) }
                                    .padding(16.dp)
                                    .testTag("setting_filter_lists_row"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text("Filter lists", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    Text(
                                        text = "$enabledListsCount of ${settings.filterLists.size} built-in lists · $activeRulesLabel active rules",
                                        color = p.textSecondary,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp))
                            }
                            HairlineDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { expandAllowedSites = !expandAllowedSites }
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Allowed sites", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(if (settings.allowedSites.isEmpty()) "None" else settings.allowedSites.size.toString(), color = p.textSecondary, fontSize = 12.sp)
                                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp))
                                }
                            }
                            AnimatedVisibility(visible = expandAllowedSites) {
                                var newSite by remember { mutableStateOf("") }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(p.input)
                                        .padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedTextField(
                                            value = newSite, onValueChange = { newSite = it }, placeholder = { Text("example.com", fontSize = 12.sp) },
                                            singleLine = true, modifier = Modifier.weight(1f),
                                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                                        )
                                        Button(
                                            onClick = {
                                                if (newSite.isNotBlank()) {
                                                    viewModel.addAllowedSite(newSite)
                                                    newSite = ""
                                                }
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                            shape = RoundedCornerShape(12.dp)
                                        ) { Text("Add", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                    }
                                    if (settings.allowedSites.isEmpty()) {
                                        Text("No allowed sites", color = p.textSecondary, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp))
                                    } else {
                                        settings.allowedSites.forEach { site ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.surface2).padding(horizontal = 12.dp, vertical = 6.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(site, color = p.textPrimary, fontSize = 12.sp)
                                                Icon(
                                                    Icons.Rounded.Close,
                                                    contentDescription = "Remove",
                                                    tint = p.textSecondary,
                                                    modifier = Modifier
                                                        .minimumInteractiveComponentSize()
                                                        .size(16.dp)
                                                        .clickable { viewModel.removeAllowedSite(site) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            HairlineDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { viewModel.setSettingsPage(SettingsPage.BROWSER_REDIRECT_RULES) }
                                    .padding(16.dp)
                                    .testTag("setting_allowed_redirects_row"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text("Redirect rules (Allow & Block)", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    Text("Manage allowed and blocked redirect domains", color = p.textSecondary, fontSize = 12.sp)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(if (redirectRulesCount == 0) "None" else redirectRulesCount.toString(), color = p.textSecondary, fontSize = 12.sp)
                                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp))
                                }
                            }
                            HairlineDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { viewModel.resetAdBlockingDefaults() }
                                    .padding(16.dp)
                                    .testTag("reset_adblock_defaults_btn"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text("Reset to defaults", color = p.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                    Text("Restore Standard mode, all ${settings.filterLists.size} filter lists, and Ask me pop-ups", color = p.textSecondary, fontSize = 12.sp)
                                }
                                Icon(Icons.Rounded.Refresh, contentDescription = "Reset ad-blocking defaults", tint = p.accent, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                    Text("Turn blocking off for one site from the page's ⋮ menu.", color = p.textSecondary, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 4.dp))
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Pop-up policy")
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        policies.forEach { (policy, desc, icon) ->
                            val active = settings.popupPolicy == policy
                            BentoCard(
                                shape = RoundedCornerShape(16.dp),
                                backgroundColor = if (active) p.accentSoft else p.surface,
                                borderColor = if (active) p.accent else p.borderSubtle,
                                onClick = {
                                    viewModel.setPopupPolicy(policy)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.weight(1f)) {
                                        Box(
                                            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(p.surface2),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(icon, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(16.dp))
                                        }
                                        Column {
                                            Text(policy.label, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                            Text(desc, color = p.textSecondary, fontSize = 12.sp)
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(20.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .border(1.5.dp, if (active) p.accent else p.borderStrong, RoundedCornerShape(6.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (active) Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(p.accent))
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
fun FilterListsPage(
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onBack: () -> Unit
) {
    val p = LocalUdmPalette.current
    val numberFmt = remember { NumberFormat.getIntegerInstance() }
    val updateState by viewModel.filterUpdateState.collectAsStateWithLifecycle()
    BackHandler { onBack() }

    Column(modifier = Modifier.fillMaxSize()) {
        SettingsSubHeader("Filter lists", onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                BentoCard(shape = RoundedCornerShape(20.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).padding(end = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = "Offline filter cache",
                                color = p.textPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            val dateLabel = if (updateState.lastUpdatedMs > 0L) {
                                "${updateState.statusText} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(updateState.lastUpdatedMs))}"
                            } else {
                                updateState.statusText
                            }
                            Text(
                                text = dateLabel,
                                color = p.textSecondary,
                                fontSize = 11.sp
                            )
                        }
                        Button(
                            onClick = { viewModel.refreshFilterListsNow() },
                            enabled = !updateState.isUpdating,
                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = if (updateState.isUpdating) "Syncing..." else "Update",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
            item {
                SectionLabel("Built in")
            }
            item {
                BentoCard(shape = RoundedCornerShape(24.dp)) {
                    Column {
                        settings.filterLists.forEachIndexed { idx, item ->
                            if (idx > 0) HairlineDivider()
                            val countLabel = remember(item.id, updateState.lastUpdatedMs) {
                                numberFmt.format(viewModel.adBlockEngine.ruleCountFor(item.id))
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { viewModel.toggleFilterList(item.id) }
                                    .padding(horizontal = 16.dp, vertical = 14.dp)
                                    .testTag("filter_list_row_${item.id}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 14.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Text(
                                        text = item.name,
                                        color = p.textPrimary,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = item.description,
                                        color = p.textSecondary,
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp
                                    )
                                    Text(
                                        text = "$countLabel rules · ${if (item.enabled) "Active" else "Off"}",
                                        color = if (item.enabled) p.textSecondary else p.textSecondary.copy(alpha = 0.65f),
                                        fontSize = 11.sp
                                    )
                                }
                                UdmSwitch(
                                    checked = item.enabled,
                                    onCheckedChange = { viewModel.toggleFilterList(item.id) },
                                    contentDesc = item.name
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BrowserMorePage(
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onBack: () -> Unit
) {
    val p = LocalUdmPalette.current
    val sizePresets = listOf("256 KB", "512 KB", "1 MB", "2 MB", "5 MB", "10 MB", "25 MB", "50 MB", "Custom")
    val cats = listOf("Video", "All", "Image", "Audio")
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
                                    sizePresets.forEach { sz ->
                                        val isCustomActive = sz == "Custom" && !sizePresets.dropLast(1).contains(settings.minVideoFileSizeLabel)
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
                                            shape = RoundedCornerShape(12.dp)
                                        ) { Text("Save", fontWeight = FontWeight.Bold) }
                                    }
                                }
                            }
                            HairlineDivider()
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Default category in Files", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Text("Initial filter selected when opening detected page files.", color = p.textSecondary, fontSize = 12.sp)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    cats.forEach { c ->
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

@Composable
fun SectionLabel(text: String) {
    val p = LocalUdmPalette.current
    Text(
        text = text,
        color = p.textSecondary,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = 4.dp)
    )
}

@Composable
fun SwitchSettingRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val p = LocalUdmPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggle(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, color = p.textSecondary, fontSize = 12.sp)
            }
        }
        UdmSwitch(checked = checked, onCheckedChange = onToggle, contentDesc = title)
    }
}

@Composable
fun NavSettingRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val p = LocalUdmPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(p.surface2),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (subtitle.isNotBlank()) {
                    Text(subtitle, color = p.textSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp))
    }
}
