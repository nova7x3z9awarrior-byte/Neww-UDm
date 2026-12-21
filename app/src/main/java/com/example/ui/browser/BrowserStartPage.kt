package com.example.ui.browser

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.BookmarkEntity
import com.example.data.local.HistoryEntity
import com.example.ui.components.BentoCard
import com.example.ui.components.dotMatrixBackground
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StartPageContent(
    startPageMode: String,
    bookmarks: List<BookmarkEntity>,
    history: List<HistoryEntity>,
    onOpenUrl: (String) -> Unit,
    onDeleteBookmark: (BookmarkEntity) -> Unit,
    onManageBookmarks: () -> Unit = {},
    onSwipeRightToTabs: () -> Unit,
    onTapBlank: () -> Unit
) {
    val p = LocalUdmPalette.current
    var dragAccum by remember { mutableFloatStateOf(0f) }

    val showOftenVisited = remember(startPageMode) {
        startPageMode.contains("Often visited", ignoreCase = true)
    }
    val isBlankMode = remember(startPageMode) {
        startPageMode.equals("Blank page", ignoreCase = true)
    }

    val topSites = remember(history, showOftenVisited) {
        if (!showOftenVisited) emptyList()
        else {
            history
                .asSequence()
                .filter { it.url.startsWith("http", ignoreCase = true) }
                .groupBy { h ->
                    runCatching { Uri.parse(h.url).host?.removePrefix("www.") ?: h.url }.getOrDefault(h.url)
                }
                .entries
                .sortedByDescending { it.value.size }
                .take(6)
                .map { (host, list) -> host to list.first().url }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { onTapBlank() }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { dragAccum = 0f },
                    onHorizontalDrag = { _, dragAmount ->
                        dragAccum += dragAmount
                        if (dragAccum > 75f) {
                            dragAccum = 0f
                            onSwipeRightToTabs()
                        }
                    }
                )
            }
    ) {
        if (isBlankMode) {
            Box(Modifier.fillMaxSize())
        } else if (bookmarks.isEmpty() && topSites.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 72.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(p.surface)
                        .border(1.dp, p.borderSubtle, RoundedCornerShape(16.dp))
                        .dotMatrixBackground(p.borderSubtle),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.BookmarkBorder, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(24.dp))
                }
                Spacer(Modifier.height(16.dp))
                Text("No bookmarks yet", color = p.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Open a page, then choose Bookmark from the page menu.",
                    color = p.textSecondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(260.dp)
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    text = "Manage Bookmarks & Folders",
                    color = p.accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onManageBookmarks() }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (topSites.isNotEmpty()) {
                    item(key = "often_visited_header") {
                        Text(
                            text = "OFTEN VISITED",
                            color = p.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.2.sp,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                        )
                    }
                    item(key = "often_visited_row") {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            topSites.forEach { (host, targetUrl) ->
                                BentoCard(
                                    shape = RoundedCornerShape(14.dp),
                                    onClick = { onOpenUrl(targetUrl) }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(Icons.Rounded.Language, contentDescription = null, tint = p.accent, modifier = Modifier.size(15.dp))
                                        Text(host, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                }
                if (bookmarks.isNotEmpty()) {
                    item(key = "bookmarks_header") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "BOOKMARKS",
                                color = p.textSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 1.2.sp
                            )
                            Text(
                                text = "Manage",
                                color = p.accent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onManageBookmarks() }
                                    .padding(horizontal = 8.dp, vertical = 10.dp)
                            )
                        }
                    }
                    items(bookmarks, key = { it.id }) { bm ->
                        BentoCard(
                            shape = RoundedCornerShape(16.dp),
                            onClick = { onOpenUrl(bm.url) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(p.accentSoft)
                                        .border(1.dp, p.accent, RoundedCornerShape(10.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Rounded.Bookmark, contentDescription = null, tint = p.accent, modifier = Modifier.size(16.dp))
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(bm.title, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(bm.url, style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Box(
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .size(32.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onDeleteBookmark(bm) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove bookmark", tint = p.textSecondary, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
