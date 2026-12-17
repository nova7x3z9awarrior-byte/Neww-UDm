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
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.PlaylistAdd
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
import com.example.download.DownloadRequestOptions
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
    onPreviewStream: (title: String, url: String, headers: Map<String, String>) -> Unit,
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

    var userEditedName by remember(prompt.url) { mutableStateOf(prompt.fileName.isNotBlank()) }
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
        val isHls = prompt.isHls || urlText.lowercase().substringBefore('?').endsWith(".m3u8")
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
            knownSizeBytes = prompt.knownSizeBytes
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = p.surface,
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(1.dp, p.borderStrong),
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 680.dp)
                .testTag("download_file_dialog")
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp)
            ) {
                // Header: "Download file!" + Batch/Probe icon
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Download file!",
                        color = p.textPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(p.accentSoft)
                            .clickable {
                                if (urlText.isNotBlank()) {
                                    onProbeUrl(urlText.trim(), proxyHost, proxyPort.toIntOrNull() ?: 8080)
                                    onCopyToast("Checking link details...")
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlaylistAdd,
                            contentDescription = "Refresh / probe link",
                            tint = p.accent,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                // Link Resume Status + Quick Icons (Copy, Preview, Headers, Expand)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val resumeLabel = when {
                        prompt.isProbing -> "Link (Checking...)"
                        prompt.resumeSupported == true -> "Link (Resume: Yes)"
                        prompt.resumeSupported == false -> "Link (Resume: No)"
                        else -> "Link"
                    }
                    Text(
                        text = resumeLabel,
                        color = p.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = "Copy link",
                            tint = p.textSecondary,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(19.dp)
                                .clickable {
                                    if (urlText.isNotBlank()) {
                                        copyToClipboard(context, urlText)
                                        onCopyToast("Link copied")
                                    }
                                }
                        )
                        Icon(
                            imageVector = Icons.Rounded.PlayCircleOutline,
                            contentDescription = "Preview video/audio",
                            tint = p.textSecondary,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(20.dp)
                                .clickable {
                                    if (urlText.isNotBlank()) {
                                        onPreviewStream(buildCombinedFileName(), urlText.trim(), prompt.headers)
                                    }
                                }
                        )
                        Icon(
                            imageVector = Icons.Rounded.Visibility,
                            contentDescription = "Inspect headers",
                            tint = if (showHeaders) p.accent else p.textSecondary,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(20.dp)
                                .clickable { showHeaders = !showHeaders }
                        )
                        Icon(
                            imageVector = if (expandUrl) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "Expand link",
                            tint = p.textSecondary,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(20.dp)
                                .clickable { expandUrl = !expandUrl }
                        )
                    }
                }

                // URL Input Line with Share & Edit icons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = "Share link",
                        tint = p.textSecondary,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(19.dp)
                            .clickable {
                                if (urlText.isNotBlank()) {
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, urlText)
                                    }
                                    context.startActivity(Intent.createChooser(send, "Share link"))
                                }
                            }
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Box {
                            if (urlText.isEmpty()) {
                                Text("Paste or enter https:// link...", color = p.textSecondary, fontSize = 13.sp)
                            }
                            BasicTextField(
                                value = urlText,
                                onValueChange = { newUrl ->
                                    urlText = newUrl
                                    if (newUrl.startsWith("http", ignoreCase = true) && !userEditedName) {
                                        val isHlsUrl = newUrl.lowercase().substringBefore('?').endsWith(".m3u8")
                                        val rawInferred = DownloadEngine.inferFileName(newUrl, isHlsUrl)
                                        val inferred = if (settings.assistantEnabled) {
                                            DownloadEngine.cleanSmartFileName(rawInferred)
                                        } else {
                                            DownloadEngine.sanitizeFileName(rawInferred)
                                        }
                                        val dot = inferred.lastIndexOf('.')
                                        baseName = if (dot > 0) inferred.substring(0, dot) else inferred
                                        extName = if (dot > 0) inferred.substring(dot + 1) else ""
                                        if (!userEditedFolder) {
                                            saveFolder = computeCategorizedPath(inferred, isHlsUrl)
                                        }
                                    }
                                },
                                maxLines = if (expandUrl) 4 else 1,
                                singleLine = !expandUrl,
                                textStyle = UdmMonoTextStyle.copy(color = p.textSecondary, fontSize = 12.sp),
                                cursorBrush = SolidColor(p.accent),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(urlFocusRequester)
                                    .testTag("dl_prompt_url_input")
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
                    }
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "Edit URL",
                        tint = p.textSecondary,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(18.dp)
                            .clickable {
                                expandUrl = true
                                urlFocusRequester.requestFocus()
                            }
                    )
                }

                AnimatedVisibility(visible = showHeaders) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(p.input)
                            .border(1.dp, p.borderSubtle, RoundedCornerShape(12.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("Headers", color = p.accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        if (prompt.headers.isEmpty() && prompt.responseHeaders.isEmpty()) {
                            Text("No custom or response headers yet.", color = p.textSecondary, fontSize = 11.sp)
                        } else {
                            prompt.headers.forEach { (k, v) ->
                                Text("$k: $v", style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            prompt.responseHeaders.entries.take(5).forEach { (k, v) ->
                                Text("<- $k: $v", style = UdmMonoTextStyle, color = p.textPrimary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }

                // Save as: Name + Extension
                Text("Save as:", color = p.textSecondary, fontSize = 12.sp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        BasicTextField(
                            value = baseName,
                            onValueChange = {
                                userEditedName = true
                                baseName = it
                            },
                            maxLines = 3,
                            textStyle = TextStyle(color = p.textPrimary, fontSize = 14.sp, lineHeight = 19.sp),
                            cursorBrush = SolidColor(p.accent),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("dl_prompt_name_input")
                        )
                        Spacer(Modifier.height(4.dp))
                        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
                    }
                    Column(modifier = Modifier.width(68.dp)) {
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
                            textStyle = UdmMonoTextStyle.copy(color = p.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                            cursorBrush = SolidColor(p.accent),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(4.dp))
                        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
                    }
                }

                // Exact file size readout
                val sizeSummary = remember(prompt.knownSizeBytes, prompt.isProbing) {
                    when {
                        prompt.knownSizeBytes > 0L -> {
                            val exact = NumberFormat.getIntegerInstance(Locale.US).format(prompt.knownSizeBytes)
                            "${formatBytes(prompt.knownSizeBytes)} ($exact bytes)"
                        }
                        prompt.isProbing -> "Checking file size..."
                        prompt.isHls -> "Streaming playlist (HLS)"
                        else -> "Size unknown"
                    }
                }
                Text(
                    text = sizeSummary,
                    style = UdmMonoTextStyle,
                    color = p.textSecondary,
                    fontSize = 12.sp
                )

                // Device Storage readout
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = p.textSecondary)) { append("Storage: ") }
                        withStyle(SpanStyle(color = p.accent, fontWeight = FontWeight.SemiBold)) {
                            append(storageStats)
                        }
                        withStyle(SpanStyle(color = p.textSecondary)) { append(" free") }
                    },
                    style = UdmMonoTextStyle,
                    fontSize = 12.sp
                )

                // Folder Path Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = "Recent folders",
                            tint = p.textSecondary,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(20.dp)
                                .clickable { showFolderHistory = true }
                        )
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
                            maxLines = 2,
                            textStyle = TextStyle(color = p.textPrimary, fontSize = 13.sp),
                            cursorBrush = SolidColor(p.accent),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(4.dp))
                        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
                    }

                    Icon(
                        imageVector = Icons.Rounded.CreateNewFolder,
                        contentDescription = "New subfolder",
                        tint = p.accent,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(21.dp)
                            .clickable { showNewSubfolderRow = !showNewSubfolderRow }
                    )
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
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            decorationBox = { inner ->
                                if (newSubfolderName.isEmpty()) {
                                    Text("Subfolder name (e.g. Movies)", color = p.textSecondary, fontSize = 12.sp)
                                }
                                inner()
                            }
                        )
                        Text(
                            text = "ADD",
                            color = p.accent,
                            fontSize = 12.sp,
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
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        )
                    }
                }

                if (settings.meteredWarning && isMeteredNetwork && !wifiOnly) {
                    Text(
                        text = "Metered network active • Mobile data charges may apply",
                        color = p.accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                // Checkboxes Row 1: Wifi only | Retry | Use proxy
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    UdmCheckboxItem("Wifi only", wifiOnly, Modifier.weight(1f)) { wifiOnly = !wifiOnly }
                    UdmCheckboxItem("Retry", retryEnabled, Modifier.weight(0.8f)) { retryEnabled = !retryEnabled }
                    UdmCheckboxItem("Use proxy", useProxy, Modifier.weight(1f)) { useProxy = !useProxy }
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
                            textStyle = UdmMonoTextStyle.copy(color = p.textPrimary, fontSize = 12.sp),
                            cursorBrush = SolidColor(p.accent),
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(p.input)
                                .border(1.dp, p.borderSubtle, RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            decorationBox = { inner ->
                                if (proxyHost.isEmpty()) Text("Proxy host (127.0.0.1)", color = p.textSecondary, fontSize = 12.sp)
                                inner()
                            }
                        )
                        BasicTextField(
                            value = proxyPort,
                            onValueChange = { proxyPort = it.filter { ch -> ch.isDigit() } },
                            singleLine = true,
                            textStyle = UdmMonoTextStyle.copy(color = p.textPrimary, fontSize = 12.sp),
                            cursorBrush = SolidColor(p.accent),
                            modifier = Modifier
                                .width(74.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(p.input)
                                .border(1.dp, p.borderSubtle, RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            decorationBox = { inner ->
                                if (proxyPort.isEmpty()) Text("8080", color = p.textSecondary, fontSize = 12.sp)
                                inner()
                            }
                        )
                    }
                }

                UdmCheckboxItem("Hidden file", hiddenFile) { hiddenFile = !hiddenFile }
                UdmCheckboxItem("Use advance download method", useAdvanceMethod) { useAdvanceMethod = !useAdvanceMethod }
                UdmCheckboxItem("Advance option", showAdvanceOptions) { showAdvanceOptions = !showAdvanceOptions }

                AnimatedVisibility(visible = showAdvanceOptions) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(p.input)
                            .border(1.dp, p.borderSubtle, RoundedCornerShape(12.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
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
                        Text("Referer header", color = p.textSecondary, fontSize = 11.sp)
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
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        )
                    }
                }

                UdmCheckboxItem(
                    label = "Use system download manager (UDM can't track this download)",
                    checked = useSystemManager
                ) { useSystemManager = !useSystemManager }

                HairlineDivider()

                // Bottom Action Row: ADD | CANCEL | START
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "ADD",
                        color = p.accent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = urlText.isNotBlank()) {
                                onConfirm(buildRequestOptions(startImmediately = false))
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .testTag("dl_prompt_add_btn")
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "CANCEL",
                            color = p.textSecondary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onDismiss() }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .testTag("dl_prompt_cancel_btn")
                        )
                        Text(
                            text = "START",
                            color = if (urlText.isNotBlank()) p.accent else p.textSecondary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = urlText.isNotBlank()) {
                                    onConfirm(buildRequestOptions(startImmediately = true))
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .testTag("dl_prompt_start_btn")
                        )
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
            .clip(RoundedCornerShape(8.dp))
            .clickable { onToggle() }
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Box(
            modifier = Modifier
                .size(19.dp)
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
                    modifier = Modifier.size(14.dp)
                )
            }
        }
        Text(
            text = label,
            color = p.textPrimary,
            fontSize = 13.sp,
            lineHeight = 17.sp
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
