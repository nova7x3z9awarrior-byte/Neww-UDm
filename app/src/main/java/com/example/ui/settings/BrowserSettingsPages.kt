package com.example.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Lock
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.HistoryEntity
import com.example.data.preferences.CustomSearchEngine
import com.example.data.preferences.UdmSettings
import com.example.ui.SettingsPage
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle

private val BUILTIN_SEARCH_ENGINES = listOf(
    CustomSearchEngine("Google", "www.google.com"),
    CustomSearchEngine("Brave", "search.brave.com"),
    CustomSearchEngine("Bing", "www.bing.com"),
    CustomSearchEngine("DuckDuckGo", "html.duckduckgo.com")
)

private val TEXT_SIZE_PRESETS = listOf(80, 90, 100, 115, 130, 150, 175, 200)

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
    var showClearHistoryConfirm by remember { mutableStateOf(false) }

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
                                var currentPinInput by remember(expandPrivacy) { mutableStateOf("") }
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
                                    if (settings.vaultPin.isNotBlank()) {
                                        OutlinedTextField(
                                            value = currentPinInput,
                                            onValueChange = { currentPinInput = it },
                                            label = { Text("Current Vault PIN", fontSize = 12.sp) },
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
                                    }
                                    OutlinedTextField(
                                        value = pinInput,
                                        onValueChange = { pinInput = it },
                                        label = { Text("Set new Vault PIN", fontSize = 12.sp) },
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
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = {
                                                if (pinInput.trim().isEmpty()) {
                                                    viewModel.showToast("Enter a PIN or use Remove PIN")
                                                } else if (viewModel.updateVaultPin(pinInput, currentPinInput)) {
                                                    pinInput = ""
                                                    currentPinInput = ""
                                                }
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                        ) { Text("Save PIN", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                        if (settings.vaultPin.isNotBlank()) {
                                            Button(
                                                onClick = {
                                                    if (viewModel.updateVaultPin("", currentPinInput)) {
                                                        pinInput = ""
                                                        currentPinInput = ""
                                                    }
                                                },
                                                colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                                                shape = RoundedCornerShape(12.dp),
                                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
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
                                            onClick = { showClearHistoryConfirm = true },
                                            colors = ButtonDefaults.buttonColors(containerColor = p.dangerBg, contentColor = p.danger),
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        ) { Text("Clear history", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                        if (showClearHistoryConfirm) {
                                            com.example.ui.components.ConfirmDestructiveDialog(
                                                title = "Clear browsing history?",
                                                message = "This will permanently delete all ${history.size} visited page entries.",
                                                confirmLabel = "Delete",
                                                cancelLabel = "Cancel",
                                                onConfirm = {
                                                    showClearHistoryConfirm = false
                                                    viewModel.clearHistory()
                                                    expandHistory = false
                                                },
                                                onDismiss = { showClearHistoryConfirm = false }
                                            )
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
    val engines = remember(settings.customSearchEngines) { BUILTIN_SEARCH_ENGINES + settings.customSearchEngines }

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
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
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
                            TEXT_SIZE_PRESETS.chunked(4).forEach { rowSizes ->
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
