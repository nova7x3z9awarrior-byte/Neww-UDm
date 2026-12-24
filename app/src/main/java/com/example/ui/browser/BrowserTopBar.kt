package com.example.ui.browser

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FindInPage
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.NorthWest
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.browser.AddressSuggestion
import com.example.ui.BrowserTab
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BrowserTopAddressBar(
    activeTab: BrowserTab,
    tabsCount: Int,
    hasPage: Boolean,
    isAddressFocused: Boolean,
    addressValue: TextFieldValue,
    searchEngineName: String,
    isPullRefreshing: Boolean,
    visibleDetectedCount: Int,
    addressFocusRequester: FocusRequester,
    onOpenTabs: () -> Unit,
    onFocusAddress: () -> Unit,
    onLongPressAddress: () -> Unit = onFocusAddress,
    onAddressBarBoundsChanged: (Rect) -> Unit = {},
    onAddressValueChange: (TextFieldValue) -> Unit,
    onAddressFocusChanged: (Boolean) -> Unit,
    onClearAddress: () -> Unit,
    onSubmitAddress: (String) -> Unit,
    onStopLoading: () -> Unit,
    onRefreshPage: () -> Unit,
    onOpenFiles: () -> Unit,
    onOpenMenu: () -> Unit,
    hasActiveTempAllow: Boolean = false,
    hasError: Boolean = false,
    onOpenSiteShield: () -> Unit = {}
) {
    val p = LocalUdmPalette.current
    val isHttpsPage = hasPage && activeTab.url.startsWith("https://", ignoreCase = true)
    val isAllSelected = isAddressFocused &&
        addressValue.text.isNotEmpty() &&
        addressValue.selection.min == 0 &&
        addressValue.selection.max == addressValue.text.length &&
        addressValue.selection.length == addressValue.text.length

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(p.canvas)
            .animateContentSize()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        AnimatedVisibility(visible = !isAddressFocused) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(width = 36.dp, height = 40.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onOpenTabs)
                    .testTag("browser_tabs_btn"),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .border(1.5.dp, if (activeTab.incognito) p.accent else p.textSecondary, RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = tabsCount.toString(),
                        color = if (activeTab.incognito) p.accent else p.textPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .height(48.dp),
            contentAlignment = Alignment.Center
        ) {
            BentoCard(
                shape = CircleShape,
                backgroundColor = p.surface,
                borderColor = if (isAddressFocused) p.accent else p.borderSubtle,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .onGloballyPositioned { onAddressBarBoundsChanged(it.boundsInRoot()) }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(start = 12.dp, end = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (hasPage || isAddressFocused) {
                        val statusTint = when {
                            hasError -> p.danger
                            hasActiveTempAllow -> p.accent
                            isHttpsPage -> Color(0xFF22C55E)
                            isAddressFocused -> p.accent
                            else -> p.textSecondary
                        }
                        val statusIcon = when {
                            hasActiveTempAllow -> Icons.Rounded.Shield
                            isHttpsPage -> Icons.Rounded.Lock
                            hasPage -> Icons.Rounded.Language
                            else -> Icons.Rounded.Search
                        }
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = if (hasPage) "Site protection and security" else null,
                            tint = statusTint,
                            modifier = Modifier.size(16.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .then(
                                if (!isAddressFocused) {
                                    Modifier.combinedClickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = onFocusAddress,
                                        onLongClick = onLongPressAddress
                                    )
                                } else {
                                    Modifier
                                }
                            ),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (!isAddressFocused) {
                            Text(
                                text = if (hasPage) activeTab.url else "Search",
                                color = if (hasPage) p.textPrimary else p.textSecondary,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("browser_address_input")
                            )
                        } else {
                            if (addressValue.text.isEmpty()) {
                                Text(
                                    text = "Search with $searchEngineName or type address",
                                    color = p.textSecondary,
                                    fontSize = 14.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = addressValue,
                                onValueChange = onAddressValueChange,
                                singleLine = true,
                                textStyle = TextStyle(color = p.textPrimary, fontSize = 14.sp),
                                cursorBrush = if (isAllSelected) SolidColor(Color.Transparent) else SolidColor(p.accent),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(
                                    onGo = { onSubmitAddress(addressValue.text.trim()) }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(addressFocusRequester)
                                    .onFocusChanged { onAddressFocusChanged(it.isFocused) }
                                    .testTag("browser_address_input")
                            )
                        }
                    }

                    if (isAddressFocused) {
                        if (addressValue.text.isNotEmpty()) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Clear address",
                                tint = p.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    } else if (hasPage && (activeTab.isLoading || isPullRefreshing)) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Stop loading",
                            tint = p.accent,
                            modifier = Modifier.size(18.dp)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh page",
                            tint = p.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            if (hasPage && !isAddressFocused) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(width = 40.dp, height = 48.dp)
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable(onClick = onOpenSiteShield)
                        .testTag("browser_site_shield_btn")
                )
            }
            if (isAddressFocused) {
                if (addressValue.text.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onClearAddress)
                            .testTag("browser_clear_address_btn")
                    )
                }
            } else if (hasPage && (activeTab.isLoading || isPullRefreshing)) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onStopLoading)
                        .testTag("browser_stop_btn")
                )
            } else {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onRefreshPage)
                        .testTag("browser_refresh_btn")
                )
            }
        }

        AnimatedVisibility(visible = !isAddressFocused) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(width = 34.dp, height = 40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onOpenFiles)
                            .testTag("browser_files_btn"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = "Detected Files",
                            tint = if (visibleDetectedCount > 0) p.accent else p.textSecondary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    if (visibleDetectedCount > 0) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 1.dp, y = 2.dp)
                                .clip(CircleShape)
                                .background(p.accent)
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = visibleDetectedCount.toString(),
                                color = p.accentFg,
                                fontSize = 8.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(width = 30.dp, height = 40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onOpenMenu)
                        .testTag("browser_menu_btn"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "Page menu",
                        tint = p.textSecondary,
                        modifier = Modifier.size(21.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun BrowserRefreshLinkBanner(
    targetFileName: String? = null,
    isVerifying: Boolean = false,
    onCancel: () -> Unit
) {
    val p = LocalUdmPalette.current
    val bannerText = when {
        isVerifying && !targetFileName.isNullOrBlank() -> "Verifying refreshed link for $targetFileName..."
        isVerifying -> "Verifying refreshed link..."
        !targetFileName.isNullOrBlank() -> "Refresh Link: $targetFileName — play media, then tap Files"
        else -> "Refresh Link Mode: Play media, then tap Files icon"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(p.accentSoft)
            .border(1.dp, p.accent)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isVerifying) {
                CircularProgressIndicator(
                    color = p.accent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = bannerText,
                color = p.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = "Cancel",
            color = p.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clickable(onClick = onCancel)
                .padding(start = 8.dp)
        )
    }
}

@Composable
internal fun BrowserFindInPageBar(
    visible: Boolean,
    findQuery: String,
    findMatchSummary: String,
    onQueryChange: (String) -> Unit,
    onPrevMatch: () -> Unit,
    onNextMatch: () -> Unit,
    onRescanMatches: () -> Unit = {},
    onClose: () -> Unit
) {
    val p = LocalUdmPalette.current
    AnimatedVisibility(visible = visible) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(p.surface)
                .border(1.dp, p.borderSubtle)
                .padding(horizontal = 12.dp, vertical = 2.dp)
                .testTag("browser_find_bar"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(Icons.Rounded.FindInPage, contentDescription = null, tint = p.accent, modifier = Modifier.size(18.dp))
            Box(
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (findQuery.isEmpty()) {
                    Text("Find in page...", color = p.textSecondary, fontSize = 13.sp, maxLines = 1)
                }
                BasicTextField(
                    value = findQuery,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = TextStyle(color = p.textPrimary, fontSize = 13.sp),
                    cursorBrush = SolidColor(p.accent),
                    modifier = Modifier.fillMaxWidth().testTag("find_in_page_input")
                )
            }
            Text(findMatchSummary, style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp)
            if (findQuery.isNotBlank()) {
                IconButton(onClick = onRescanMatches, modifier = Modifier.testTag("find_rescan_btn")) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Rescan matches", tint = p.textSecondary, modifier = Modifier.size(18.dp))
                }
            }
            IconButton(onClick = onPrevMatch, modifier = Modifier.testTag("find_prev_btn")) {
                Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "Previous match", tint = p.textPrimary, modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = onNextMatch, modifier = Modifier.testTag("find_next_btn")) {
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Next match", tint = p.textPrimary, modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = onClose, modifier = Modifier.testTag("find_close_btn")) {
                Icon(Icons.Rounded.Close, contentDescription = "Close find", tint = p.textSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
internal fun BrowserAddressSuggestionsOverlay(
    hasTypedAddress: Boolean,
    typedText: String,
    searchEngineName: String,
    addressSuggestions: List<AddressSuggestion>,
    onDismiss: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onFillQuery: (TextFieldValue) -> Unit
) {
    val p = LocalUdmPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (hasTypedAddress) Color.Black.copy(alpha = 0.45f) else Color.Transparent)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
            .testTag("browser_address_dismiss_overlay")
    ) {
        if (hasTypedAddress) {
            BentoCard(
                shape = RoundedCornerShape(20.dp),
                borderColor = p.borderStrong,
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.54f)
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { }
                    .testTag("browser_suggestions_panel")
            ) {
                val typed = typedText.trim()
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 6.dp)
                ) {
                    if (typed.isNotBlank()) {
                        item(key = "direct_go") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenUrl(typed) }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Rounded.Search, contentDescription = null, tint = p.accent, modifier = Modifier.size(18.dp))
                                Text(
                                    text = if (!typed.contains(' ') && typed.contains('.')) "Go to $typed" else "Search \"$typed\" with $searchEngineName",
                                    color = p.textPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            HairlineDivider()
                        }
                    }

                    if (addressSuggestions.isEmpty() && typed.isBlank()) {
                        item(key = "empty_prompt") {
                            Text(
                                text = "Type a URL or search query to see live suggestions",
                                color = p.textSecondary,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                            )
                        }
                    } else {
                        items(addressSuggestions, key = { "${it.isHistoryOrBookmark}_${it.url ?: it.text}" }) { sug ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenUrl(sug.url ?: sug.text) }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = if (sug.isHistoryOrBookmark) Icons.Rounded.History else Icons.Rounded.Search,
                                    contentDescription = null,
                                    tint = if (sug.isHistoryOrBookmark) p.accent else p.textSecondary,
                                    modifier = Modifier.size(17.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = sug.text,
                                        color = p.textPrimary,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (sug.subtitle.isNotBlank()) {
                                        Text(
                                            text = sug.subtitle,
                                            style = UdmMonoTextStyle,
                                            color = p.textSecondary,
                                            fontSize = 10.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .size(30.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            val filled = sug.url ?: sug.text
                                            onFillQuery(TextFieldValue(filled, TextRange(filled.length)))
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.NorthWest,
                                        contentDescription = "Fill address bar",
                                        tint = p.textSecondary,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                            HairlineDivider()
                        }
                    }
                }
            }
        }
    }
}
