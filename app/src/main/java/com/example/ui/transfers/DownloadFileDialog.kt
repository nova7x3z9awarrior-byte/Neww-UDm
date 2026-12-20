package com.example.ui.transfers

import android.content.Intent
import android.os.Environment
import android.os.StatFs
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.preferences.UdmSettings
import com.example.download.DownloadEngine
import com.example.download.DownloadHelpers
import com.example.download.DownloadRequestOptions
import com.example.download.FfmpegMediaEngine
import com.example.ui.PendingDownloadPrompt
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import java.text.NumberFormat
import java.util.Locale

@Composable
fun DownloadFileDialog(
    prompt: PendingDownloadPrompt,
    settings: UdmSettings,
    recentFolders: List<String>,
    isMeteredNetwork: Boolean = false,
    onProbeUrl: (url: String, proxyHost: String, proxyPort: Int) -> Unit,
    onCopyToast: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (DownloadRequestOptions) -> Unit
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current

    fun computeCategorizedPath(fileName: String, isHls: Boolean): String {
        val categorized = DownloadEngine.resolveCategorizedFolder(settings.storagePath, fileName, isHls)
        return "/storage/emulated/0/${categorized.removePrefix("/")}"
    }

    var urlText by remember(prompt.url) { mutableStateOf(prompt.url) }
    val initialName = prompt.fileName.ifBlank { "download.bin" }
    val splitDot = initialName.lastIndexOf('.')
    val initBase = if (splitDot > 0) initialName.substring(0, splitDot) else initialName
    val initExt = if (splitDot > 0) initialName.substring(splitDot + 1) else ""

    var userEditedName by remember(prompt.url) { mutableStateOf(false) }
    var userEditedFolder by remember { mutableStateOf(false) }

    var baseName by remember(prompt.fileName) { mutableStateOf(initBase) }
    var extName by remember(prompt.fileName) { mutableStateOf(initExt) }

    var saveFolder by remember {
        mutableStateOf(computeCategorizedPath(initialName, prompt.isHls))
    }

    var wifiOnly by remember { mutableStateOf(settings.networkMode == "Wi-Fi only") }
    var retryEnabled by remember { mutableStateOf(settings.autoRetry) }
    var useProxy by remember { mutableStateOf(false) }
    var proxyHost by remember { mutableStateOf("") }
    var proxyPort by remember { mutableStateOf("8080") }
    var hiddenFile by remember { mutableStateOf(false) }
    var useAdvanceMethod by remember { mutableStateOf(true) }
    var showAdvanceOptions by remember { mutableStateOf(false) }
    var partsCount by remember { mutableFloatStateOf(settings.partsCount.toFloat()) }
    var customReferer by remember { mutableStateOf(prompt.headers["Referer"] ?: prompt.pageUrl) }
    var useSystemManager by remember { mutableStateOf(false) }
    var selectedContainer by remember { mutableStateOf(settings.defaultRemuxContainer.ifBlank { "auto" }) }
    var perItemSpeedCap by remember { mutableStateOf(0L) }

    var expandUrl by remember { mutableStateOf(false) }
    var showHeaders by remember { mutableStateOf(false) }
    var showFolderHistory by remember { mutableStateOf(false) }
    var showNewSubfolderRow by remember { mutableStateOf(false) }
    var newSubfolderName by remember { mutableStateOf("") }
    val urlFocusRequester = remember { FocusRequester() }

    LaunchedEffect(prompt.fileName) {
        if (prompt.fileName.isNotBlank() && !userEditedName) {
            val dot = prompt.fileName.lastIndexOf('.')
            baseName = if (dot > 0) prompt.fileName.substring(0, dot) else prompt.fileName
            extName = if (dot > 0) prompt.fileName.substring(dot + 1) else ""
            if (!userEditedFolder) {
                saveFolder = computeCategorizedPath(prompt.fileName, prompt.isHls)
            }
        }
    }

    val storageStats = remember { readDeviceStorageStats() }

    fun buildCombinedFileName(): String {
        val cleanBase = baseName.trim().ifBlank { "download_${System.currentTimeMillis() % 10000}" }
        val cleanExt = extName.trim().removePrefix(".")
        return if (cleanExt.isNotBlank()) "$cleanBase.$cleanExt" else cleanBase
    }

    fun buildRequestOptions(startImmediately: Boolean): DownloadRequestOptions {
        val mergedHeaders = buildMap {
            putAll(prompt.headers)
            if (customReferer.isNotBlank()) put("Referer", customReferer.trim())
        }
        val combinedName = buildCombinedFileName()
        val isHls = prompt.isHls ||
            DownloadHelpers.isHlsOrDashUrl(urlText) ||
            FfmpegMediaEngine.isFfmpegProtocolUrl(urlText)
        return DownloadRequestOptions(
            url = urlText.trim(),
            fileName = combinedName,
            pageUrl = prompt.pageUrl,
            headers = mergedHeaders,
            isHls = isHls,
            customParts = partsCount.toInt().coerceIn(1, 32),
            customFolder = saveFolder.trim(),
            wifiOnly = wifiOnly,
            retry = retryEnabled,
            useProxy = useProxy && proxyHost.isNotBlank(),
            proxyHost = proxyHost.trim(),
            proxyPort = proxyPort.toIntOrNull() ?: 8080,
            hiddenFile = hiddenFile,
            useAdvanceMethod = useAdvanceMethod,
            startImmediately = startImmediately,
            useSystemDownloadManager = useSystemManager,
            knownSizeBytes = prompt.knownSizeBytes,
            perItemSpeedLimitBytesPerSec = perItemSpeedCap,
            outputContainer = FfmpegMediaEngine.normalizeOutputContainer(selectedContainer)
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = p.surface,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, p.borderStrong),
            modifier = Modifier
                .fillMaxWidth(0.93f)
                .heightIn(max = 560.dp)
                .testTag("download_file_dialog")
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    // Compact Header Row: Title + Resume Chip + Quick Actions
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "Download",
                                color = p.textPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                            val resumeBadge = when {
                                FfmpegMediaEngine.isFfmpegProtocolUrl(urlText) -> "FFmpeg stream"
                                prompt.isProbing -> "Checking..."
                                prompt.resumeSupported == true -> "Resume"
                                prompt.resumeSupported == false -> "No resume"
                                else -> null
                            }
                            if (resumeBadge != null) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (prompt.resumeSupported == true) p.accentSoft else p.input)
                                        .border(
                                            1.dp,
                                            if (prompt.resumeSupported == true) p.accent.copy(alpha = 0.4f) else p.borderSubtle,
                                            RoundedCornerShape(6.dp)
                                        )
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = resumeBadge,
                                        color = if (prompt.resumeSupported == true) p.accent else p.textSecondary,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            }
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        if (urlText.isNotBlank()) {
                                            onProbeUrl(urlText.trim(), proxyHost, proxyPort.toIntOrNull() ?: 8080)
                                            onCopyToast("Checking link details...")
                                        }
                                    }
                                    .padding(6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.PlaylistAdd,
                                    contentDescription = "Refresh / probe link",
                                    tint = p.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        if (urlText.isNotBlank()) {
                                            copyToClipboard(context, urlText)
                                            onCopyToast("Link copied")
                                        }
                                    }
                                    .padding(6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy link",
                                    tint = p.textSecondary,
                                    modifier = Modifier.size(17.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { showHeaders = !showHeaders }
                                    .padding(6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Visibility,
                                    contentDescription = "Inspect headers",
                                    tint = if (showHeaders) p.accent else p.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        if (urlText.isNotBlank()) {
                                            val send = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_TEXT, urlText)
                                            }
                                            context.startActivity(Intent.createChooser(send, "Share link"))
                                        }
                                    }
                                    .padding(6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Share,
                                    contentDescription = "Share link",
                                    tint = p.textSecondary,
                                    modifier = Modifier.size(17.dp)
                                )
                            }
                        }
                    }

                    // Compact URL Input Row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(p.input)
                            .border(1.dp, p.borderSubtle, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (urlText.isEmpty()) {
                                Text("Paste https:// link...", color = p.textSecondary, fontSize = 11.sp)
                            }
                            BasicTextField(
                                value = urlText,
                                onValueChange = { newUrl ->
                                    urlText = newUrl
                                    if (DownloadHelpers.isSupportedDownloadUrl(newUrl) && !userEditedName) {
                                        val isStreamUrl = DownloadHelpers.isHlsOrDashUrl(newUrl) ||
                                            FfmpegMediaEngine.isFfmpegProtocolUrl(newUrl)
                                        val rawInferred = DownloadEngine.inferFileName(newUrl, isStreamUrl)
                                        val inferred = if (settings.assistantEnabled) {
                                            DownloadEngine.cleanSmartFileName(rawInferred)
                                        } else {
                                            DownloadEngine.sanitizeFileName(rawInferred)
                                        }
                                        val dot = inferred.lastIndexOf('.')
                                        baseName = if (dot > 0) inferred.substring(0, dot) else inferred
                                        extName = if (dot > 0) inferred.substring(dot + 1) else ""
                                        if (!userEditedFolder) {
                                            saveFolder = computeCategorizedPath(inferred, isStreamUrl)
                                        }
                                    }
                                },
                                maxLines = if (expandUrl) 3 else 1,
                                singleLine = !expandUrl,
                                textStyle = UdmMonoTextStyle.copy(color = p.textSecondary, fontSize = 11.sp),
                                cursorBrush = SolidColor(p.accent),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(urlFocusRequester)
                                    .testTag("dl_prompt_url_input")
                            )
                        }
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    expandUrl = true
                                    urlFocusRequester.requestFocus()
                                }
                                .padding(4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Edit,
                                contentDescription = "Edit URL",
                                tint = p.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { expandUrl = !expandUrl }
                                .padding(4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (expandUrl) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "Expand link",
                                tint = p.textSecondary,
                                modifier = Modifier.size(17.dp)
                            )
                        }
                    }

                    AnimatedVisibility(visible = showHeaders) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(p.input)
                                .border(1.dp, p.borderSubtle, RoundedCornerShape(10.dp))
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text("Headers", color = p.accent, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            if (prompt.headers.isEmpty() && prompt.responseHeaders.isEmpty()) {
                                Text("No custom or response headers yet.", color = p.textSecondary, fontSize = 10.sp)
                            } else {
                                prompt.headers.forEach { (k, v) ->
                                    Text("$k: $v", style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                prompt.responseHeaders.entries.take(4).forEach { (k, v) ->
                                    Text("<- $k: $v", style = UdmMonoTextStyle, color = p.textPrimary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }

                    // Filename + Extension Compact Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("File name", color = p.textSecondary, fontSize = 10.sp)
                            Spacer(Modifier.height(2.dp))
                            BasicTextField(
                                value = baseName,
                                onValueChange = {
                                    userEditedName = true
                                    baseName = it
                                },
                                maxLines = 2,
                                textStyle = TextStyle(color = p.textPrimary, fontSize = 13.sp, lineHeight = 17.sp),
                                cursorBrush = SolidColor(p.accent),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("dl_prompt_name_input")
                            )
                            Spacer(Modifier.height(3.dp))
                            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
                        }
                        Column(modifier = Modifier.width(62.dp)) {
                            Text("Ext", color = p.textSecondary, fontSize = 10.sp)
                            Spacer(Modifier.height(2.dp))
                            BasicTextField(
                                value = extName,
                                onValueChange = { newExt ->
                                    userEditedName = true
                                    extName = newExt
                                    if (!userEditedFolder) {
                                        val candidateName = "${baseName.trim()}.${newExt.trim().removePrefix(".")}"
                                        saveFolder = computeCategorizedPath(candidateName, prompt.isHls)
                                    }
                                },
                                singleLine = true,
                                textStyle = UdmMonoTextStyle.copy(color = p.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                cursorBrush = SolidColor(p.accent),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(3.dp))
                            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
                        }
                    }

                    // Prominent File Size + Free Storage Row
                    val sizeLabel = remember(prompt.knownSizeBytes, prompt.isProbing, prompt.isHls) {
                        when {
                            prompt.knownSizeBytes > 0L -> "Size: ${formatBytes(prompt.knownSizeBytes)}"
                            prompt.isProbing -> "Size: Checking..."
                            prompt.isHls -> "Size: ~ Stream"
                            else -> "Size: Calculating..."
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = sizeLabel,
                            style = UdmMonoTextStyle,
                            color = if (prompt.knownSizeBytes > 0L) p.accent else p.textPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                        Text(
                            text = "Free: $storageStats",
                            style = UdmMonoTextStyle,
                            color = p.textSecondary,
                            fontSize = 11.sp
                        )
                    }

                    // Save Folder Compact Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box {
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { showFolderHistory = true }
                                    .padding(5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.History,
                                    contentDescription = "Recent folders",
                                    tint = p.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            DropdownMenu(
                                expanded = showFolderHistory,
                                onDismissRequest = { showFolderHistory = false },
                                containerColor = p.surface2
                            ) {
                                recentFolders.forEach { folder ->
                                    DropdownMenuItem(
                                        text = { Text(folder, style = UdmMonoTextStyle, color = p.textPrimary, fontSize = 12.sp) },
                                        onClick = {
                                            userEditedFolder = true
                                            saveFolder = folder
                                            showFolderHistory = false
                                        }
                                    )
                                }
                            }
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            BasicTextField(
                                value = saveFolder,
                                onValueChange = {
                                    userEditedFolder = true
                                    saveFolder = it
                                },
                                singleLine = true,
                                textStyle = TextStyle(color = p.textPrimary, fontSize = 12.sp),
                                cursorBrush = SolidColor(p.accent),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(3.dp))
                            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
                        }

                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showNewSubfolderRow = !showNewSubfolderRow }
                                .padding(5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CreateNewFolder,
                                contentDescription = "New subfolder",
                                tint = p.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    AnimatedVisibility(visible = showNewSubfolderRow) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            BasicTextField(
                                value = newSubfolderName,
                                onValueChange = { newSubfolderName = it },
                                singleLine = true,
                                textStyle = TextStyle(color = p.textPrimary, fontSize = 12.sp),
                                cursorBrush = SolidColor(p.accent),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(p.input)
                                    .border(1.dp, p.borderSubtle, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                decorationBox = { inner ->
                                    if (newSubfolderName.isEmpty()) {
                                        Text("Subfolder name", color = p.textSecondary, fontSize = 11.sp)
                                    }
                                    inner()
                                }
                            )
                            Text(
                                text = "ADD",
                                color = p.accent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        val clean = DownloadEngine.sanitizeFileName(newSubfolderName).trim()
                                        if (clean.isNotBlank()) {
                                            userEditedFolder = true
                                            saveFolder = saveFolder.trimEnd('/') + "/$clean"
                                            newSubfolderName = ""
                                            showNewSubfolderRow = false
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    if (settings.meteredWarning && isMeteredNetwork && !wifiOnly) {
                        Text(
                            text = "Metered network active • Mobile data charges may apply",
                            color = p.accent,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    // Compact 2-row Quick Options Grid
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        UdmCheckboxItem("Wi-Fi only", wifiOnly, Modifier.weight(1f)) { wifiOnly = !wifiOnly }
                        UdmCheckboxItem("Auto-retry", retryEnabled, Modifier.weight(1f)) { retryEnabled = !retryEnabled }
                        UdmCheckboxItem("Hidden", hiddenFile, Modifier.weight(0.9f)) { hiddenFile = !hiddenFile }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        UdmCheckboxItem("Multi-part", useAdvanceMethod, Modifier.weight(1f)) { useAdvanceMethod = !useAdvanceMethod }
                        UdmCheckboxItem("Use proxy", useProxy, Modifier.weight(1f)) { useProxy = !useProxy }
                        UdmCheckboxItem("More", showAdvanceOptions, Modifier.weight(0.9f)) { showAdvanceOptions = !showAdvanceOptions }
                    }

                    AnimatedVisibility(visible = useProxy) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            BasicTextField(
                                value = proxyHost,
                                onValueChange = { proxyHost = it },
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
                                onValueChange = { proxyPort = it.filter { ch -> ch.isDigit() } },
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

                    AnimatedVisibility(visible = showAdvanceOptions) {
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
                                onValueChange = { partsCount = it },
                                valueRange = 1f..32f,
                                colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
                            )
                            Text("Referer header", color = p.textSecondary, fontSize = 10.sp)
                            BasicTextField(
                                value = customReferer,
                                onValueChange = { customReferer = it },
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
                            val containers = listOf("auto", "mp4", "mkv", "mov", "webm", "ts", "m4a", "mp3")
                            containers.chunked(4).forEach { rowC ->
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
                                                .clickable { selectedContainer = c }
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
                            val capOptions = listOf(
                                0L to "Global",
                                512L * 1024L to "512 KB/s",
                                1024L * 1024L to "1 MB/s",
                                2L * 1024L * 1024L to "2 MB/s",
                                5L * 1024L * 1024L to "5 MB/s",
                                10L * 1024L * 1024L to "10 MB/s"
                            )
                            capOptions.chunked(3).forEach { rowCap ->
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
                                                .clickable { perItemSpeedCap = bps }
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
                                checked = useSystemManager
                            ) { useSystemManager = !useSystemManager }
                        }
                    }
                }

                HairlineDivider()

                // Pinned Bottom Action Row: ADD | CANCEL | START (always visible without scrolling)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "ADD",
                        color = p.accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = urlText.isNotBlank()) {
                                onConfirm(buildRequestOptions(startImmediately = false))
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .testTag("dl_prompt_add_btn")
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "CANCEL",
                            color = p.textSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onDismiss() }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("dl_prompt_cancel_btn")
                        )
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (urlText.isNotBlank()) p.accent else p.surface2)
                                .clickable(enabled = urlText.isNotBlank()) {
                                    onConfirm(buildRequestOptions(startImmediately = true))
                                }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                                .testTag("dl_prompt_start_btn"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "START",
                                color = if (urlText.isNotBlank()) p.accentFg else p.textSecondary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UdmCheckboxItem(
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

private fun readDeviceStorageStats(): String = runCatching {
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
