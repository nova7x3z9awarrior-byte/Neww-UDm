package com.example.ui.browser

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.FindInPage
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.example.data.local.BookmarkEntity
import com.example.data.local.BookmarkFolderEntity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.browser.EffectiveSiteProtection
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.ShieldsStats
import com.example.ui.components.HairlineDivider
import com.example.ui.components.UdmSwitch
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle

@Composable
fun BrowserTabsDrawer(
    visible: Boolean,
    tabs: List<BrowserTab>,
    activeTabId: String,
    incognitoMode: Boolean,
    onCloseDrawer: () -> Unit,
    onToggleIncognito: () -> Unit,
    onAddTab: () -> Unit,
    onSwitchTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onCloseOtherTabs: () -> Unit,
    onCloseAllTabs: () -> Unit
) {
    val p = LocalUdmPalette.current
    var dragAccum by remember { mutableFloatStateOf(0f) }
    val listState = rememberLazyListState()

    LaunchedEffect(visible, activeTabId, tabs.size) {
        if (visible && tabs.isNotEmpty()) {
            val activeIdx = tabs.indexOfFirst { it.id == activeTabId }.coerceAtLeast(0)
            listState.scrollToItem(activeIdx)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(visible = visible, enter = fadeIn(), exit = fadeOut()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onCloseDrawer() }
            )
        }

        AnimatedVisibility(
            visible = visible,
            enter = slideInHorizontally(initialOffsetX = { -it }),
            exit = slideOutHorizontally(targetOffsetX = { -it })
        ) {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(0.69f)
                    .background(p.surface)
                    .border(1.dp, p.borderSubtle)
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures(
                            onDragStart = { dragAccum = 0f },
                            onHorizontalDrag = { _, dragAmount ->
                                dragAccum += dragAmount
                                if (dragAccum < -90f) {
                                    dragAccum = 0f
                                    onCloseDrawer()
                                }
                            }
                        )
                    }
                    .testTag("tabs_drawer")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = buildAnnotatedString {
                            append("Tabs ")
                            withStyle(SpanStyle(color = p.textSecondary, fontWeight = FontWeight.Normal)) {
                                append("(${tabs.size})")
                            }
                        },
                        color = p.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onToggleIncognito() },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (incognitoMode) p.accentSoft else Color.Transparent),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.VisibilityOff,
                                    contentDescription = "Toggle incognito",
                                    tint = if (incognitoMode) p.accent else p.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    onAddTab()
                                    onCloseDrawer()
                                }
                                .testTag("drawer_new_tab_btn"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = "New tab", tint = p.accent, modifier = Modifier.size(22.dp))
                        }
                    }
                }

                HairlineDivider()

                Text(
                    text = "Tap to switch • Swipe left to close drawer",
                    color = p.textSecondary,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                )

                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(tabs, key = { _, t -> t.id }) { idx, tab ->
                        val active = tab.id == activeTabId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (active) p.surface2 else p.surface)
                                .border(1.dp, if (active) p.accent else p.borderSubtle, RoundedCornerShape(16.dp))
                                .clickable {
                                    onSwitchTab(tab.id)
                                    onCloseDrawer()
                                }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (active) p.accentSoft else p.surface2),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (tab.incognito) Icons.Rounded.VisibilityOff else Icons.Rounded.Language,
                                    contentDescription = null,
                                    tint = if (active) p.accent else p.textSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${idx + 1}. ${tab.title}", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(tab.subtitle, color = p.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onCloseTab(tab.id) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Close tab", tint = p.textSecondary, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                HairlineDivider()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Close others",
                        color = p.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onCloseOtherTabs() }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                    Text(
                        text = "Close all",
                        color = p.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                onCloseAllTabs()
                                onCloseDrawer()
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun BrowserMenuDrawer(
    visible: Boolean,
    activeTab: BrowserTab,
    isBookmarked: Boolean,
    shields: ShieldsStats,
    settings: UdmSettings,
    onCloseDrawer: () -> Unit,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onRefresh: () -> Unit,
    onToggleBookmark: () -> Unit,
    onShare: () -> Unit,
    onNewTab: () -> Unit,
    onNewIncognitoTab: () -> Unit,
    onShowBookmarks: () -> Unit,
    onShowHistory: () -> Unit,
    onToggleCloudflareDns: () -> Unit,
    onOpenPasswordManager: () -> Unit,
    onToggleBlockAds: () -> Unit,
    onToggleBlockPopups: () -> Unit,
    onToggleDisableAdblockSite: () -> Unit,
    onOpenFilesPopup: (String?) -> Unit,
    onHideElement: () -> Unit,
    onFindInPage: () -> Unit,
    onToggleDesktopSite: () -> Unit,
    onCopyLink: () -> Unit,
    onOpenInApp: () -> Unit,
    onRememberAndExit: () -> Unit,
    onExitBrowser: () -> Unit,
    effectiveSiteProtection: EffectiveSiteProtection? = null,
    onOpenSiteShields: () -> Unit = {},
    bookmarks: List<BookmarkEntity> = emptyList(),
    bookmarkFolders: List<BookmarkFolderEntity> = emptyList(),
    onOpenBookmarkUrl: (String) -> Unit = {},
    onOpenBookmarkInNewTab: (String) -> Unit = {},
    onOpenBookmarkInBackgroundTab: (String) -> Unit = {},
    onOpenBookmarkInIncognitoTab: (String) -> Unit = {},
    onCopyBookmarkLink: (String) -> Unit = {},
    onSaveBookmark: (id: Long?, title: String, url: String, folderId: Long) -> Unit = { _, _, _, _ -> },
    onDeleteBookmark: (Long) -> Unit = {},
    activePageTitle: String = "",
    activePageUrl: String = ""
) {
    val p = LocalUdmPalette.current
    var dragAccum by remember { mutableFloatStateOf(0f) }
    var showBookmarksInDrawer by remember(visible) { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(visible = visible, enter = fadeIn(), exit = fadeOut()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onCloseDrawer() }
            )
        }

        AnimatedVisibility(
            visible = visible,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            val menuShape = RoundedCornerShape(topStart = 24.dp, bottomStart = 16.dp)
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(0.71f)
                    .clip(menuShape)
                    .background(p.surface, menuShape)
                    .border(1.dp, p.borderSubtle, menuShape)
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures(
                            onDragStart = { dragAccum = 0f },
                            onHorizontalDrag = { _, dragAmount ->
                                dragAccum += dragAmount
                                if (dragAccum > 90f) {
                                    dragAccum = 0f
                                    onCloseDrawer()
                                }
                            }
                        )
                    }
                    .testTag("browser_menu_drawer")
            ) {
                if (showBookmarksInDrawer) {
                    BrowserBookmarksDrawerContent(
                        bookmarks = bookmarks,
                        folders = bookmarkFolders,
                        onBackToMenu = { showBookmarksInDrawer = false },
                        onOpenUrl = { url ->
                            onOpenBookmarkUrl(url)
                            onCloseDrawer()
                        },
                        onOpenInNewTab = { url ->
                            onOpenBookmarkInNewTab(url)
                            onCloseDrawer()
                        },
                        onOpenInBackgroundTab = { url ->
                            onOpenBookmarkInBackgroundTab(url)
                            onCloseDrawer()
                        },
                        onOpenInIncognitoTab = { url ->
                            onOpenBookmarkInIncognitoTab(url)
                            onCloseDrawer()
                        },
                        onCopyLink = { url ->
                            onCopyBookmarkLink(url)
                        },
                        onSaveBookmark = onSaveBookmark,
                        onDeleteBookmark = onDeleteBookmark,
                        onOpenFullManager = {
                            onCloseDrawer()
                            onShowBookmarks()
                        },
                        activePageTitle = activePageTitle,
                        activePageUrl = activePageUrl,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                // Top quick toolbar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ToolbarIconBtn(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = if (activeTab.canGoBack) p.textPrimary else p.textSecondary) { onBack(); onCloseDrawer() }
                    ToolbarIconBtn(Icons.AutoMirrored.Rounded.ArrowForward, "Forward", tint = if (activeTab.canGoForward) p.textPrimary else p.textSecondary) { onForward(); onCloseDrawer() }
                    ToolbarIconBtn(Icons.Rounded.Refresh, "Refresh", tint = p.textPrimary) { onRefresh(); onCloseDrawer() }
                    ToolbarIconBtn(if (isBookmarked) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder, "Bookmark", tint = p.accent) { onToggleBookmark(); onCloseDrawer() }
                    ToolbarIconBtn(Icons.Rounded.Share, "Share", tint = p.textPrimary) { onShare(); onCloseDrawer() }
                }

                HairlineDivider()

                // Shields stats bar (clickable to open per-site protection & detailed stats)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable {
                            onOpenSiteShields()
                            onCloseDrawer()
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .testTag("drawer_shields_summary"),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (effectiveSiteProtection?.isTemporarilyAllowed == true) {
                                "Shields (Temp Allow): ${shields.totalBlocked}"
                            } else {
                                "Shields (${settings.protectionMode.label}): ${shields.totalBlocked}"
                            },
                            style = UdmMonoTextStyle,
                            color = p.accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Site Rules",
                            color = p.accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = "${shields.adsBlocked} ads • ${shields.trackersBlocked} trackers • ${shields.popupsBlocked} popups • ${shields.redirectsBlocked} redirects",
                        style = UdmMonoTextStyle,
                        color = p.textSecondary,
                        fontSize = 10.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                HairlineDivider()

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                ) {
                    DrawerActionItem(Icons.Rounded.Add, "New Tab") { onNewTab(); onCloseDrawer() }
                    DrawerActionItem(Icons.Rounded.VisibilityOff, "Anonymous / Incognito Browsing", iconTint = if (activeTab.incognito) p.accent else p.textSecondary) { onNewIncognitoTab(); onCloseDrawer() }
                    DrawerActionItem(Icons.Rounded.BookmarkBorder, "Bookmarks") { showBookmarksInDrawer = true }
                    DrawerActionItem(Icons.Rounded.History, "History") { onShowHistory(); onCloseDrawer() }

                    // Cloudflare
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { onToggleCloudflareDns() }
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            CloudflareLogoIcon(modifier = Modifier.size(22.dp))
                            Text(
                                text = "Cloudflare",
                                color = p.textPrimary,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        UdmSwitch(
                            checked = settings.cloudflareDns,
                            onCheckedChange = { onToggleCloudflareDns() },
                            contentDesc = "Cloudflare"
                        )
                    }

                    DrawerActionItem(Icons.Rounded.Key, "Password Manager") { onOpenPasswordManager(); onCloseDrawer() }

                    HairlineDivider()

                    val siteHost = remember(activeTab.url) {
                        runCatching { java.net.URI(activeTab.url).host?.lowercase()?.removePrefix("www.") }.getOrNull()
                    }
                    val globalShieldOn = settings.adBlocking &&
                        settings.protectionMode != com.example.data.preferences.ProtectionMode.DISABLED
                    val siteExempt = if (effectiveSiteProtection != null) {
                        effectiveSiteProtection.isTemporarilyAllowed ||
                            (globalShieldOn && effectiveSiteProtection.allProtectionsDisabled)
                    } else {
                        activeTab.disableAdblockOnSite || (
                            siteHost != null && settings.allowedSites.any {
                                val clean = it.lowercase().removePrefix("www.")
                                siteHost == clean || siteHost.endsWith(".$clean")
                            }
                            )
                    }
                    val siteExemptLabel = if (effectiveSiteProtection?.isTemporarilyAllowed == true) {
                        "Temp Allow Active (Tap to Restore)"
                    } else {
                        "Disable Protection on This Site"
                    }
                    DrawerActionItem(Icons.Rounded.Shield, "Site Protection & Stats", iconTint = p.accent) { onOpenSiteShields(); onCloseDrawer() }
                    DrawerSwitchItem(Icons.Rounded.Shield, "Block Ads", globalShieldOn, iconTint = p.accent) { onToggleBlockAds() }
                    DrawerSwitchItem(Icons.Rounded.Shield, "Block Pop-up Ads", settings.blockPopups, iconTint = p.accent) { onToggleBlockPopups() }
                    DrawerSwitchItem(Icons.Rounded.Shield, siteExemptLabel, siteExempt) { onToggleDisableAdblockSite() }

                    HairlineDivider()

                    DrawerActionItem(Icons.Rounded.Movie, "Capture Audio/Video") { onOpenFilesPopup("Video"); onCloseDrawer() }
                    DrawerActionItem(Icons.Rounded.Description, "View Page Resources") { onOpenFilesPopup("All"); onCloseDrawer() }
                    DrawerActionItem(Icons.Rounded.VisibilityOff, "Hide Element") { onHideElement(); onCloseDrawer() }
                    DrawerActionItem(Icons.Rounded.FindInPage, "Find in Page") { onFindInPage(); onCloseDrawer() }
                    DrawerSwitchItem(Icons.Rounded.DesktopWindows, "Desktop Site", activeTab.desktopSite) { onToggleDesktopSite() }
                    DrawerActionItem(Icons.Rounded.ContentCopy, "Copy Link") { onCopyLink(); onCloseDrawer() }
                    DrawerActionItem(Icons.AutoMirrored.Rounded.OpenInNew, "Open in App") { onOpenInApp(); onCloseDrawer() }

                    HairlineDivider()

                    DrawerActionItem(Icons.Rounded.Save, "Remember Tabs & Exit Browser/App") { onRememberAndExit(); onCloseDrawer() }
                    DrawerActionItem(Icons.AutoMirrored.Rounded.ExitToApp, "Exit Browser/App", textColor = p.danger, iconTint = p.danger) { onExitBrowser(); onCloseDrawer() }
                }
                }
            }
        }
    }
}

