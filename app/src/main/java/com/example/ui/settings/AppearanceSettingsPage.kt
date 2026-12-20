package com.example.ui.settings

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.preferences.AccentPreset
import com.example.data.preferences.DownloadPageStyle
import com.example.data.preferences.NameLinesOption
import com.example.data.preferences.ThemeMode
import com.example.data.preferences.UdmSettings
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.accentColorsFor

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

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Transfers")
                    BentoCard(shape = RoundedCornerShape(24.dp)) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val next = if (settings.downloadPageStyle == DownloadPageStyle.COMPACT) {
                                            DownloadPageStyle.DETAILED
                                        } else {
                                            DownloadPageStyle.COMPACT
                                        }
                                        viewModel.updateSettings { it.copy(downloadPageStyle = next) }
                                    }
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Download page", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    val sub = if (settings.downloadPageStyle == DownloadPageStyle.COMPACT) {
                                        "Compact: speed and time left"
                                    } else {
                                        "Detailed: full size, speed and ETA"
                                    }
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
