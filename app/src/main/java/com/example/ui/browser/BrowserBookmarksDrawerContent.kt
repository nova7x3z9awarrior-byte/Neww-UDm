package com.example.ui.browser

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.local.BookmarkEntity
import com.example.data.local.BookmarkFolderEntity
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs

private enum class DrawerBookmarkSort(val label: String) {
    ALPHA("A–Z"),
    NEWEST("Newest"),
    OLDEST("Oldest")
}

private val BADGE_COLORS = listOf(
    Color(0xFFEF4444),
    Color(0xFFF59E0B),
    Color(0xFF10B981),
    Color(0xFF3B82F6),
    Color(0xFF8B5CF6),
    Color(0xFFEC4899),
    Color(0xFF14B8A6),
    Color(0xFFF97316)
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BrowserBookmarksDrawerContent(
    bookmarks: List<BookmarkEntity>,
    folders: List<BookmarkFolderEntity>,
    onBackToMenu: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenInNewTab: (String) -> Unit,
    onOpenInBackgroundTab: (String) -> Unit,
    onOpenInIncognitoTab: (String) -> Unit,
    onCopyLink: (String) -> Unit,
    onSaveBookmark: (id: Long?, title: String, url: String, folderId: Long) -> Unit,
    onDeleteBookmark: (Long) -> Unit,
    onOpenFullManager: () -> Unit,
    activePageTitle: String = "",
    activePageUrl: String = "",
    modifier: Modifier = Modifier
) {
    val p = LocalUdmPalette.current
    val haptics = LocalHapticFeedback.current
    var showSearch by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedFolderId by remember { mutableLongStateOf(-1L) } // -1L = All, 0L = Root
    var sortMode by remember { mutableStateOf(DrawerBookmarkSort.ALPHA) }
    var actionBookmark by remember { mutableStateOf<BookmarkEntity?>(null) }
    var viewBookmark by remember { mutableStateOf<BookmarkEntity?>(null) }
    var editBookmark by remember { mutableStateOf<BookmarkEntity?>(null) }

    BackHandler(enabled = actionBookmark == null && viewBookmark == null && editBookmark == null) {
        if (showSearch) {
            showSearch = false
            searchQuery = ""
        } else {
            onBackToMenu()
        }
    }

    val displayed = remember(bookmarks, searchQuery, sortMode, selectedFolderId) {
        val q = searchQuery.trim()
        val folderFiltered = when {
            selectedFolderId == -1L -> bookmarks
            else -> bookmarks.filter { it.folderId == selectedFolderId }
        }
        val filtered = if (q.isBlank()) {
            folderFiltered
        } else {
            folderFiltered.filter { it.title.contains(q, true) || it.url.contains(q, true) }
        }
        when (sortMode) {
            DrawerBookmarkSort.ALPHA -> filtered.sortedBy { it.title.lowercase() }
            DrawerBookmarkSort.NEWEST -> filtered.sortedByDescending { it.createdAt }
            DrawerBookmarkSort.OLDEST -> filtered.sortedBy { it.createdAt }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Header matching the side-drawer bookmarks layout in AMOLED style
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    if (showSearch) {
                        showSearch = false
                        searchQuery = ""
                    } else {
                        onBackToMenu()
                    }
                },
                modifier = Modifier.testTag("drawer_bookmarks_back_btn")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back to menu",
                    tint = p.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
            if (showSearch) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search bookmarks", fontSize = 13.sp, color = p.textSecondary) },
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("drawer_bookmarks_search_input"),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = p.accent,
                        unfocusedBorderColor = p.borderSubtle,
                        focusedTextColor = p.textPrimary,
                        unfocusedTextColor = p.textPrimary,
                        cursorColor = p.accent
                    )
                )
                IconButton(
                    onClick = {
                        if (searchQuery.isNotEmpty()) {
                            searchQuery = ""
                        } else {
                            showSearch = false
                        }
                    }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Clear search",
                        tint = p.textSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                Icon(
                    imageVector = Icons.Rounded.StarBorder,
                    contentDescription = null,
                    tint = p.accent,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Bookmarks",
                    color = p.textPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = { showSearch = true },
                    modifier = Modifier.testTag("drawer_bookmarks_search_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = "Search bookmarks",
                        tint = p.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = {
                        sortMode = when (sortMode) {
                            DrawerBookmarkSort.ALPHA -> DrawerBookmarkSort.NEWEST
                            DrawerBookmarkSort.NEWEST -> DrawerBookmarkSort.OLDEST
                            DrawerBookmarkSort.OLDEST -> DrawerBookmarkSort.ALPHA
                        }
                    },
                    modifier = Modifier.testTag("drawer_bookmarks_sort_btn")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Sort,
                        contentDescription = "Sort bookmarks (${sortMode.label})",
                        tint = p.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        HairlineDivider()

        if (folders.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("drawer_bookmarks_folder_chips"),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DrawerFolderChip("All", selectedFolderId == -1L) { selectedFolderId = -1L }
                DrawerFolderChip("Root", selectedFolderId == 0L) { selectedFolderId = 0L }
                folders.forEach { folder ->
                    DrawerFolderChip(folder.name, selectedFolderId == folder.id) {
                        selectedFolderId = folder.id
                    }
                }
            }
            HairlineDivider()
        }

        if (displayed.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.StarBorder,
                        contentDescription = null,
                        tint = p.textSecondary,
                        modifier = Modifier.size(32.dp)
                    )
                    Text(
                        text = if (searchQuery.isBlank()) "No bookmarks yet" else "No matching bookmarks",
                        color = p.textSecondary,
                        fontSize = 13.sp
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("drawer_bookmarks_list")
            ) {
                items(displayed, key = { it.id }) { bm ->
                    val host = remember(bm.url) {
                        runCatching {
                            Uri.parse(bm.url).host?.removePrefix("www.")?.takeIf { it.isNotBlank() }
                        }.getOrNull() ?: bm.url
                    }
                    val initial = remember(bm.title, host) {
                        val src = bm.title.trim().ifBlank { host }
                        src.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "B"
                    }
                    val badgeColor = remember(host) {
                        BADGE_COLORS[abs(host.hashCode()) % BADGE_COLORS.size]
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .combinedClickable(
                                onClick = { onOpenUrl(bm.url) },
                                onLongClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    actionBookmark = bm
                                }
                            )
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .testTag("drawer_bookmark_item_${bm.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(badgeColor.copy(alpha = 0.16f))
                                .border(1.dp, badgeColor.copy(alpha = 0.4f), RoundedCornerShape(8.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = initial,
                                color = badgeColor,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                            Text(
                                text = bm.title.ifBlank { host },
                                color = p.textPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = host,
                                style = UdmMonoTextStyle,
                                color = p.textSecondary,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    HairlineDivider()
                }
            }
        }

        HairlineDivider()

        // Compact footer with sort indicator + quick add current page + folder manager shortcut
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${displayed.size} saved • ${sortMode.label}",
                style = UdmMonoTextStyle,
                color = p.textSecondary,
                fontSize = 11.sp
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (activePageUrl.isNotBlank()) {
                    IconButton(
                        onClick = {
                            val targetFolder = if (selectedFolderId > 0L) selectedFolderId else 0L
                            onSaveBookmark(null, activePageTitle.ifBlank { activePageUrl }, activePageUrl, targetFolder)
                        },
                        modifier = Modifier.testTag("drawer_bookmarks_add_current_btn")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.BookmarkAdd,
                            contentDescription = "Add current page to bookmarks",
                            tint = p.accent,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                IconButton(
                    onClick = onOpenFullManager,
                    modifier = Modifier.testTag("drawer_bookmarks_manage_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CreateNewFolder,
                        contentDescription = "Manage bookmarks and folders",
                        tint = p.accent,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }

    actionBookmark?.let { bm ->
        BookmarkLongPressActionsDialog(
            bookmark = bm,
            onDismiss = { actionBookmark = null },
            onOpenInNewTab = {
                actionBookmark = null
                onOpenInNewTab(bm.url)
            },
            onOpenInBackgroundTab = {
                actionBookmark = null
                onOpenInBackgroundTab(bm.url)
            },
            onOpenInIncognitoTab = {
                actionBookmark = null
                onOpenInIncognitoTab(bm.url)
            },
            onCopyLink = {
                actionBookmark = null
                onCopyLink(bm.url)
            },
            onRemoveBookmark = {
                actionBookmark = null
                onDeleteBookmark(bm.id)
            },
            onViewBookmark = {
                actionBookmark = null
                viewBookmark = bm
            },
            onEditBookmark = {
                actionBookmark = null
                editBookmark = bm
            }
        )
    }

    viewBookmark?.let { bm ->
        val folderName = folders.firstOrNull { it.id == bm.folderId }?.name ?: "Root"
        val dateText = remember(bm.createdAt) {
            if (bm.createdAt > 0L) {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(bm.createdAt))
            } else {
                "Unknown"
            }
        }
        Dialog(onDismissRequest = { viewBookmark = null }) {
            BentoCard(
                shape = RoundedCornerShape(20.dp),
                backgroundColor = p.surface,
                borderColor = p.borderStrong,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("bookmark_view_dialog")
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Rounded.Bookmark, contentDescription = null, tint = p.accent, modifier = Modifier.size(20.dp))
                        Text(
                            text = bm.title.ifBlank { "Bookmark" },
                            color = p.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = bm.url,
                        style = UdmMonoTextStyle,
                        color = p.textSecondary,
                        fontSize = 12.sp
                    )
                    Text(
                        text = "Folder: $folderName\nSaved: $dateText",
                        color = p.textSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { viewBookmark = null },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) {
                            Text("Close", color = p.textSecondary)
                        }
                        Button(
                            onClick = {
                                val targetUrl = bm.url
                                viewBookmark = null
                                onOpenUrl(targetUrl)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) {
                            Text("Open", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }

    editBookmark?.let { bm ->
        var title by remember(bm.id) { mutableStateOf(bm.title) }
        var url by remember(bm.id) { mutableStateOf(bm.url) }
        var folderId by remember(bm.id) { mutableLongStateOf(bm.folderId) }

        Dialog(onDismissRequest = { editBookmark = null }) {
            BentoCard(
                shape = RoundedCornerShape(20.dp),
                backgroundColor = p.surface,
                borderColor = p.borderStrong,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("bookmark_edit_dialog")
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Edit bookmark", color = p.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("Title", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("bookmark_edit_title"),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = p.accent,
                            unfocusedBorderColor = p.borderSubtle,
                            focusedTextColor = p.textPrimary,
                            unfocusedTextColor = p.textPrimary
                        )
                    )
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("URL", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("bookmark_edit_url"),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = p.accent,
                            unfocusedBorderColor = p.borderSubtle,
                            focusedTextColor = p.textPrimary,
                            unfocusedTextColor = p.textPrimary
                        )
                    )
                    if (folders.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            DrawerFolderChip("Root", folderId == 0L) { folderId = 0L }
                            folders.forEach { f ->
                                DrawerFolderChip(f.name, folderId == f.id) { folderId = f.id }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { editBookmark = null },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) {
                            Text("Cancel", color = p.textSecondary)
                        }
                        Button(
                            onClick = {
                                onSaveBookmark(bm.id, title.trim(), url.trim(), folderId)
                                editBookmark = null
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) {
                            Text("Save", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookmarkLongPressActionsDialog(
    bookmark: BookmarkEntity,
    onDismiss: () -> Unit,
    onOpenInNewTab: () -> Unit,
    onOpenInBackgroundTab: () -> Unit,
    onOpenInIncognitoTab: () -> Unit,
    onCopyLink: () -> Unit,
    onRemoveBookmark: () -> Unit,
    onViewBookmark: () -> Unit,
    onEditBookmark: () -> Unit
) {
    val p = LocalUdmPalette.current
    val outerInteraction = remember { MutableInteractionSource() }
    val innerInteraction = remember { MutableInteractionSource() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f))
                .clickable(
                    interactionSource = outerInteraction,
                    indication = null,
                    onClick = onDismiss
                )
                .padding(horizontal = 24.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            BentoCard(
                shape = RoundedCornerShape(18.dp),
                backgroundColor = p.surface,
                borderColor = p.borderStrong,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 340.dp)
                    .clickable(
                        interactionSource = innerInteraction,
                        indication = null,
                        onClick = {}
                    )
                    .testTag("bookmark_actions_dialog")
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Bookmarks",
                                color = p.textPrimary,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = bookmark.title.ifBlank { bookmark.url },
                                color = p.textSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = null,
                            tint = p.accent,
                            modifier = Modifier.size(22.dp)
                        )
                    }

                    HairlineDivider()

                    BookmarkDialogOptionRow("Open in new tab", "bm_opt_new_tab", onOpenInNewTab)
                    BookmarkDialogOptionRow("Open in background tab", "bm_opt_bg_tab", onOpenInBackgroundTab)
                    BookmarkDialogOptionRow("Open in incognito tab", "bm_opt_incognito_tab", onOpenInIncognitoTab)
                    BookmarkDialogOptionRow("Copy link", "bm_opt_copy_link", onCopyLink)
                    BookmarkDialogOptionRow("Remove bookmark", "bm_opt_remove", onRemoveBookmark, isDanger = true)
                    BookmarkDialogOptionRow("View bookmark", "bm_opt_view", onViewBookmark)
                    BookmarkDialogOptionRow("Edit bookmark", "bm_opt_edit", onEditBookmark)
                }
            }
        }
    }
}

@Composable
private fun BookmarkDialogOptionRow(
    label: String,
    testTag: String,
    onClick: () -> Unit,
    isDanger: Boolean = false
) {
    val p = LocalUdmPalette.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .testTag(testTag),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = label,
            color = if (isDanger) p.danger else p.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Normal
        )
    }
}

@Composable
private fun DrawerFolderChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val p = LocalUdmPalette.current
    Box(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) p.accentSoft else p.input)
            .border(1.dp, if (selected) p.accent else p.borderSubtle, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) p.accent else p.textSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
        )
    }
}
