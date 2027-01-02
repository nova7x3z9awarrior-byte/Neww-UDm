package com.example.ui.transfers

import android.content.Intent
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.UdmSettings
import com.example.download.BulkQueueState
import com.example.download.DownloadLiveTelemetry
import com.example.download.DownloadProgressTracker
import com.example.download.QueueMoveAction
import com.example.ui.TransferFilter
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.dotMatrixBackground
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private data class TransferSummary(
    val hiddenCount: Int,
    val isDownloading: Boolean,
    val hasQueued: Boolean,
    val hasPaused: Boolean,
    val hasFinished: Boolean
)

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
    val haptics = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()
    val scrollTopTick by viewModel.transfersScrollTopTick.collectAsStateWithLifecycle()

    var menuTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var renameTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var fileOpsTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var propertiesTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var redownloadOptsTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var speedCapTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var containerTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var deleteConfirmTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    var showClearFinishedConfirm by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var showBulkDeleteDialog by remember { mutableStateOf(false) }
    val isSelectionMode = selectedIds.isNotEmpty()

    val listState = rememberLazyListState()

    val showHidden by viewModel.showHiddenTransfers.collectAsStateWithLifecycle()
    var showVaultUnlockDialog by remember { mutableStateOf(false) }

    // Maglev Undo window state for list-only removals (single & bulk).
    var pendingUndoIds by remember { mutableStateOf(emptySet<String>()) }
    var pendingUndoLabel by remember { mutableStateOf("") }
    var pendingUndoWindowMs by remember { mutableStateOf(com.maglev.engine.util.UndoWindow.UNDO_BASE_MS) }
    var pendingUndoToken by remember { mutableStateOf(0) }

    val currentUndoIds by androidx.compose.runtime.rememberUpdatedState(pendingUndoIds)
    fun flushPendingUndoNow() {
        val ids = currentUndoIds
        if (ids.isNotEmpty()) {
            pendingUndoIds = emptySet()
            pendingUndoLabel = ""
            viewModel.downloadEngine.removeDownloads(ids.toList(), deleteLocalFile = false) { _, _ -> }
        }
    }

    LaunchedEffect(pendingUndoToken) {
        if (pendingUndoIds.isNotEmpty()) {
            kotlinx.coroutines.delay(pendingUndoWindowMs)
            flushPendingUndoNow()
        }
    }

    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { flushPendingUndoNow() }
    }

    val summary = remember(transfers) {
        var hidden = 0
        var downloading = false
        var queued = false
        var paused = false
        var finished = false
        for (item in transfers) {
            if (item.hiddenFile) hidden++
            when (item.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.MUXING -> downloading = true
                DownloadStatus.QUEUED -> queued = true
                DownloadStatus.PAUSED -> paused = true
                DownloadStatus.FINISHED -> finished = true
                else -> Unit
            }
        }
        TransferSummary(
            hiddenCount = hidden,
            isDownloading = downloading,
            hasQueued = queued,
            hasPaused = paused,
            hasFinished = finished
        )
    }

    val filtered = remember(transfers, filter, searchQuery, sortNewest, showHidden, pendingUndoIds) {
        val base = transfers.filter { item ->
            if (item.id in pendingUndoIds) return@filter false
            val matchesVault = if (showHidden) item.hiddenFile else !item.hiddenFile
            val matchesFilter = when (filter) {
                TransferFilter.ALL -> true
                TransferFilter.DOWNLOADING -> item.status == DownloadStatus.DOWNLOADING ||
                    item.status == DownloadStatus.QUEUED ||
                    item.status == DownloadStatus.MUXING
                TransferFilter.PAUSED -> item.status == DownloadStatus.PAUSED || item.status == DownloadStatus.ERROR
                TransferFilter.FINISHED -> item.status == DownloadStatus.FINISHED
            }
            val matchesQuery = searchQuery.isBlank() || item.fileName.contains(searchQuery, ignoreCase = true)
            matchesVault && matchesFilter && matchesQuery
        }
        if (sortNewest) base else base.reversed()
    }

    LaunchedEffect(transfers) {
        if (selectedIds.isNotEmpty()) {
            val liveIds = transfers.map { it.id }.toSet()
            val pruned = selectedIds.intersect(liveIds)
            if (pruned.size != selectedIds.size) {
                selectedIds = pruned
            }
        }
    }

    val allVisibleSelected = remember(filtered, selectedIds) {
        filtered.isNotEmpty() && filtered.all { it.id in selectedIds }
    }

    LaunchedEffect(scrollTopTick, sortNewest) {
        if (filtered.isNotEmpty()) {
            listState.scrollToItem(0)
        }
    }

    BackHandler(enabled = menuTarget != null || isSelectionMode) {
        if (menuTarget != null) {
            menuTarget = null
        } else {
            selectedIds = emptySet()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (isSelectionMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 14.dp)
                        .testTag("transfers_selection_header"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        BentoCard(
                            shape = RoundedCornerShape(12.dp),
                            onClick = { selectedIds = emptySet() },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(40.dp)
                                .testTag("selection_close_btn")
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Cancel selection",
                                    tint = p.textPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        Text(
                            text = "${selectedIds.size} selected",
                            color = p.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.testTag("selection_count_text")
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BentoCard(
                            shape = RoundedCornerShape(12.dp),
                            backgroundColor = if (allVisibleSelected) p.accentSoft else null,
                            borderColor = if (allVisibleSelected) p.accent else p.borderSubtle,
                            onClick = {
                                val visibleIds = filtered.map { it.id }.toSet()
                                selectedIds = if (allVisibleSelected) {
                                    selectedIds - visibleIds
                                } else {
                                    selectedIds + visibleIds
                                }
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(40.dp)
                                .testTag("selection_select_all_btn")
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.SelectAll,
                                    contentDescription = if (allVisibleSelected) "Deselect all" else "Select all",
                                    tint = if (allVisibleSelected) p.accent else p.textPrimary,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                        BentoCard(
                            shape = RoundedCornerShape(12.dp),
                            backgroundColor = p.dangerBg,
                            borderColor = p.dangerBorder,
                            onClick = { showBulkDeleteDialog = true },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(40.dp)
                                .testTag("selection_delete_btn")
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Outlined.DeleteOutline,
                                    contentDescription = "Delete selected downloads",
                                    tint = p.danger,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }
                }
            } else {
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
                        if (summary.hiddenCount > 0 || showHidden) {
                            BentoCard(
                                shape = RoundedCornerShape(12.dp),
                                borderColor = if (showHidden) p.accent else p.borderSubtle,
                                onClick = {
                                    if (showHidden) {
                                        viewModel.setShowHiddenTransfers(false)
                                    } else if (viewModel.isVaultLocked()) {
                                        showVaultUnlockDialog = true
                                    } else {
                                        viewModel.setShowHiddenTransfers(true)
                                    }
                                },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .size(40.dp)
                                    .testTag("hidden_vault_toggle_btn")
                            ) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (showHidden) Icons.Rounded.Folder else Icons.Rounded.Lock,
                                        contentDescription = if (showHidden) "Exit hidden vault" else "Open hidden vault",
                                        tint = if (showHidden) p.accent else p.textSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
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
            }

            TransfersControlBar(
                totalSpeedFlow = viewModel.totalNetworkSpeedBps,
                bulkQueueStateFlow = viewModel.bulkQueueState,
                isDownloading = summary.isDownloading,
                hasQueued = summary.hasQueued,
                hasPaused = summary.hasPaused,
                onPauseAll = { viewModel.pauseAllDownloads() },
                onResumeAll = { viewModel.resumeAllPausedDownloads() },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 10.dp)
            )

            if (showVaultUnlockDialog) {
                VaultUnlockDialog(
                    viewModel = viewModel,
                    onDismiss = { showVaultUnlockDialog = false },
                    onUnlocked = {
                        showVaultUnlockDialog = false
                        viewModel.setShowHiddenTransfers(true)
                    }
                )
            }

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
                            focusedBorderColor = Color.Transparent,
                            unfocusedBorderColor = Color.Transparent,
                            focusedTextColor = p.textPrimary,
                            unfocusedTextColor = p.textPrimary,
                            cursorColor = p.accent
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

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
                                .background(if (active) p.accent else Color.Transparent)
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

            if ((summary.hasQueued && !summary.isDownloading) || summary.hasFinished) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (summary.hasQueued && !summary.isDownloading) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(10.dp))
                                .background(p.accentSoft)
                                .clickable { viewModel.startQueuedDownloads() }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                                .testTag("start_queue_btn")
                        ) {
                            Text("Start queue", color = p.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (summary.hasFinished) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(10.dp))
                                .background(p.surface2)
                                .clickable { showClearFinishedConfirm = true }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                                .testTag("clear_finished_btn")
                        ) {
                            Text("Clear finished", color = p.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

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
                        val finishedElapsed = if (item.status == DownloadStatus.FINISHED) {
                            viewModel.downloadEngine.getTimerSnapshot(item.id)?.completedTotalElapsedMs ?: 0L
                        } else {
                            0L
                        }
                        val isSelected = item.id in selectedIds
                        LiveTransferItemRow(
                            item = item,
                            telemetryMapFlow = viewModel.downloadTelemetry,
                            settings = settings,
                            finishedElapsedMs = finishedElapsed,
                            isSelectionMode = isSelectionMode,
                            isSelected = isSelected,
                            onTogglePauseResume = { viewModel.togglePauseResume(item) },
                            onOpenMenu = { menuTarget = item },
                            onCardClick = {
                                if (isSelectionMode) {
                                    selectedIds = if (isSelected) selectedIds - item.id else selectedIds + item.id
                                } else if (item.status == DownloadStatus.FINISHED) {
                                    openCompletedItem(context, viewModel, item)
                                } else {
                                    menuTarget = item
                                }
                            },
                            onLongClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                selectedIds = if (isSelected) selectedIds - item.id else selectedIds + item.id
                            }
                        )
                    }
                }
            }
        }

        if (pendingUndoIds.isNotEmpty()) {
            androidx.compose.material3.Surface(
                shape = RoundedCornerShape(16.dp),
                color = p.surface2,
                shadowElevation = 8.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 16.dp, end = 78.dp, bottom = 18.dp)
                    .fillMaxWidth()
                    .border(1.dp, p.borderStrong, RoundedCornerShape(16.dp))
                    .testTag("undo_remove_bar")
            ) {
                Row(
                    modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = pendingUndoLabel,
                        color = p.textPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    androidx.compose.material3.TextButton(
                        onClick = {
                            pendingUndoIds = emptySet()
                            pendingUndoLabel = ""
                            viewModel.showToast("Restored")
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("undo_remove_button")
                    ) {
                        Text("Undo", color = p.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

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
            onRefreshLink = { item ->
                menuTarget = null
                viewModel.beginRefreshLinkFlow(item)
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
            onRename = { item ->
                menuTarget = null
                renameTarget = item
            },
            onFileOps = { item ->
                menuTarget = null
                fileOpsTarget = item
            },
            onProperties = { item ->
                menuTarget = null
                propertiesTarget = item
            },
            onMoveToTop = { item ->
                menuTarget = null
                viewModel.moveDownloadPriority(item.id, QueueMoveAction.TOP)
            },
            onMoveUp = { item ->
                menuTarget = null
                viewModel.moveDownloadPriority(item.id, QueueMoveAction.UP)
            },
            onMoveDown = { item ->
                menuTarget = null
                viewModel.moveDownloadPriority(item.id, QueueMoveAction.DOWN)
            },
            onSpeedCap = { item ->
                menuTarget = null
                speedCapTarget = item
            },
            onOutputContainer = { item ->
                menuTarget = null
                containerTarget = item
            },
            onRemove = { item ->
                menuTarget = null
                flushPendingUndoNow()
                pendingUndoWindowMs = com.maglev.engine.util.UndoWindow.singleUndoWindowMs()
                pendingUndoLabel = "Removed ${item.fileName}"
                pendingUndoIds = setOf(item.id)
                pendingUndoToken++
            },
            onDeleteAndRemove = { item ->
                menuTarget = null
                deleteConfirmTarget = item
            }
        )
    }

    deleteConfirmTarget?.let { item ->
        com.example.ui.components.ConfirmDestructiveDialog(
            title = "Delete file permanently?",
            subtitle = item.fileName,
            message = "This will remove \"${item.fileName}\" from your phone storage (including Downloads and partial files) and delete it from the list. This cannot be undone.",
            confirmLabel = "Delete",
            cancelLabel = "Cancel",
            onConfirm = {
                deleteConfirmTarget = null
                viewModel.downloadEngine.removeDownload(item.id, deleteLocalFile = true) { allDeleted ->
                    if (allDeleted) {
                        viewModel.showToast("File deleted completely from device")
                    } else {
                        viewModel.showToast("Removed from list; Android blocked deleting an external file copy")
                    }
                }
            },
            onDismiss = { deleteConfirmTarget = null }
        )
    }

    if (showClearFinishedConfirm) {
        com.example.ui.components.ConfirmDestructiveDialog(
            title = "Clear finished downloads?",
            message = "This removes completed entries from the Transfers list. Your saved files stay on the device.",
            confirmLabel = "Clear",
            cancelLabel = "Cancel",
            onConfirm = {
                showClearFinishedConfirm = false
                viewModel.clearFinishedDownloads()
                viewModel.showToast("Finished downloads cleared")
            },
            onDismiss = { showClearFinishedConfirm = false }
        )
    }

    if (showBulkDeleteDialog && selectedIds.isNotEmpty()) {
        val count = selectedIds.size
        BulkDeleteDownloadsDialog(
            selectedCount = count,
            onConfirm = { deletePermanently ->
                val idsToDelete = selectedIds.toList()
                showBulkDeleteDialog = false
                selectedIds = emptySet()
                if (!deletePermanently) {
                    flushPendingUndoNow()
                    val noun = if (idsToDelete.size == 1) "download" else "downloads"
                    pendingUndoWindowMs = com.maglev.engine.util.UndoWindow.batchUndoWindowMs()
                    pendingUndoLabel = "Removed ${idsToDelete.size} $noun"
                    pendingUndoIds = idsToDelete.toSet()
                    pendingUndoToken++
                } else {
                    viewModel.downloadEngine.removeDownloads(
                        ids = idsToDelete,
                        deleteLocalFile = true
                    ) { removedCount, blockedCount ->
                        val noun = if (removedCount == 1) "download" else "downloads"
                        if (blockedCount == 0) {
                            viewModel.showToast("Permanently deleted $removedCount $noun")
                        } else {
                            viewModel.showToast(
                                "Removed $removedCount from list; Android blocked deleting $blockedCount external file(s)"
                            )
                        }
                    }
                }
            },
            onDismiss = { showBulkDeleteDialog = false }
        )
    }

    speedCapTarget?.let { item ->
        SpeedCapDialog(item = item, viewModel = viewModel, onDismiss = { speedCapTarget = null })
    }
    containerTarget?.let { item ->
        OutputContainerDialog(item = item, viewModel = viewModel, onDismiss = { containerTarget = null })
    }
    renameTarget?.let { item ->
        RenameFileDialog(item = item, viewModel = viewModel, onDismiss = { renameTarget = null })
    }
    fileOpsTarget?.let { item ->
        FileOpsDialog(item = item, viewModel = viewModel, coroutineScope = coroutineScope, onDismiss = { fileOpsTarget = null })
    }
    redownloadOptsTarget?.let { item ->
        RedownloadOptionsDialog(item = item, settings = settings, viewModel = viewModel, onDismiss = { redownloadOptsTarget = null })
    }
    propertiesTarget?.let { item ->
        PropertiesDialog(item = item, viewModel = viewModel, onDismiss = { propertiesTarget = null })
    }
}

@Composable
private fun TransfersControlBar(
    totalSpeedFlow: StateFlow<Long>,
    bulkQueueStateFlow: StateFlow<BulkQueueState>,
    isDownloading: Boolean,
    hasQueued: Boolean,
    hasPaused: Boolean,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalUdmPalette.current
    val totalSpeed by totalSpeedFlow.collectAsStateWithLifecycle()
    val bulkState by bulkQueueStateFlow.collectAsStateWithLifecycle()

    val canPauseAll = (isDownloading || hasQueued) && !bulkState.isPausingAll
    val canResumeAll = hasPaused && !bulkState.isPausingAll && !bulkState.isResumingAll

    BentoCard(
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.testTag("transfers_control_bar")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.ArrowDownward,
                    contentDescription = "Total download speed",
                    tint = if (totalSpeed > 0L) p.accent else p.textSecondary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "↓ ${DownloadProgressTracker.formatSpeed(totalSpeed)}",
                    style = UdmMonoTextStyle,
                    color = if (totalSpeed > 0L) p.textPrimary else p.textSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("total_download_speed")
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .alpha(if (canResumeAll) 1f else 0.45f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (canResumeAll) p.accentSoft else p.surface2)
                        .clickable(enabled = canResumeAll, onClick = onResumeAll)
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                        .testTag("resume_all_btn"),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "Resume all downloads",
                            tint = if (canResumeAll) p.accent else p.textSecondary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (bulkState.isResumingAll) "Resuming..." else "Resume All",
                            color = if (canResumeAll) p.accent else p.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .alpha(if (canPauseAll) 1f else 0.45f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(p.surface2)
                        .clickable(enabled = canPauseAll, onClick = onPauseAll)
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                        .testTag("pause_all_btn"),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Pause,
                            contentDescription = "Pause all downloads",
                            tint = if (canPauseAll) p.textPrimary else p.textSecondary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (bulkState.isPausingAll) "Pausing..." else "Pause All",
                            color = if (canPauseAll) p.textPrimary else p.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BulkDeleteDownloadsDialog(
    selectedCount: Int,
    onConfirm: (deletePermanently: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalUdmPalette.current
    var deletePermanently by remember(selectedCount) { mutableStateOf(false) }
    val title = if (selectedCount == 1) "Delete download?" else "Delete $selectedCount downloads?"
    val message = if (deletePermanently) {
        if (selectedCount == 1) {
            "This download and its saved file (including Downloads and partial files) will be permanently deleted from your device. This cannot be undone."
        } else {
            "These $selectedCount downloads and their saved files (including Downloads and partial files) will be permanently deleted from your device. This cannot be undone."
        }
    } else {
        if (selectedCount == 1) {
            "This download will be removed from the list only. Your saved file will remain on your device."
        } else {
            "These $selectedCount downloads will be removed from the list only. Your saved files will remain on your device."
        }
    }

    UdmDialogShell(
        title = title,
        subtitle = if (selectedCount == 1) "1 item selected" else "$selectedCount items selected",
        icon = Icons.Outlined.DeleteOutline,
        onDismiss = onDismiss
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = p.textSecondary
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (deletePermanently) p.dangerBg else p.surface2)
                    .clickable { deletePermanently = !deletePermanently }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .testTag("bulk_delete_permanent_row"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Checkbox(
                    checked = deletePermanently,
                    onCheckedChange = { deletePermanently = it },
                    colors = CheckboxDefaults.colors(
                        checkedColor = p.danger,
                        uncheckedColor = p.textSecondary,
                        checkmarkColor = Color.White
                    ),
                    modifier = Modifier.testTag("bulk_delete_permanent_checkbox")
                )
                Text(
                    text = "Permanently delete (remove from files)",
                    color = if (deletePermanently) p.danger else p.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("confirm_cancel_btn")
                ) {
                    Text("Cancel", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                Button(
                    onClick = { onConfirm(deletePermanently) },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (deletePermanently) p.dangerBg else p.accentSoft,
                        contentColor = if (deletePermanently) p.danger else p.accent
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("confirm_delete_btn")
                ) {
                    Text("Delete", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun LiveTransferItemRow(
    item: DownloadEntity,
    telemetryMapFlow: StateFlow<Map<String, DownloadLiveTelemetry>>,
    settings: UdmSettings,
    finishedElapsedMs: Long = 0L,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
    onTogglePauseResume: () -> Unit,
    onOpenMenu: () -> Unit,
    onCardClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    val isLive = item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.MUXING
    val telemetry = if (isLive) {
        val itemTelemetryFlow = remember(item.id, telemetryMapFlow) {
            telemetryMapFlow.map { it[item.id] }.distinctUntilChanged()
        }
        val state by itemTelemetryFlow.collectAsStateWithLifecycle(initialValue = telemetryMapFlow.value[item.id])
        state
    } else {
        null
    }
    TransferItemCard(
        item = item,
        settings = settings,
        telemetry = telemetry,
        finishedElapsedMs = finishedElapsedMs,
        isSelectionMode = isSelectionMode,
        isSelected = isSelected,
        onTogglePauseResume = onTogglePauseResume,
        onOpenMenu = onOpenMenu,
        onCardClick = onCardClick,
        onLongClick = onLongClick
    )
}
