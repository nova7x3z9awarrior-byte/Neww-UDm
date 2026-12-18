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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.preferences.UdmSettings
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle

private data class RedirectRuleEntry(
    val source: String,
    val target: String,
    val isAllowed: Boolean
) {
    val key: String get() = "${if (isAllowed) "A" else "B"}|$source|$target"
}

@Composable
fun RedirectRulesPage(
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onBack: () -> Unit
) {
    val p = LocalUdmPalette.current
    var filterTab by remember { mutableStateOf("All") }
    var showAddForm by remember { mutableStateOf(false) }
    var newSource by remember { mutableStateOf("") }
    var newTarget by remember { mutableStateOf("") }
    var newAllow by remember { mutableStateOf(false) }
    var addError by remember { mutableStateOf(false) }
    var editingKey by remember { mutableStateOf<String?>(null) }

    BackHandler { onBack() }

    val allRules = remember(
        settings.allowedRedirectDomains,
        settings.blockedRedirectDomains,
        settings.allowedRedirectPairs,
        settings.blockedRedirectPairs
    ) {
        buildList {
            settings.allowedRedirectDomains.forEach { d ->
                add(RedirectRuleEntry("*", d, isAllowed = true))
            }
            settings.allowedRedirectPairs.forEach { (src, targets) ->
                targets.forEach { dst -> add(RedirectRuleEntry(src, dst, isAllowed = true)) }
            }
            settings.blockedRedirectDomains.forEach { d ->
                add(RedirectRuleEntry("*", d, isAllowed = false))
            }
            settings.blockedRedirectPairs.forEach { (src, targets) ->
                targets.forEach { dst -> add(RedirectRuleEntry(src, dst, isAllowed = false)) }
            }
        }
    }

    val visibleRules = remember(allRules, filterTab) {
        when (filterTab) {
            "Allowed" -> allRules.filter { it.isAllowed }
            "Blocked" -> allRules.filter { !it.isAllowed }
            else -> allRules
        }
    }

    val allowedCount = remember(allRules) { allRules.count { it.isAllowed } }
    val blockedCount = remember(allRules) { allRules.count { !it.isAllowed } }

    Column(modifier = Modifier.fillMaxSize()) {
        SettingsSubHeader("Redirect rules", onBack)

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                BentoCard(shape = CircleShape) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(
                            "All" to allRules.size,
                            "Allowed" to allowedCount,
                            "Blocked" to blockedCount
                        ).forEach { (label, count) ->
                            val active = filterTab == label
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .minimumInteractiveComponentSize()
                                    .clip(CircleShape)
                                    .background(if (active) p.accent else Color.Transparent)
                                    .clickable { filterTab = label }
                                    .padding(vertical = 8.dp)
                                    .testTag("redirect_rules_tab_${label.lowercase()}"),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "$label ($count)",
                                    color = if (active) p.accentFg else p.textSecondary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            item {
                BentoCard(shape = RoundedCornerShape(18.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showAddForm = !showAddForm }
                                .padding(horizontal = 16.dp, vertical = 14.dp)
                                .testTag("redirect_rules_add_toggle"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null, tint = p.accent, modifier = Modifier.size(18.dp))
                                Column {
                                    Text("Add domain or rule", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                    Text("Auto-allow or auto-block silently without pop-ups", color = p.textSecondary, fontSize = 11.sp)
                                }
                            }
                        }

                        AnimatedVisibility(visible = showAddForm) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedTextField(
                                    value = newTarget,
                                    onValueChange = { newTarget = it; addError = false },
                                    label = { Text("Destination domain (e.g. ads.example.com)", fontSize = 12.sp) },
                                    isError = addError,
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("redirect_rule_target_input"),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = p.accent,
                                        unfocusedBorderColor = p.borderSubtle,
                                        focusedTextColor = p.textPrimary,
                                        unfocusedTextColor = p.textPrimary
                                    )
                                )
                                OutlinedTextField(
                                    value = newSource,
                                    onValueChange = { newSource = it },
                                    label = { Text("Source site (optional, * for any site)", fontSize = 12.sp) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("redirect_rule_source_input"),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = p.accent,
                                        unfocusedBorderColor = p.borderSubtle,
                                        focusedTextColor = p.textPrimary,
                                        unfocusedTextColor = p.textPrimary
                                    )
                                )
                                if (addError) {
                                    Text("Enter a valid domain like example.com", color = p.danger, fontSize = 11.sp)
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    listOf(false to "Block silently", true to "Always allow").forEach { (allowOpt, label) ->
                                        val selected = newAllow == allowOpt
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .minimumInteractiveComponentSize()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(
                                                    when {
                                                        selected && allowOpt -> p.accentSoft
                                                        selected && !allowOpt -> p.dangerBg
                                                        else -> p.surface2
                                                    }
                                                )
                                                .border(
                                                    1.dp,
                                                    when {
                                                        selected && allowOpt -> p.accent
                                                        selected && !allowOpt -> p.danger
                                                        else -> p.borderSubtle
                                                    },
                                                    RoundedCornerShape(12.dp)
                                                )
                                                .clickable { newAllow = allowOpt }
                                                .padding(vertical = 10.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = label,
                                                color = when {
                                                    selected && allowOpt -> p.accent
                                                    selected && !allowOpt -> p.danger
                                                    else -> p.textSecondary
                                                },
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            showAddForm = false
                                            addError = false
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Cancel", fontSize = 12.sp, color = p.textSecondary) }
                                    Button(
                                        onClick = {
                                            val ok = viewModel.addRedirectRule(newSource, newTarget, newAllow)
                                            if (ok) {
                                                newSource = ""
                                                newTarget = ""
                                                addError = false
                                                showAddForm = false
                                            } else {
                                                addError = true
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("redirect_rule_save_btn")
                                    ) { Text("Save rule", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                }
                            }
                        }
                    }
                }
            }

            if (visibleRules.isEmpty()) {
                item {
                    BentoCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Rounded.Shield, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(22.dp))
                            Text("No saved rules in this view", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "When you tap Allow or Block on a redirect alert, or add one above, it is remembered here.",
                                color = p.textSecondary,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            } else {
                items(visibleRules, key = { it.key }) { rule ->
                    val isEditing = editingKey == rule.key
                    var editSrc by remember(rule.key, isEditing) { mutableStateOf(rule.source) }
                    var editDst by remember(rule.key, isEditing) { mutableStateOf(rule.target) }
                    var editAllow by remember(rule.key, isEditing) { mutableStateOf(rule.isAllowed) }
                    var editErr by remember(rule.key, isEditing) { mutableStateOf(false) }

                    BentoCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(if (rule.isAllowed) p.accentSoft else p.dangerBg)
                                            .border(
                                                1.dp,
                                                if (rule.isAllowed) p.accent.copy(alpha = 0.55f) else p.dangerBorder,
                                                CircleShape
                                            )
                                            .padding(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = if (rule.isAllowed) "ALLOWED" else "BLOCKED",
                                            color = if (rule.isAllowed) p.accent else p.danger,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    Text(
                                        text = if (rule.source == "*") "Any site → ${rule.target}" else "${rule.source} → ${rule.target}",
                                        style = UdmMonoTextStyle,
                                        color = p.textPrimary,
                                        fontSize = 12.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = {
                                            viewModel.toggleRedirectRuleDisposition(rule.source, rule.target, rule.isAllowed)
                                            if (isEditing) editingKey = null
                                        }
                                    ) {
                                        Icon(
                                            Icons.Rounded.SwapHoriz,
                                            contentDescription = if (rule.isAllowed) "Switch to Blocked" else "Switch to Allowed",
                                            tint = p.accent,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            editingKey = if (isEditing) null else rule.key
                                        }
                                    ) {
                                        Icon(
                                            Icons.Rounded.Edit,
                                            contentDescription = "Edit rule",
                                            tint = p.textSecondary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            viewModel.removeRedirectRule(rule.source, rule.target, rule.isAllowed)
                                            if (isEditing) editingKey = null
                                        }
                                    ) {
                                        Icon(
                                            Icons.Rounded.DeleteOutline,
                                            contentDescription = "Delete rule",
                                            tint = p.danger,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }

                            AnimatedVisibility(visible = isEditing) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = editDst,
                                        onValueChange = { editDst = it; editErr = false },
                                        label = { Text("Destination domain", fontSize = 11.sp) },
                                        isError = editErr,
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
                                        value = editSrc,
                                        onValueChange = { editSrc = it },
                                        label = { Text("Source domain (* for any)", fontSize = 11.sp) },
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
                                        OutlinedButton(
                                            onClick = { editAllow = !editAllow },
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text(
                                                text = if (editAllow) "Mode: Allow" else "Mode: Block",
                                                color = if (editAllow) p.accent else p.danger,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                val ok = viewModel.updateRedirectRule(
                                                    oldSource = rule.source,
                                                    oldTarget = rule.target,
                                                    oldAllowed = rule.isAllowed,
                                                    newSourceInput = editSrc,
                                                    newTargetInput = editDst,
                                                    newAllowed = editAllow
                                                )
                                                if (ok) editingKey = null else editErr = true
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Update", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                    }
                                }
                            }
                        }
                    }
                }

                item {
                    Button(
                        onClick = { viewModel.clearAllowedRedirectPairs() },
                        colors = ButtonDefaults.buttonColors(containerColor = p.dangerBg, contentColor = p.danger),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("clear_all_redirect_rules_btn")
                    ) {
                        Text("Clear all redirect rules", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
