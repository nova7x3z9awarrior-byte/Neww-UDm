package com.example.ui.transfers

import android.os.Environment
import android.os.StatFs
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle

private val OUTPUT_CONTAINER_ROWS = listOf(
    listOf("auto", "mp4", "mkv", "mov"),
    listOf("webm", "ts", "m4a", "mp3")
)

private val SPEED_CAP_ROWS = listOf(
    listOf(0L to "Global", 512L * 1024L to "512 KB/s", 1024L * 1024L to "1 MB/s"),
    listOf(2L * 1024L * 1024L to "2 MB/s", 5L * 1024L * 1024L to "5 MB/s", 10L * 1024L * 1024L to "10 MB/s")
)

@Composable
internal fun DownloadQuickOptionsGrid(
    wifiOnly: Boolean,
    retryEnabled: Boolean,
    hiddenFile: Boolean,
    useAdvanceMethod: Boolean,
    useProxy: Boolean,
    showAdvanceOptions: Boolean,
    onToggleWifiOnly: () -> Unit,
    onToggleRetry: () -> Unit,
    onToggleHidden: () -> Unit,
    onToggleMultiPart: () -> Unit,
    onToggleProxy: () -> Unit,
    onToggleMore: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        UdmCheckboxItem("Wi-Fi only", wifiOnly, Modifier.weight(1f), onToggleWifiOnly)
        UdmCheckboxItem("Auto-retry", retryEnabled, Modifier.weight(1f), onToggleRetry)
        UdmCheckboxItem("Hidden", hiddenFile, Modifier.weight(0.9f), onToggleHidden)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        UdmCheckboxItem("Multi-part", useAdvanceMethod, Modifier.weight(1f), onToggleMultiPart)
        UdmCheckboxItem("Use proxy", useProxy, Modifier.weight(1f), onToggleProxy)
        UdmCheckboxItem("More", showAdvanceOptions, Modifier.weight(0.9f), onToggleMore)
    }
}

@Composable
internal fun DownloadProxySection(
    visible: Boolean,
    proxyHost: String,
    proxyPort: String,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit
) {
    val p = LocalUdmPalette.current
    AnimatedVisibility(visible = visible) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            BasicTextField(
                value = proxyHost,
                onValueChange = onHostChange,
                singleLine = true,
                textStyle = UdmMonoTextStyle.copy(color = p.textPrimary, fontSize = 11.sp),
                cursorBrush = SolidColor(p.accent),
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.input)
                    .border(1.dp, p.borderSubtle, RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                decorationBox = { inner ->
                    if (proxyHost.isEmpty()) Text("Proxy host (127.0.0.1)", color = p.textSecondary, fontSize = 11.sp)
                    inner()
                }
            )
            BasicTextField(
                value = proxyPort,
                onValueChange = { onPortChange(it.filter(Char::isDigit)) },
                singleLine = true,
                textStyle = UdmMonoTextStyle.copy(color = p.textPrimary, fontSize = 11.sp),
                cursorBrush = SolidColor(p.accent),
                modifier = Modifier
                    .width(68.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.input)
                    .border(1.dp, p.borderSubtle, RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                decorationBox = { inner ->
                    if (proxyPort.isEmpty()) Text("8080", color = p.textSecondary, fontSize = 11.sp)
                    inner()
                }
            )
        }
    }
}

@Composable
internal fun DownloadAdvancedOptionsSection(
    visible: Boolean,
    partsCount: Float,
    customReferer: String,
    selectedContainer: String,
    perItemSpeedCap: Long,
    useSystemManager: Boolean,
    onPartsChange: (Float) -> Unit,
    onRefererChange: (String) -> Unit,
    onContainerChange: (String) -> Unit,
    onSpeedCapChange: (Long) -> Unit,
    onToggleSystemManager: () -> Unit
) {
    val p = LocalUdmPalette.current
    AnimatedVisibility(visible = visible) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(p.input)
                .border(1.dp, p.borderSubtle, RoundedCornerShape(10.dp))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Parallel connections", color = p.textSecondary, fontSize = 11.sp)
                Text("${partsCount.toInt()} parts", style = UdmMonoTextStyle, color = p.accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
            Slider(
                value = partsCount,
                onValueChange = onPartsChange,
                valueRange = 1f..32f,
                colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
            )
            Text("Referer header", color = p.textSecondary, fontSize = 10.sp)
            BasicTextField(
                value = customReferer,
                onValueChange = onRefererChange,
                singleLine = true,
                textStyle = UdmMonoTextStyle.copy(color = p.textPrimary, fontSize = 11.sp),
                cursorBrush = SolidColor(p.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.surface)
                    .border(1.dp, p.borderSubtle, RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 5.dp)
            )
            Text("Output format (FFmpeg remux)", color = p.textSecondary, fontSize = 10.sp)
            OUTPUT_CONTAINER_ROWS.forEach { rowC ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    rowC.forEach { c ->
                        val active = selectedContainer == c
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (active) p.accentSoft else p.surface)
                                .border(1.dp, if (active) p.accent else p.borderSubtle, RoundedCornerShape(7.dp))
                                .clickable { onContainerChange(c) }
                                .padding(vertical = 5.dp)
                                .testTag("dl_container_$c"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (c == "auto") "Auto" else c.uppercase(),
                                color = if (active) p.accent else p.textSecondary,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
            Text("Item speed cap", color = p.textSecondary, fontSize = 10.sp)
            SPEED_CAP_ROWS.forEach { rowCap ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    rowCap.forEach { (bps, label) ->
                        val active = perItemSpeedCap == bps
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (active) p.accentSoft else p.surface)
                                .border(1.dp, if (active) p.accent else p.borderSubtle, RoundedCornerShape(7.dp))
                                .clickable { onSpeedCapChange(bps) }
                                .padding(vertical = 5.dp)
                                .testTag("dl_speed_cap_$bps"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                color = if (active) p.accent else p.textSecondary,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
            UdmCheckboxItem(
                label = "System Download Manager",
                checked = useSystemManager,
                onToggle = onToggleSystemManager
            )
        }
    }
}

@Composable
internal fun UdmCheckboxItem(
    label: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit
) {
    val p = LocalUdmPalette.current
    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(7.dp))
            .clickable { onToggle() }
            .padding(vertical = 2.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(16.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (checked) p.accent else Color.Transparent)
                .border(1.5.dp, if (checked) p.accent else p.textSecondary, RoundedCornerShape(4.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = p.accentFg,
                    modifier = Modifier.size(12.dp)
                )
            }
        }
        Text(
            text = label,
            color = p.textPrimary,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

internal fun readDeviceStorageStats(): String = runCatching {
    val targetDir = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
        ?.takeIf { it.exists() }
        ?: Environment.getDataDirectory()
    val stat = StatFs(targetDir.path)
    val total = stat.totalBytes
    val avail = stat.availableBytes
    if (total <= 0L) return@runCatching "Unknown"
    val availGb = avail / (1024.0 * 1024.0 * 1024.0)
    val totalGb = total / (1024.0 * 1024.0 * 1024.0)
    val pct = (avail * 100.0) / total
    "%.1f GB/%.1f GB, %.1f%%".format(availGb, totalGb, pct)
}.getOrDefault("Available")
