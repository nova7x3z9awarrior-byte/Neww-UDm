package com.example.ui.transfers

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.DownloadPageStyle
import com.example.data.preferences.UdmSettings
import com.example.download.DownloadEngine
import com.example.ui.TransferFilter
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.HatchedProgressBar
import com.example.ui.components.UdmSwitch
import com.example.ui.components.dotMatrixBackground
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle

@Composable
fun TransfersScreen(
    viewModel: UdmViewModel,
    transfers: List<DownloadEntity>,
    settings: UdmSettings,
    filter: TransferFilter,
    searchOpen: Boolean,
    searchQuery: String,
    sortNewest: Boolean,
    modifier: Modifier = Modifier
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val scrollTopTick by viewModel.transfersScrollTopTick.collectAsStateWithLifecycle()

    var menuTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var fileOpsTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var propertiesTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var redownloadOptsTarget by remember { mutableStateOf<DownloadEntity?>(null) }

    val listState = rememberLazyListState()

    val filtered = remember(transfers, filter, searchQuery, sortNewest) {
        val base = transfers.filter { item ->
            val matchesFilter = when (filter) {
                TransferFilter.ALL -> true
                TransferFilter.DOWNLOADING -> item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED || item.status == DownloadStatus.MUXING
                TransferFilter.PAUSED -> item.status == DownloadStatus.PAUSED || item.status == DownloadStatus.ERROR
                TransferFilter.FINISHED -> item.status == DownloadStatus.FINISHED
            }
            val matchesQuery = searchQuery.isBlank() || item.fileName.contains(searchQuery, ignoreCase = true)
            matchesFilter && matchesQuery
        }
        if (sortNewest) base else base.reversed()
    }

    LaunchedEffect(scrollTopTick, sortNewest) {
        if (filtered.isNotEmpty()) {
            listState.scrollToItem(0)
        }
    }

    BackHandler(enabled = menuTarget != null) {
        menuTarget = null
    }

    val totalSpeedBytes = remember(transfers) {
        transfers.filter { it.status == DownloadStatus.DOWNLOADING }.sumOf { it.speedBytesPerSec }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(p.accent),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Bolt,
                        contentDescription = "UDM",
                        tint = p.accentFg,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column {
                    Text(
                        text = buildAnnotatedString {
                            append("UDM")
                            withStyle(SpanStyle(color = p.accent)) { append("°") }
                        },
                        color = p.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 2.4.sp
                    )
                    Text(
                        text = "Download Manager",
                        color = p.textSecondary,
                        fontSize = 11.sp
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BentoCard(
                    shape = RoundedCornerShape(12.dp),
                    onClick = { viewModel.toggleTransferSort() },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(40.dp)
                        .testTag("sort_transfers_btn")
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.SwapVert,
                            contentDescription = "Sort transfers",
                            tint = p.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                BentoCard(
                    shape = RoundedCornerShape(12.dp),
                    borderColor = if (searchOpen) p.accent else p.borderSubtle,
                    onClick = { viewModel.toggleTransferSearch() },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(40.dp)
                        .testTag("search_transfers_btn")
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = "Search transfers",
                            tint = if (searchOpen) p.accent else p.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // Expandable search bar
        AnimatedVisibility(visible = searchOpen) {
            BentoCard(
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 10.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { viewModel.setTransferSearchQuery(it) },
                    placeholder = { Text("Filter transfers...", color = p.textSecondary, fontSize = 14.sp) },
                    singleLine = true,
                    leadingIcon = {
                        Icon(Icons.Rounded.Search, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp))
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { viewModel.setTransferSearchQuery("") }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear", tint = p.textSecondary, modifier = Modifier.size(18.dp))
                            }
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
                        unfocusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
                        focusedTextColor = p.textPrimary,
                        unfocusedTextColor = p.textPrimary,
                        cursorColor = p.accent
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // Filter pills
        BentoCard(
            shape = CircleShape,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TransferFilter.entries.forEach { f ->
                    val active = filter == f
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(if (active) p.accent else androidx.compose.ui.graphics.Color.Transparent)
                            .clickable { viewModel.setTransferFilter(f) }
                            .padding(vertical = 7.dp)
                            .testTag("filter_${f.label.lowercase()}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = f.label,
                            color = if (active) p.accentFg else p.textSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        // Speed totals bar
        if (settings.speedTotals) {
            BentoCard(
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowDownward,
                            contentDescription = null,
                            tint = p.accent,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = formatSpeed(totalSpeedBytes),
                            style = UdmMonoTextStyle,
                            color = p.textPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(8.dp))
                            .background(p.surface2)
                            .clickable { viewModel.pauseAllDownloads() }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text("Pause all", color = p.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Transfers List
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (filtered.isEmpty()) {
                item {
                    BentoCard(
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .dotMatrixBackground(p.borderSubtle)
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(p.surface2),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Rounded.Inbox, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(20.dp))
                            }
                            Spacer(Modifier.height(10.dp))
                            Text("No transfers found", color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(3.dp))
                            Text("Tap + to add a new download link.", color = p.textSecondary, fontSize = 12.sp)
                        }
                    }
                }
            } else {
                items(filtered, key = { it.id }, contentType = { "transfer_item" }) { item ->
                    TransferItemCard(
                        item = item,
                        settings = settings,
                        onTogglePauseResume = { viewModel.togglePauseResume(item) },
                        onOpenMenu = { menuTarget = item },
                        onCardClick = {
                            if (item.status == DownloadStatus.FINISHED) {
                                openCompletedItem(context, viewModel, item)
                            } else {
                                menuTarget = item
                            }
                        }
                    )
                }
            }
        }
    }

        // Floating 3-Dot Menu (matching reference screenshot sheet layout & exact 10 items)
        TransferMenuRightSheet(
            item = menuTarget,
            onDismiss = { menuTarget = null },
            onOpen = { item ->
                menuTarget = null
                openCompletedItem(context, viewModel, item)
            },
            onShare = { item ->
                menuTarget = null
                val intent = viewModel.downloadEngine.shareFileIntent(item)
                if (intent != null) {
                    context.startActivity(Intent.createChooser(intent, "Share ${item.fileName}"))
                } else {
                    copyToClipboard(context, item.url)
                    viewModel.showToast("Link copied to share")
                }
            },
            onOpenFolder = { item ->
                menuTarget = null
                val intent = viewModel.downloadEngine.openFolderIntent(item)
                runCatching {
                    context.startActivity(intent)
                }.onFailure {
                    viewModel.showToast("Saved in ${item.saveFolder}")
                }
            },
            onRedownload = { item ->
                menuTarget = null
                viewModel.downloadEngine.redownload(item.id)
                viewModel.showToast("Redownloading ${item.fileName}")
            },
            onRedownloadOptions = { item ->
                menuTarget = null
                redownloadOptsTarget = item
            },
            onCopyLink = { item ->
                menuTarget = null
                copyToClipboard(context, item.url)
                viewModel.showToast("Download link copied")
            },
            onFileOps = { item ->
                menuTarget = null
                fileOpsTarget = item
            },
            onProperties = { item ->
                menuTarget = null
                propertiesTarget = item
            },
            onRemove = { item ->
                menuTarget = null
                viewModel.downloadEngine.removeDownload(item.id, deleteLocalFile = false)
                viewModel.showToast("Removed from list")
            },
            onDeleteAndRemove = { item ->
                menuTarget = null
                viewModel.downloadEngine.removeDownload(item.id, deleteLocalFile = true)
                viewModel.showToast("File deleted & removed")
            }
        )
    }

    // Copy / Move / Rename File(s) Dialog
    fileOpsTarget?.let { item ->
        var newName by remember(item.id) { mutableStateOf(item.fileName) }
        var targetFolder by remember(item.id) { mutableStateOf(item.saveFolder) }
        UdmDialogShell(
            title = "Copy / Move / Rename",
            subtitle = item.fileName,
            icon = Icons.Rounded.Folder,
            onDismiss = { fileOpsTarget = null }
        ) {
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                label = { Text("File name", fontSize = 12.sp) },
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
                value = targetFolder,
                onValueChange = { targetFolder = it },
                label = { Text("Target folder", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = p.accent,
                    unfocusedBorderColor = p.borderSubtle,
                    focusedTextColor = p.textPrimary,
                    unfocusedTextColor = p.textPrimary
                )
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (newName.isNotBlank()) {
                            viewModel.downloadEngine.renameDownload(item.id, newName.trim())
                            viewModel.showToast("File renamed")
                        }
                        fileOpsTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("Rename", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }

                Button(
                    onClick = {
                        val folder = targetFolder.trim()
                        if (folder.isNotBlank()) {
                            coroutineScope.launch {
                                val ok = viewModel.downloadEngine.moveDownloadToFolder(item.id, folder)
                                viewModel.showToast(if (ok) "File moved" else "Move failed or file unavailable")
                            }
                        }
                        fileOpsTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.textPrimary),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("Move", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }

                Button(
                    onClick = {
                        val folder = targetFolder.trim()
                        val copyName = newName.trim().ifBlank { item.fileName }
                        if (folder.isNotBlank()) {
                            coroutineScope.launch {
                                val ok = viewModel.downloadEngine.copyDownloadToFolder(
                                    item.id,
                                    folder,
                                    copyName
                                )
                                viewModel.showToast(if (ok) "File copied" else "Copy failed or file unavailable")
                            }
                        }
                        fileOpsTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("Copy", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }

    // Redownload with additional options Dialog
    redownloadOptsTarget?.let { item ->
        var name by remember(item.id) { mutableStateOf(item.fileName) }
        var folder by remember(item.id) { mutableStateOf(item.saveFolder) }
        var parts by remember(item.id) { mutableFloatStateOf(item.partsCount.toFloat()) }
        var referer by remember(item.id) {
            mutableStateOf(DownloadEngine.decodeHeaders(item.headersJson)["Referer"] ?: item.pageUrl)
        }
        var wifiOnly by remember(item.id) { mutableStateOf(settings.networkMode == "Wi-Fi only") }
        var retry by remember(item.id) { mutableStateOf(settings.autoRetry) }
        var useProxy by remember(item.id) { mutableStateOf(false) }
        var proxyHost by remember(item.id) { mutableStateOf("") }
        var proxyPort by remember(item.id) { mutableStateOf("8080") }

        UdmDialogShell(
            title = "Redownload options",
            subtitle = item.fileName,
            icon = Icons.Rounded.Tune,
            onDismiss = { redownloadOptsTarget = null }
        ) {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("File name", fontSize = 12.sp) },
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
                    value = folder,
                    onValueChange = { folder = it },
                    label = { Text("Save folder", fontSize = 12.sp) },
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
                    value = referer,
                    onValueChange = { referer = it },
                    label = { Text("Referer header", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = p.accent,
                        unfocusedBorderColor = p.borderSubtle,
                        focusedTextColor = p.textPrimary,
                        unfocusedTextColor = p.textPrimary
                    )
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Connections", color = p.textSecondary, fontSize = 12.sp)
                    Text("${parts.toInt()} parts", color = p.accent, style = UdmMonoTextStyle, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = parts,
                    onValueChange = { parts = it },
                    valueRange = 1f..32f,
                    colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent)
                )
                BentoCard(shape = RoundedCornerShape(12.dp), backgroundColor = p.input) {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { wifiOnly = !wifiOnly }.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Wi-Fi only", color = p.textPrimary, fontSize = 12.sp)
                            UdmSwitch(checked = wifiOnly, onCheckedChange = { wifiOnly = it }, contentDesc = "Wi-Fi only")
                        }
                        HairlineDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { retry = !retry }.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Auto-retry", color = p.textPrimary, fontSize = 12.sp)
                            UdmSwitch(checked = retry, onCheckedChange = { retry = it }, contentDesc = "Auto-retry")
                        }
                        HairlineDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { useProxy = !useProxy }.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Use proxy", color = p.textPrimary, fontSize = 12.sp)
                            UdmSwitch(checked = useProxy, onCheckedChange = { useProxy = it }, contentDesc = "Use proxy")
                        }
                    }
                }
                if (useProxy) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = proxyHost, onValueChange = { proxyHost = it },
                            label = { Text("Proxy host", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                        )
                        OutlinedTextField(
                            value = proxyPort, onValueChange = { proxyPort = it.filter { c -> c.isDigit() } },
                            label = { Text("Port", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.width(88.dp),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                        )
                    }
                }
                if (item.pageUrl.isNotBlank()) {
                    Button(
                        onClick = {
                            redownloadOptsTarget = null
                            viewModel.beginRefreshLinkFlow(item)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = p.surface2, contentColor = p.accent),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Refresh link in Browser", fontWeight = FontWeight.SemiBold, fontSize = 12.sp) }
                }
                Button(
                    onClick = {
                        viewModel.downloadEngine.redownload(
                            id = item.id,
                            newName = name.trim(),
                            newFolder = folder.trim(),
                            newParts = parts.toInt(),
                            newReferer = referer.trim().ifBlank { null },
                            wifiOnly = wifiOnly,
                            retry = retry,
                            proxyHost = if (useProxy) proxyHost.trim() else "",
                            proxyPort = proxyPort.toIntOrNull() ?: 8080
                        )
                        redownloadOptsTarget = null
                        viewModel.showToast("Redownload started")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Start Redownload", fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    // Properties Dialog
    propertiesTarget?.let { item ->
        val category = remember(item.fileName, item.isHls) {
            DownloadEngine.resolveCategoryForFile(item.fileName, item.isHls)
        }
        val chunksFlow = remember(item.id) { viewModel.downloadEngine.observeChunks(item.id) }
        val liveChunks by chunksFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        UdmDialogShell(
            title = "Properties",
            subtitle = item.fileName,
            icon = Icons.Rounded.Info,
            onDismiss = { propertiesTarget = null }
        ) {
            BentoCard(shape = RoundedCornerShape(16.dp), backgroundColor = p.input) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PropRow("Status", item.status.name)
                    PropRow("Category", category)
                    PropRow("Size", "${formatBytes(item.downloadedBytes)} / ${if (item.totalBytes > 0) formatBytes(item.totalBytes) else "Unknown"}")
                    PropRow("Connections", "${item.partsCount} simultaneous parts")
                    PropRow("Resume support", if (item.supportsRange) "Byte-range (per-part disk)" else if (item.isHls) "Segment resume" else "Single stream")
                    PropRow("Save folder", item.saveFolder)
                    if (liveChunks.isNotEmpty()) {
                        HairlineDivider()
                        MultiPartProgressGrid(chunks = liveChunks)
                    }
                    if (item.errorMessage.isNotBlank()) {
                        PropRow("Note", item.errorMessage)
                    }
                    HairlineDivider()
                    Text("URL", color = p.textSecondary, fontSize = 11.sp)
                    Text(item.url, style = UdmMonoTextStyle, color = p.textPrimary, fontSize = 11.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
            }
            if (item.status != DownloadStatus.FINISHED && item.pageUrl.isNotBlank()) {
                Button(
                    onClick = {
                        propertiesTarget = null
                        viewModel.beginRefreshLinkFlow(item)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.accentSoft, contentColor = p.accent),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Refresh link in Browser", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun PropRow(label: String, value: String) {
    val p = LocalUdmPalette.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = p.textSecondary, fontSize = 12.sp)
        Text(value, color = p.textPrimary, style = UdmMonoTextStyle, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun MultiPartProgressGrid(chunks: List<DownloadChunkEntity>) {
    val p = LocalUdmPalette.current
    val doneCount = remember(chunks) { chunks.count { it.completed } }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Parts on disk", color = p.textSecondary, fontSize = 11.sp)
            Text(
                "$doneCount / ${chunks.size} done",
                color = p.accent,
                style = UdmMonoTextStyle,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        val rows = remember(chunks) { chunks.chunked(8) }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            rows.forEach { rowChunks ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    rowChunks.forEach { chunk ->
                        val totalLen = (chunk.endByte - chunk.startByte + 1L).coerceAtLeast(1L)
                        val doneLen = (chunk.currentByte - chunk.startByte).coerceIn(0L, totalLen)
                        val fraction = if (chunk.completed) 1f else (doneLen.toFloat() / totalLen.toFloat()).coerceIn(0f, 1f)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(8.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(p.surface2)
                        ) {
                            if (fraction > 0f) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(fraction)
                                        .height(8.dp)
                                        .background(if (chunk.completed) p.textPrimary else p.accent)
                                )
                            }
                        }
                    }
                    repeat((8 - rowChunks.size).coerceAtLeast(0)) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferItemCard(
    item: DownloadEntity,
    settings: UdmSettings,
    onTogglePauseResume: () -> Unit,
    onOpenMenu: () -> Unit,
    onCardClick: () -> Unit
) {
    val p = LocalUdmPalette.current
    val pct = when {
        item.status == DownloadStatus.FINISHED -> 100
        item.totalBytes > 0L -> ((item.downloadedBytes * 100L) / item.totalBytes).toInt().coerceIn(0, 100)
        else -> 0
    }
    val isDownloading = item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.MUXING || item.status == DownloadStatus.QUEUED
    val isFinished = item.status == DownloadStatus.FINISHED
    val isError = item.status == DownloadStatus.ERROR

    val barColor = when {
        isFinished -> p.textPrimary
        isError -> p.danger
        isDownloading -> p.accent
        else -> p.textSecondary
    }

    val totStr = when {
        item.totalBytes > 0L -> formatBytes(item.totalBytes)
        item.isHls -> "Stream"
        else -> "Unknown"
    }
    val sizeProgressStr = if (item.totalBytes > 0L) {
        "${formatBytes(item.downloadedBytes)} / $totStr ($pct%)"
    } else {
        "${formatBytes(item.downloadedBytes)} / $totStr"
    }

    val leftMeta = if (settings.downloadPageStyle == DownloadPageStyle.COMPACT) {
        when (item.status) {
            DownloadStatus.FINISHED -> "${formatBytes(item.totalBytes.coerceAtLeast(item.downloadedBytes))} • Finished"
            DownloadStatus.DOWNLOADING -> "$sizeProgressStr • ${formatSpeed(item.speedBytesPerSec)} • ${formatEta(item)}"
            DownloadStatus.MUXING -> "${formatBytes(item.downloadedBytes)} • Converting MP4"
            DownloadStatus.QUEUED -> "$sizeProgressStr • Queued"
            DownloadStatus.ERROR -> item.errorMessage.ifBlank { "Error • Tap menu to Refresh link" }
            DownloadStatus.PAUSED -> if (item.errorMessage.isNotBlank()) item.errorMessage else "$sizeProgressStr • Paused"
        }
    } else {
        when (item.status) {
            DownloadStatus.FINISHED -> "${formatBytes(item.totalBytes.coerceAtLeast(item.downloadedBytes))} • Finished"
            DownloadStatus.DOWNLOADING -> "$sizeProgressStr • ${formatSpeed(item.speedBytesPerSec)} • ${formatEta(item)}"
            DownloadStatus.MUXING -> "${formatBytes(item.downloadedBytes)} / $totStr • Muxing MP4"
            DownloadStatus.QUEUED -> "$sizeProgressStr • Queued"
            DownloadStatus.ERROR -> item.errorMessage.ifBlank { "Failed • Tap Refresh link" }
            DownloadStatus.PAUSED -> "$sizeProgressStr • Paused"
        }
    }

    BentoCard(
        shape = RoundedCornerShape(16.dp),
        borderColor = if (isError) p.dangerBorder else p.borderSubtle,
        onClick = onCardClick,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_card_${item.id}")
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (settings.showFileIcons) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isDownloading) p.accentSoft else p.surface2)
                            .border(
                                1.dp,
                                if (isDownloading) p.accent else if (isError) p.danger else p.borderSubtle,
                                RoundedCornerShape(10.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = when {
                                isFinished -> Icons.Rounded.Check
                                isError -> Icons.Rounded.ErrorOutline
                                else -> Icons.Rounded.Download
                            },
                            contentDescription = item.status.name,
                            tint = if (isDownloading) p.accent else if (isError) p.danger else p.textPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                Text(
                    text = item.fileName,
                    color = p.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = settings.nameLines.maxLines,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!isFinished) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(p.surface2)
                                .clickable { onTogglePauseResume() }
                                .testTag("toggle_transfer_${item.id}"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isDownloading) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (isDownloading) "Pause" else "Resume",
                                tint = if (isDownloading) p.accent else p.textPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onOpenMenu() }
                            .testTag("menu_transfer_${item.id}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = "More options",
                            tint = p.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            HatchedProgressBar(progress = pct / 100f, fillColor = barColor)
            Spacer(Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = leftMeta,
                    style = UdmMonoTextStyle,
                    color = if (isError) p.danger else p.textSecondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (item.status != DownloadStatus.DOWNLOADING) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "$pct%",
                        style = UdmMonoTextStyle,
                        color = when {
                            isFinished -> p.textPrimary
                            isError -> p.danger
                            else -> p.textSecondary
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun TransferMenuRightSheet(
    item: DownloadEntity?,
    onDismiss: () -> Unit,
    onOpen: (DownloadEntity) -> Unit,
    onShare: (DownloadEntity) -> Unit,
    onOpenFolder: (DownloadEntity) -> Unit,
    onRedownload: (DownloadEntity) -> Unit,
    onRedownloadOptions: (DownloadEntity) -> Unit,
    onCopyLink: (DownloadEntity) -> Unit,
    onFileOps: (DownloadEntity) -> Unit,
    onProperties: (DownloadEntity) -> Unit,
    onRemove: (DownloadEntity) -> Unit,
    onDeleteAndRemove: (DownloadEntity) -> Unit
) {
    val p = LocalUdmPalette.current
    var dragAccum by remember { mutableFloatStateOf(0f) }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(visible = item != null, enter = fadeIn(), exit = fadeOut()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.62f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onDismiss() }
            )
        }

        AnimatedVisibility(
            visible = item != null,
            enter = fadeIn() + slideInHorizontally(initialOffsetX = { it / 2 }),
            exit = fadeOut() + slideOutHorizontally(targetOffsetX = { it / 2 }),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 16.dp, top = 16.dp, bottom = 16.dp)
        ) {
            item?.let { target ->
                val sheetShape = RoundedCornerShape(16.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth(0.76f)
                        .wrapContentHeight()
                        .heightIn(max = 580.dp)
                        .clip(sheetShape)
                        .background(p.surface2, sheetShape)
                        .border(1.dp, p.borderStrong, sheetShape)
                        .pointerInput(Unit) {
                            detectHorizontalDragGestures(
                                onDragStart = { dragAccum = 0f },
                                onHorizontalDrag = { _, dragAmount ->
                                    dragAccum += dragAmount
                                    if (dragAccum > 80f) {
                                        dragAccum = 0f
                                        onDismiss()
                                    }
                                }
                            )
                        }
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 10.dp)
                        .testTag("transfer_right_sheet")
                ) {
                    MenuActionRow("Open") { onOpen(target) }
                    MenuActionRow("Share") { onShare(target) }
                    MenuActionRow("Open folder") { onOpenFolder(target) }
                    MenuActionRow("Redownload") { onRedownload(target) }
                    MenuActionRow("Redownload with additional options") { onRedownloadOptions(target) }
                    MenuActionRow("Copy download link") { onCopyLink(target) }
                    MenuActionRow("Copy/Move/Rename file(s)") { onFileOps(target) }
                    MenuActionRow("Properties") { onProperties(target) }
                    MenuActionRow("Remove", textColor = p.danger) { onRemove(target) }
                    MenuActionRow("Delete file & remove", textColor = p.danger) { onDeleteAndRemove(target) }
                }
            }
        }
    }
}

@Composable
private fun MenuActionRow(
    label: String,
    textColor: Color? = null,
    onClick: () -> Unit
) {
    val p = LocalUdmPalette.current
    Text(
        text = label,
        color = textColor ?: p.textPrimary,
        fontSize = 15.sp,
        fontWeight = FontWeight.Normal,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 22.dp, vertical = 14.dp)
    )
}

@Composable
fun UdmDialogShell(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onDismiss: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    val p = LocalUdmPalette.current
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = p.surface,
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(1.dp, p.borderSubtle),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(p.accentSoft)
                                .border(1.dp, p.accent, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(icon, contentDescription = null, tint = p.accent, modifier = Modifier.size(18.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(title, color = p.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (subtitle.isNotBlank()) {
                                Text(subtitle, color = p.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(p.surface2)
                            .clickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = p.textSecondary, modifier = Modifier.size(16.dp))
                    }
                }
                content()
            }
        }
    }
}

private fun openCompletedItem(context: Context, viewModel: UdmViewModel, item: DownloadEntity) {
    if (item.status != DownloadStatus.FINISHED) {
        viewModel.showToast("Download not finished yet")
        return
    }
    val intent = viewModel.downloadEngine.openFileIntent(item)
    if (intent != null) {
        runCatching { context.startActivity(intent) }.onFailure {
            viewModel.showToast("No app found to open ${item.fileName}")
        }
    } else {
        viewModel.showToast("File unavailable on disk")
    }
}

fun copyToClipboard(context: Context, text: String, isSensitive: Boolean = false) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = ClipData.newPlainText("UDM", text).apply {
        if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
    }
    cm?.setPrimaryClip(clip)
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> "%.2f GB".format(gb)
        mb >= 1.0 -> "%.1f MB".format(mb)
        kb >= 1.0 -> "%.0f KB".format(kb)
        else -> "$bytes B"
    }
}

fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0.0 MB/s"
    val mb = bytesPerSec / (1024.0 * 1024.0)
    return if (mb >= 0.1) "%.1f MB/s".format(mb) else "${bytesPerSec / 1024} KB/s"
}

private fun formatEta(item: DownloadEntity): String {
    if (item.speedBytesPerSec <= 0L || item.totalBytes <= 0L) return "Calculating"
    val rem = (item.totalBytes - item.downloadedBytes).coerceAtLeast(0L)
    val sec = (rem / item.speedBytesPerSec).coerceAtLeast(1L)
    val m = sec / 60L
    val s = sec % 60L
    return if (m > 0L) "${m}m ${s}s" else "${s}s"
}