@Composable
private fun ToolbarIconBtn(
    icon: ImageVector,
    desc: String,
    tint: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = desc, tint = tint, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun DrawerActionItem(
    icon: ImageVector,
    label: String,
    textColor: Color? = null,
    iconTint: Color? = null,
    onClick: () -> Unit
) {
    val p = LocalUdmPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(icon, contentDescription = null, tint = iconTint ?: p.textSecondary, modifier = Modifier.size(18.dp))
        Text(label, color = textColor ?: p.textPrimary, fontSize = 14.sp)
    }
}

@Composable
private fun DrawerSwitchItem(
    icon: ImageVector,
    label: String,
    checked: Boolean,
    iconTint: Color? = null,
    onToggle: () -> Unit
) {
    val p = LocalUdmPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable { onToggle() }
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Icon(icon, contentDescription = null, tint = iconTint ?: p.textSecondary, modifier = Modifier.size(18.dp))
            Text(label, color = p.textPrimary, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        UdmSwitch(checked = checked, onCheckedChange = { onToggle() }, contentDesc = label)
    }
}

@Composable
private fun CloudflareLogoIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val mainOrange = Color(0xFFF38020)
        val lightAmber = Color(0xFFFAAE40)
        val mainCloud = androidx.compose.ui.graphics.Path().apply {
            moveTo(w * 0.14f, h * 0.72f)
            lineTo(w * 0.70f, h * 0.72f)
            cubicTo(w * 0.73f, h * 0.72f, w * 0.75f, h * 0.67f, w * 0.72f, h * 0.63f)
            cubicTo(w * 0.70f, h * 0.60f, w * 0.66f, h * 0.59f, w * 0.63f, h * 0.59f)
            cubicTo(w * 0.63f, h * 0.43f, w * 0.50f, h * 0.30f, w * 0.35f, h * 0.30f)
            cubicTo(w * 0.24f, h * 0.30f, w * 0.15f, h * 0.37f, w * 0.12f, h * 0.47f)
            cubicTo(w * 0.05f, h * 0.48f, w * 0.01f, h * 0.54f, w * 0.01f, h * 0.60f)
            cubicTo(w * 0.01f, h * 0.67f, w * 0.07f, h * 0.72f, w * 0.14f, h * 0.72f)
            close()
        }
        val rightCloud = androidx.compose.ui.graphics.Path().apply {
            moveTo(w * 0.75f, h * 0.72f)
            lineTo(w * 0.89f, h * 0.72f)
            cubicTo(w * 0.95f, h * 0.72f, w * 0.99f, h * 0.67f, w * 0.99f, h * 0.62f)
            cubicTo(w * 0.99f, h * 0.56f, w * 0.94f, h * 0.51f, w * 0.88f, h * 0.51f)
            cubicTo(w * 0.86f, h * 0.45f, w * 0.80f, h * 0.41f, w * 0.73f, h * 0.41f)
            cubicTo(w * 0.71f, h * 0.41f, w * 0.69f, h * 0.42f, w * 0.67f, h * 0.43f)
            cubicTo(w * 0.68f, h * 0.47f, w * 0.69f, h * 0.51f, w * 0.68f, h * 0.55f)
            cubicTo(w * 0.73f, h * 0.56f, w * 0.77f, h * 0.61f, w * 0.77f, h * 0.66f)
            cubicTo(w * 0.77f, h * 0.68f, w * 0.76f, h * 0.70f, w * 0.75f, h * 0.72f)
            close()
        }
        drawPath(mainCloud, color = mainOrange)
        drawPath(rightCloud, color = lightAmber)
    }
}

