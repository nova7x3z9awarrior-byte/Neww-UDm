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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.UdmSettings
import com.example.ui.SettingsPage
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.UdmSwitch
import com.example.ui.theme.LocalUdmPalette
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

private val POPUP_POLICY_META = listOf(
    Triple(PopupPolicy.ASK_ME, "A card above the footer asks before a pop-up or redirect opens.", Icons.Rounded.Notifications),
    Triple(PopupPolicy.ALWAYS_BLOCK, "Pop-ups and ad redirects never open automatically.", Icons.Rounded.Shield),
    Triple(PopupPolicy.ALWAYS_ALLOW, "Pop-ups open in a new tab.", Icons.AutoMirrored.Rounded.OpenInNew)
)

@Composable
fun BrowserPopupsPage(
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onBack: () -> Unit
) {
    val p = LocalUdmPalette.current
    var expandAllowedSites by remember { mutableStateOf(false) }
    BackHandler { onBack() }

    val enabledListsCount = remember(settings.filterLists) { settings.filterLists.count { it.enabled } }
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
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.heightIn(min = 48.dp)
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
                        POPUP_POLICY_META.forEach { (policy, desc, icon) ->
                            val active = settings.popupPolicy == policy
                            BentoCard(
                                shape = RoundedCornerShape(16.dp),
                                backgroundColor = if (active) p.accentSoft else p.surface,
                                borderColor = if (active) p.accent else p.borderSubtle,
                                onClick = { viewModel.setPopupPolicy(policy) },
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
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.heightIn(min = 48.dp)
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
