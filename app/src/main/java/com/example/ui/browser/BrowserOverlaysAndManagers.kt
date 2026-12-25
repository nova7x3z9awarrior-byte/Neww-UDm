package com.example.ui.browser

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GppBad
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.TimerOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.WifiOff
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.browser.BrowserPageError
import com.example.browser.EffectiveSiteProtection
import com.example.browser.ProtectionCategoryCounts
import com.example.browser.ProtectionStatsSnapshot
import com.example.browser.TempAllowGrant
import com.example.data.local.BookmarkEntity
import com.example.data.local.BookmarkFolderEntity
import com.example.data.preferences.ProtectionMode
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.UdmSwitch
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import java.util.Locale

@Composable
internal fun BrowserPageErrorOverlay(
    error: BrowserPageError,
    canGoBack: Boolean,
    onRetry: () -> Unit,
    onGoBack: () -> Unit,
    onOpenStartPage: () -> Unit
) {
    val p = LocalUdmPalette.current
    var showCertDetails by remember(error) { mutableStateOf(false) }
    val isSsl = error is BrowserPageError.SslCertificateError
    val icon = when (error) {
        is BrowserPageError.NoInternet -> Icons.Rounded.WifiOff
        is BrowserPageError.DnsFailure -> Icons.Rounded.Dns
        is BrowserPageError.Timeout -> Icons.Rounded.TimerOff
        is BrowserPageError.InvalidUrl -> Icons.Rounded.LinkOff
        is BrowserPageError.SslCertificateError -> Icons.Rounded.GppBad
        is BrowserPageError.RendererCrash -> Icons.Rounded.WarningAmber
        is BrowserPageError.ConnectionFailed -> Icons.Rounded.CloudOff
    }
    val tint = if (isSsl || error is BrowserPageError.RendererCrash) p.danger else p.accent
    val badgeBg = if (isSsl || error is BrowserPageError.RendererCrash) p.dangerBg else p.accentSoft
    val badgeBorder = if (isSsl || error is BrowserPageError.RendererCrash) p.dangerBorder else p.accent.copy(alpha = 0.45f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.canvas)
            .verticalScroll(rememberScrollState())
            .padding(24.dp)
            .testTag("browser_error_overlay"),
        contentAlignment = Alignment.Center
    ) {
        BentoCard(
            shape = RoundedCornerShape(24.dp),
            backgroundColor = p.surface,
            borderColor = if (isSsl) p.dangerBorder else p.borderSubtle,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 440.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(badgeBg)
                        .border(1.dp, badgeBorder, RoundedCornerShape(16.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(icon, contentDescription = error.title, tint = tint, modifier = Modifier.size(28.dp))
                }
                Text(
                    text = error.title,
                    color = p.textPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = error.description,
                    color = p.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    textAlign = TextAlign.Center
                )
                if (error.url.isNotBlank()) {
                    Text(
                        text = error.url,
                        style = UdmMonoTextStyle,
                        color = p.textSecondary,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(p.input)
                            .border(1.dp, p.borderSubtle, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
                if (error is BrowserPageError.SslCertificateError) {
                    Text(
                        text = "Connection blocked for security. Unsafe TLS certificates are never bypassed automatically.",
                        color = p.danger,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center
                    )
                    OutlinedButton(
                        onClick = { showCertDetails = !showCertDetails },
                        border = BorderStroke(1.dp, p.borderSubtle),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("ssl_details_toggle_btn")
                    ) {
                        Text(
                            text = if (showCertDetails) "Hide Certificate Details" else "View Certificate Details",
                            color = p.textPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    AnimatedVisibility(visible = showCertDetails) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(p.input)
                                .border(1.dp, p.borderSubtle, RoundedCornerShape(12.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("Error code: SSL_${error.primaryError}", style = UdmMonoTextStyle, color = p.danger, fontSize = 11.sp)
                            if (error.issuedTo.isNotBlank()) Text("Issued to: ${error.issuedTo}", style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp)
                            if (error.issuedBy.isNotBlank()) Text("Issued by: ${error.issuedBy}", style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp)
                            if (error.validUntil.isNotBlank()) Text("Expires: ${error.validUntil}", style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp)
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (canGoBack) {
                        OutlinedButton(
                            onClick = onGoBack,
                            border = BorderStroke(1.dp, p.borderStrong),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("error_go_back_btn")
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Go Back", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Button(
                        onClick = if (isSsl && canGoBack) onGoBack else onRetry,
                        colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("error_retry_btn")
                    ) {
                        Icon(
                            imageVector = if (isSsl && canGoBack) Icons.Rounded.Security else Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.size(6.dp))
                        Text(
                            text = when {
                                isSsl && canGoBack -> "Back to Safety"
                                isSsl -> "Recheck TLS"
                                error is BrowserPageError.RendererCrash -> "Reload Tab"
                                else -> "Try Again"
                            },
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                if (isSsl && canGoBack) {
                    OutlinedButton(
                        onClick = onRetry,
                        border = BorderStroke(1.dp, p.borderSubtle),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("ssl_recheck_btn")
                    ) {
                        Text("Recheck Certificate", color = p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                }
                OutlinedButton(
                    onClick = onOpenStartPage,
                    border = BorderStroke(1.dp, p.borderSubtle),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("error_start_page_btn")
                ) {
                    Text("Open Start Page", color = p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

@Composable
internal fun SlowLoadingBanner(
    visible: Boolean,
    onStop: () -> Unit,
    onRetry: () -> Unit
) {
    val p = LocalUdmPalette.current
    AnimatedVisibility(visible = visible) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(p.surface2)
                .border(1.dp, p.borderSubtle)
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .testTag("slow_loading_banner"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(Icons.Rounded.HourglassTop, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
            Text(
                text = "Page is taking longer than expected",
                color = p.textPrimary,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "Retry",
                color = p.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable(onClick = onRetry)
                    .padding(horizontal = 6.dp, vertical = 12.dp)
                    .testTag("slow_retry_btn")
            )
            Text(
                text = "Stop",
                color = p.textSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable(onClick = onStop)
                    .padding(horizontal = 6.dp, vertical = 12.dp)
                    .testTag("slow_stop_btn")
            )
        }
    }
}

@Composable
internal fun TempAllowStatusBanner(
    grant: TempAllowGrant?,
    remainingSeconds: Long,
    onRestoreNow: () -> Unit
) {
    val p = LocalUdmPalette.current
    AnimatedVisibility(visible = grant != null && remainingSeconds > 0L) {
        val mins = (remainingSeconds / 60L).coerceAtLeast(0L)
        val secs = (remainingSeconds % 60L).coerceAtLeast(0L)
        val timeText = String.format(Locale.US, "%d:%02d", mins, secs)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(p.accentSoft)
                .border(1.dp, p.accent.copy(alpha = 0.45f))
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .testTag("temp_allow_banner"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(Icons.Rounded.Shield, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
            Text(
                text = "Temp allow: ${grant?.host.orEmpty()} ($timeText)",
                color = p.textPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "Restore",
                color = p.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable(onClick = onRestoreNow)
                    .padding(horizontal = 8.dp, vertical = 12.dp)
                    .testTag("temp_allow_restore_btn")
            )
        }
    }
}

@Composable
internal fun AntiAdblockBanner(
    message: String?,
    onAllowTemporarily: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalUdmPalette.current
    AnimatedVisibility(visible = !message.isNullOrBlank()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(p.surface2)
                .border(1.dp, p.accent.copy(alpha = 0.4f))
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .testTag("anti_adblock_banner"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
            Text(
                text = message.orEmpty(),
                color = p.textPrimary,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "Allow 5m",
                color = p.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable(onClick = onAllowTemporarily)
                    .padding(horizontal = 6.dp, vertical = 12.dp)
                    .testTag("anti_adblock_allow_btn")
            )
            IconButton(onClick = onDismiss, modifier = Modifier.testTag("anti_adblock_dismiss_btn")) {
                Icon(Icons.Rounded.Close, contentDescription = "Dismiss anti-adblock notice", tint = p.textSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
internal fun BrowserSiteProtectionSheet(
    tabId: String,
    host: String,
    globalMode: ProtectionMode,
    effective: EffectiveSiteProtection,
    statsSnapshot: ProtectionStatsSnapshot,
    tempAllowRemainingSec: Long,
    onGrantTempAllow: () -> Unit,
    onRevokeTempAllow: () -> Unit,
    onUpdateSiteConfig: (adBlock: Boolean?, trackerBlock: Boolean?, cosmetic: Boolean?, popupBlock: Boolean?, redirectBlock: Boolean?, thirdPartyCookies: Boolean?) -> Unit,
    onResetSiteDefaults: () -> Unit,
    onDismiss: () -> Unit,
    globalAdBlockingEnabled: Boolean = globalMode != ProtectionMode.DISABLED,
    globalPopupBlockingEnabled: Boolean = globalMode != ProtectionMode.DISABLED,
    globalRedirectBlockingEnabled: Boolean = true,
    onReloadPage: (() -> Unit)? = null
) {
    val p = LocalUdmPalette.current
    var statsScope by remember { mutableIntStateOf(0) } // 0 = Tab, 1 = Site, 2 = Global
    val counts = when (statsScope) {
        0 -> statsSnapshot.byTab[tabId] ?: ProtectionCategoryCounts()
        1 -> statsSnapshot.bySite[host] ?: ProtectionCategoryCounts()
        else -> statsSnapshot.global
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
                .padding(horizontal = 16.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            BentoCard(
                shape = RoundedCornerShape(24.dp),
                backgroundColor = p.surface,
                borderColor = p.borderStrong,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 420.dp)
                    .heightIn(max = 640.dp)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .testTag("site_protection_sheet")
            ) {
                Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                            Box(
                                modifier = Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(p.accentSoft).border(1.dp, p.accent.copy(alpha = 0.4f), RoundedCornerShape(11.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Rounded.Shield, contentDescription = "Site Protection", tint = p.accent, modifier = Modifier.size(20.dp))
                            }
                            Column {
                                Text(host.ifBlank { "Global Protection" }, color = p.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = if (effective.isTemporarilyAllowed) "Temp Allow (${tempAllowRemainingSec}s left)"
                                    else if (effective.hasCustomSiteRule) "Custom site rule • Global: ${globalMode.label}"
                                    else "Default rules • Mode: ${globalMode.label}",
                                    color = if (effective.isTemporarilyAllowed) p.accent else p.textSecondary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.testTag("site_shield_close_btn")) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = p.textSecondary)
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf("This Tab", "This Site", "Global").forEachIndexed { idx, label ->
                            val selected = statsScope == idx
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) p.accentSoft else p.input)
                                    .border(1.dp, if (selected) p.accent else p.borderSubtle, RoundedCornerShape(10.dp))
                                    .clickable { statsScope = idx },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(label, color = if (selected) p.accent else p.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        StatMiniPill("Ads", counts.ads, Modifier.weight(1f))
                        StatMiniPill("Trackers", counts.trackers, Modifier.weight(1f))
                        StatMiniPill("Popups", counts.popups, Modifier.weight(1f))
                        StatMiniPill("Redirects", counts.redirects, Modifier.weight(1f))
                    }

                    if (host.isNotBlank()) {
                        if (effective.isTemporarilyAllowed) {
                            Button(
                                onClick = onRevokeTempAllow,
                                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("restore_protection_btn")
                            ) {
                                Text("Restore Protection Now", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                        } else {
                            OutlinedButton(
                                onClick = onGrantTempAllow,
                                border = BorderStroke(1.dp, p.accent),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("temp_allow_5m_btn")
                            ) {
                                Text("Temporarily Allow Site (5 min)", color = p.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }

                        HairlineDivider()
                        val globalShieldOff = globalMode == ProtectionMode.DISABLED || !globalAdBlockingEnabled
                        if (globalShieldOff) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(p.input)
                                    .border(1.dp, p.borderSubtle, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                                    .testTag("global_protection_off_indicator"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
                                Text(
                                    text = "Global protection is off. Enable it in Settings to activate ad, tracker, and cosmetic controls.",
                                    color = p.textSecondary,
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp
                                )
                            }
                        }
                        SiteSwitchRow("Block Ads", effective.adBlocking, enabled = !globalShieldOff) { onUpdateSiteConfig(it, null, null, null, null, null) }
                        SiteSwitchRow("Block Trackers", effective.trackerBlocking, enabled = !globalShieldOff) { onUpdateSiteConfig(null, it, null, null, null, null) }
                        SiteSwitchRow("Cosmetic Filtering", effective.cosmeticFiltering, enabled = !globalShieldOff) { onUpdateSiteConfig(null, null, it, null, null, null) }
                        SiteSwitchRow("Block Pop-ups", effective.popupBlocking, enabled = globalPopupBlockingEnabled) { onUpdateSiteConfig(null, null, null, it, null, null) }
                        SiteSwitchRow("Redirect Protection", effective.redirectBlocking, enabled = globalRedirectBlockingEnabled) { onUpdateSiteConfig(null, null, null, null, it, null) }
                        SiteSwitchRow("Allow 3rd-Party Cookies", effective.thirdPartyCookies, enabled = true) { onUpdateSiteConfig(null, null, null, null, null, it) }

                        if (onReloadPage != null) {
                            Button(
                                onClick = {
                                    onReloadPage()
                                    onDismiss()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("apply_reload_site_btn")
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(6.dp))
                                Text("Apply & Reload Page", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        OutlinedButton(
                            onClick = onResetSiteDefaults,
                            border = BorderStroke(1.dp, p.borderStrong),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("reset_site_protection_btn")
                        ) {
                            Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Reset Site to Default", color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatMiniPill(label: String, value: Int, modifier: Modifier = Modifier) {
    val p = LocalUdmPalette.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(p.input)
            .border(1.dp, p.borderSubtle, RoundedCornerShape(12.dp))
            .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(value.toString(), style = UdmMonoTextStyle, color = p.accent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Text(label, color = p.textSecondary, fontSize = 10.sp, maxLines = 1)
    }
}

@Composable
private fun SiteSwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChanged: (Boolean) -> Unit
) {
    val p = LocalUdmPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled) { onChanged(!checked) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            label,
            color = if (enabled) p.textPrimary else p.textSecondary.copy(alpha = 0.55f),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
        UdmSwitch(
            checked = checked,
            onCheckedChange = { if (enabled) onChanged(it) },
            contentDesc = label
        )
    }
}

@Composable
internal fun BrowserBookmarkManagerDialog(
    bookmarks: List<BookmarkEntity>,
    folders: List<BookmarkFolderEntity>,
    activePageTitle: String,
    activePageUrl: String,
    onOpenUrl: (String) -> Unit,
    onSaveBookmark: (id: Long?, title: String, url: String, folderId: Long) -> Unit,
    onDeleteBookmark: (Long) -> Unit,
    onCreateFolder: (String) -> Unit,
    onRenameFolder: (Long, String) -> Unit,
    onDeleteFolder: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalUdmPalette.current
    var searchQuery by remember { mutableStateOf("") }
    var selectedFolderFilter by remember { mutableLongStateOf(-1L) } // -1 = All, 0 = Root, >0 = Folder
    var showFolderPrompt by remember { mutableStateOf<Pair<Long?, String>?>(null) } // null id = create, non-null = rename
    var editingBookmark by remember { mutableStateOf<BookmarkEntity?>(null) }
    var showBookmarkEditor by remember { mutableStateOf(false) }
    var editorTitle by remember { mutableStateOf("") }
    var editorUrl by remember { mutableStateOf("") }
    var editorFolderId by remember { mutableLongStateOf(0L) }

    val filtered = remember(bookmarks, searchQuery, selectedFolderFilter) {
        bookmarks.filter { bm ->
            val matchesFolder = when (selectedFolderFilter) {
                -1L -> true
                0L -> bm.folderId == 0L
                else -> bm.folderId == selectedFolderFilter
            }
            val q = searchQuery.trim()
            val matchesSearch = q.isBlank() || bm.title.contains(q, true) || bm.url.contains(q, true)
            matchesFolder && matchesSearch
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
                .padding(horizontal = 16.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            BentoCard(
                shape = RoundedCornerShape(24.dp),
                backgroundColor = p.surface,
                borderColor = p.borderStrong,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 460.dp)
                    .heightIn(max = 660.dp)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .testTag("bookmark_manager_dialog")
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Bookmarks (${bookmarks.size})", color = p.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Row {
                            IconButton(onClick = { showFolderPrompt = null to "" }, modifier = Modifier.testTag("bm_new_folder_btn")) {
                                Icon(Icons.Rounded.CreateNewFolder, contentDescription = "New folder", tint = p.accent)
                            }
                            IconButton(onClick = {
                                editingBookmark = null
                                editorTitle = activePageTitle
                                editorUrl = activePageUrl
                                editorFolderId = if (selectedFolderFilter > 0L) selectedFolderFilter else 0L
                                showBookmarkEditor = true
                            }, modifier = Modifier.testTag("bm_add_btn")) {
                                Icon(Icons.Rounded.Add, contentDescription = "Add bookmark", tint = p.accent)
                            }
                            IconButton(onClick = onDismiss, modifier = Modifier.testTag("bm_close_btn")) {
                                Icon(Icons.Rounded.Close, contentDescription = "Close bookmarks", tint = p.textSecondary)
                            }
                        }
                    }

                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("Search bookmarks", fontSize = 13.sp) },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = p.textSecondary) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("bm_search_input"),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = p.accent,
                            unfocusedBorderColor = p.borderSubtle,
                            focusedTextColor = p.textPrimary,
                            unfocusedTextColor = p.textPrimary
                        )
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FolderChip("All", selectedFolderFilter == -1L) { selectedFolderFilter = -1L }
                        FolderChip("Root", selectedFolderFilter == 0L) { selectedFolderFilter = 0L }
                        folders.forEach { f ->
                            FolderChip(f.name, selectedFolderFilter == f.id) { selectedFolderFilter = f.id }
                        }
                    }

                    val selectedFolderObj = folders.firstOrNull { it.id == selectedFolderFilter }
                    if (selectedFolderObj != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Folder, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
                            Text(selectedFolderObj.name, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            IconButton(onClick = { showFolderPrompt = selectedFolderObj.id to selectedFolderObj.name }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "Rename folder", tint = p.textSecondary, modifier = Modifier.size(18.dp))
                            }
                            IconButton(onClick = {
                                onDeleteFolder(selectedFolderObj.id)
                                selectedFolderFilter = -1L
                            }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete folder", tint = p.danger, modifier = Modifier.size(18.dp))
                            }
                        }
                    }

                    showFolderPrompt?.let { (folderId, initialName) ->
                        var folderText by remember(folderId, initialName) { mutableStateOf(initialName) }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = folderText,
                                onValueChange = { folderText = it },
                                label = { Text(if (folderId == null) "Folder name" else "Rename folder", fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                            )
                            Button(
                                onClick = {
                                    if (folderId == null) onCreateFolder(folderText) else onRenameFolder(folderId, folderText)
                                    showFolderPrompt = null
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                contentPadding = PaddingValues(horizontal = 14.dp),
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Save", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                        }
                    }

                    if (showBookmarkEditor) {
                        Column(
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.input).border(1.dp, p.borderSubtle, RoundedCornerShape(14.dp)).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(if (editingBookmark == null) "Add Bookmark" else "Edit Bookmark", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            OutlinedTextField(
                                value = editorTitle, onValueChange = { editorTitle = it }, label = { Text("Title", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                            )
                            OutlinedTextField(
                                value = editorUrl, onValueChange = { editorUrl = it }, label = { Text("URL", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                            )
                            Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FolderChip("Root", editorFolderId == 0L) { editorFolderId = 0L }
                                folders.forEach { f -> FolderChip(f.name, editorFolderId == f.id) { editorFolderId = f.id } }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(onClick = { showBookmarkEditor = false }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                    Text("Cancel", color = p.textSecondary, fontSize = 12.sp)
                                }
                                Button(
                                    onClick = {
                                        onSaveBookmark(editingBookmark?.id, editorTitle, editorUrl, editorFolderId)
                                        showBookmarkEditor = false
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                ) { Text("Save", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                            }
                        }
                    }

                    if (filtered.isEmpty()) {
                        Text("No bookmarks match.", color = p.textSecondary, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp))
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(filtered, key = { it.id }) { bm ->
                                val folderLabel = folders.firstOrNull { it.id == bm.folderId }?.name ?: "Root"
                                BentoCard(shape = RoundedCornerShape(14.dp), backgroundColor = p.input, onClick = { onDismiss(); onOpenUrl(bm.url) }, modifier = Modifier.fillMaxWidth()) {
                                    Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Icon(Icons.Rounded.Bookmark, contentDescription = null, tint = p.accent, modifier = Modifier.size(18.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(bm.title, color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("$folderLabel • ${bm.url}", style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        IconButton(onClick = {
                                            editingBookmark = bm
                                            editorTitle = bm.title
                                            editorUrl = bm.url
                                            editorFolderId = bm.folderId
                                            showBookmarkEditor = true
                                        }) {
                                            Icon(Icons.Rounded.Edit, contentDescription = "Edit bookmark", tint = p.textSecondary, modifier = Modifier.size(18.dp))
                                        }
                                        IconButton(onClick = { onDeleteBookmark(bm.id) }) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete bookmark", tint = p.textSecondary, modifier = Modifier.size(18.dp))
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
private fun FolderChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val p = LocalUdmPalette.current
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(if (selected) p.accentSoft else p.input)
            .border(1.dp, if (selected) p.accent else p.borderSubtle, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = if (selected) p.accent else p.textSecondary, fontSize = 12.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
    }
}
