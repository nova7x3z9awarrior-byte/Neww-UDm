package com.example.ui.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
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
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FindInPage
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.NorthWest
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.example.browser.AdBlockEngine
import com.example.browser.BlockVerdict
import com.example.browser.DetectedMediaItem
import com.example.browser.MediaExtractorEngine
import com.example.data.local.BookmarkEntity
import com.example.data.local.HistoryEntity
import com.example.data.local.SavedCredentialEntity
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.ShieldsStats
import com.example.ui.UdmViewModel
import com.example.ui.components.BentoCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.MainNavTab
import com.example.ui.components.dotMatrixBackground
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmMonoTextStyle
import com.example.ui.transfers.UdmDialogShell
import com.example.ui.transfers.copyToClipboard
import java.io.ByteArrayInputStream
import kotlinx.coroutines.delay

private const val MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
private const val DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(
    viewModel: UdmViewModel,
    tabs: List<BrowserTab>,
    activeTab: BrowserTab,
    incognitoMode: Boolean,
    settings: UdmSettings,
    bookmarks: List<BookmarkEntity>,
    history: List<HistoryEntity>,
    credentials: List<SavedCredentialEntity>,
    detectedMedia: List<DetectedMediaItem>,
    shields: ShieldsStats,
    refreshTargetDownloadId: String?,
    modifier: Modifier = Modifier
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val addressSuggestions by viewModel.addressSuggestions.collectAsStateWithLifecycle()

    var addressValue by remember(activeTab.id) { mutableStateOf(TextFieldValue(activeTab.url)) }
    var isAddressFocused by remember { mutableStateOf(false) }
    var hasTypedAddress by remember(activeTab.id) { mutableStateOf(false) }

    LaunchedEffect(activeTab.id, activeTab.url, isAddressFocused) {
        if (!isAddressFocused) {
            addressValue = TextFieldValue(activeTab.url)
        }
    }

    // Re-apply full selection shortly after focus gain so pointer-up cursor placement never collapses it
    LaunchedEffect(isAddressFocused) {
        if (isAddressFocused && !hasTypedAddress && addressValue.text.isNotEmpty()) {
            delay(40L)
            if (isAddressFocused && !hasTypedAddress) {
                val txt = addressValue.text
                addressValue = addressValue.copy(selection = TextRange(0, txt.length))
            }
        }
    }

    var showTabsDrawer by remember { mutableStateOf(false) }
    var showMenuDrawer by remember { mutableStateOf(false) }
    var showFilesDialog by remember { mutableStateOf(false) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var findMatchSummary by remember { mutableStateOf("0/0") }
    var fullscreenCustomView by remember { mutableStateOf<View?>(null) }
    var fullscreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    var isPullRefreshing by remember { mutableStateOf(false) }

    LaunchedEffect(isPullRefreshing) {
        if (isPullRefreshing) {
            delay(8000L)
            isPullRefreshing = false
        }
    }

    val hasPage = activeTab.url.isNotBlank()
    val isBookmarked = hasPage && bookmarks.any { it.url == activeTab.url }

    val visibleDetectedCount = remember(detectedMedia, settings.hideSmallFilesInFindVideos, settings.minVideoFileSizeBytes) {
        detectedMedia.count { item ->
            if (!settings.hideSmallFilesInFindVideos) true
            else if ((item.isHls || item.isDash) && item.sizeBytes <= 0L) true
            else if (item.sizeBytes <= 0L) true
            else item.sizeBytes >= settings.minVideoFileSizeBytes
        }
    }

    fun dismissAddressEdit() {
        focusManager.clearFocus()
        isAddressFocused = false
        hasTypedAddress = false
        viewModel.clearAddressSuggestions()
        addressValue = TextFieldValue(activeTab.url)
    }

    BackHandler(enabled = fullscreenCustomView != null || isAddressFocused || showTabsDrawer || showMenuDrawer || showFindBar || hasPage || tabs.size > 1) {
        when {
            fullscreenCustomView != null -> {
                fullscreenCallback?.onCustomViewHidden()
                fullscreenCustomView = null
                fullscreenCallback = null
            }
            isAddressFocused -> dismissAddressEdit()
            showTabsDrawer -> showTabsDrawer = false
            showMenuDrawer -> showMenuDrawer = false
            showFindBar -> {
                showFindBar = false
                findQuery = ""
                viewModel.getWebView(activeTab.id)?.clearMatches()
            }
            else -> viewModel.handleBrowserBack()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Browser Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AnimatedVisibility(visible = !isAddressFocused) {
                    BentoCard(
                        shape = RoundedCornerShape(12.dp),
                        onClick = { showTabsDrawer = true },
                        modifier = Modifier
                            .size(38.dp)
                            .testTag("browser_tabs_btn")
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = tabs.size.toString(),
                                color = if (activeTab.incognito) p.accent else p.textPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                // Address / Search Pill
                BentoCard(
                    shape = CircleShape,
                    borderColor = if (isAddressFocused) p.accent else p.borderSubtle,
                    modifier = Modifier
                        .weight(1f)
                        .height(if (isAddressFocused) 42.dp else 38.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            tint = if (isAddressFocused) p.accent else p.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (addressValue.text.isEmpty()) {
                                Text(
                                    text = "Search with ${settings.searchEngine} or type address",
                                    color = p.textSecondary,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = addressValue,
                                onValueChange = { newVal ->
                                    if (newVal.text != addressValue.text) {
                                        hasTypedAddress = true
                                        viewModel.refreshAddressSuggestions(newVal.text)
                                    }
                                    addressValue = newVal
                                },
                                singleLine = true,
                                textStyle = TextStyle(color = p.textPrimary, fontSize = 13.sp),
                                cursorBrush = SolidColor(p.accent),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(
                                    onGo = {
                                        val q = addressValue.text.trim()
                                        dismissAddressEdit()
                                        if (q.isNotBlank()) {
                                            viewModel.openUrlInActiveOrNewTab(q)
                                        }
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onFocusChanged { fs ->
                                        if (fs.isFocused && !isAddressFocused) {
                                            isAddressFocused = true
                                            hasTypedAddress = false
                                            val txt = addressValue.text
                                            addressValue = TextFieldValue(
                                                text = txt,
                                                selection = TextRange(0, txt.length)
                                            )
                                        } else if (!fs.isFocused && isAddressFocused) {
                                            isAddressFocused = false
                                            hasTypedAddress = false
                                            viewModel.clearAddressSuggestions()
                                            addressValue = TextFieldValue(activeTab.url)
                                        }
                                    }
                                    .testTag("browser_address_input")
                            )
                        }

                        if (isAddressFocused) {
                            if (addressValue.text.isNotEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .clickable {
                                            hasTypedAddress = true
                                            addressValue = TextFieldValue("")
                                            viewModel.refreshAddressSuggestions("")
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Clear address",
                                        tint = p.textSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        } else if (hasPage) {
                            if (activeTab.isLoading) {
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .clickable {
                                            viewModel.getWebView(activeTab.id)?.stopLoading()
                                            viewModel.updateTab(activeTab.id) { it.copy(isLoading = false) }
                                        }
                                        .testTag("browser_stop_btn"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Stop loading",
                                        tint = p.accent,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .clickable {
                                            viewModel.getWebView(activeTab.id)?.reload()
                                        }
                                        .testTag("browser_refresh_btn"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = "Refresh page",
                                        tint = p.textSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Extracted Files / Download button with live badge
                AnimatedVisibility(visible = !isAddressFocused) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box {
                            BentoCard(
                                shape = RoundedCornerShape(12.dp),
                                borderColor = if (visibleDetectedCount > 0) p.accent else p.borderSubtle,
                                onClick = { showFilesDialog = true },
                                modifier = Modifier
                                    .size(38.dp)
                                    .testTag("browser_files_btn")
                            ) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.Download,
                                        contentDescription = "Detected Files",
                                        tint = if (visibleDetectedCount > 0) p.accent else p.textSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            if (visibleDetectedCount > 0) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 4.dp, y = (-4).dp)
                                        .clip(CircleShape)
                                        .background(p.accent)
                                        .padding(horizontal = 5.dp, vertical = 1.dp)
                                ) {
                                    Text(
                                        text = visibleDetectedCount.toString(),
                                        color = p.accentFg,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        // 3-Dot Browser Menu
                        BentoCard(
                            shape = RoundedCornerShape(12.dp),
                            onClick = { showMenuDrawer = true },
                            modifier = Modifier
                                .size(38.dp)
                                .testTag("browser_menu_btn")
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.MoreVert,
                                    contentDescription = "Page menu",
                                    tint = p.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Refresh Link Mode Banner
            if (refreshTargetDownloadId != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(p.accentSoft)
                        .border(1.dp, p.accent)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Refresh Link Mode: Play media, then tap Files icon",
                        color = p.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "Cancel",
                        color = p.textPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clickable { viewModel.cancelRefreshLinkFlow() }
                            .padding(start = 8.dp)
                    )
                }
            }

            // Find in Page bar
            AnimatedVisibility(visible = showFindBar && hasPage) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(p.surface)
                        .border(1.dp, p.borderSubtle)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.FindInPage, contentDescription = null, tint = p.accent, modifier = Modifier.size(18.dp))
                    BasicTextField(
                        value = findQuery,
                        onValueChange = { q ->
                            findQuery = q
                            val wv = viewModel.getWebView(activeTab.id)
                            if (q.isBlank()) {
                                wv?.clearMatches()
                                findMatchSummary = "0/0"
                            } else {
                                wv?.findAllAsync(q)
                            }
                        },
                        singleLine = true,
                        textStyle = TextStyle(color = p.textPrimary, fontSize = 13.sp),
                        cursorBrush = SolidColor(p.accent),
                        modifier = Modifier.weight(1f)
                    )
                    Text(findMatchSummary, style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp)
                    Icon(
                        Icons.Rounded.KeyboardArrowUp,
                        contentDescription = "Previous",
                        tint = p.textPrimary,
                        modifier = Modifier
                            .size(22.dp)
                            .clickable { viewModel.getWebView(activeTab.id)?.findNext(false) }
                    )
                    Icon(
                        Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "Next",
                        tint = p.textPrimary,
                        modifier = Modifier
                            .size(22.dp)
                            .clickable { viewModel.getWebView(activeTab.id)?.findNext(true) }
                    )
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Close find",
                        tint = p.textSecondary,
                        modifier = Modifier
                            .size(20.dp)
                            .clickable {
                                showFindBar = false
                                findQuery = ""
                                viewModel.getWebView(activeTab.id)?.clearMatches()
                            }
                    )
                }
            }

            // Loading progress hairline
            if (hasPage && activeTab.isLoading) {
                LinearProgressIndicator(
                    progress = { (activeTab.loadProgress / 100f).coerceIn(0.05f, 1f) },
                    color = p.accent,
                    trackColor = p.surface2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                )
            }

            // Main Browser Viewport or Start Page
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (!hasPage) {
                    StartPageContent(
                        startPageMode = settings.startPageMode,
                        bookmarks = bookmarks,
                        history = history,
                        onOpenUrl = { url ->
                            if (isAddressFocused) dismissAddressEdit()
                            viewModel.openUrlInActiveOrNewTab(url)
                        },
                        onDeleteBookmark = { bm -> viewModel.deleteBookmark(bm.id) },
                        onSwipeRightToTabs = { showTabsDrawer = true },
                        onTapBlank = { if (isAddressFocused) dismissAddressEdit() }
                    )
                } else {
                    val webContent: @Composable () -> Unit = {
                        key(activeTab.id) {
                            UdmWebViewContainer(
                                tab = activeTab,
                                settings = settings,
                                viewModel = viewModel,
                                onFindMatches = { activeIdx, total ->
                                    findMatchSummary = if (total > 0) "${activeIdx + 1}/$total" else "0/0"
                                },
                                onFullscreenShow = { view, cb ->
                                    fullscreenCustomView = view
                                    fullscreenCallback = cb
                                },
                                onFullscreenHide = {
                                    fullscreenCustomView = null
                                    fullscreenCallback = null
                                },
                                onLoadFinished = { isPullRefreshing = false }
                            )
                        }
                    }

                    if (settings.pullToRefresh) {
                        PullToRefreshBox(
                            isRefreshing = isPullRefreshing,
                            onRefresh = {
                                isPullRefreshing = true
                                viewModel.getWebView(activeTab.id)?.reload()
                            },
                            modifier = Modifier.fillMaxSize()
                        ) {
                            webContent()
                        }
                    } else {
                        webContent()
                    }

                    // Left edge swipe-out gesture strip for Tabs Drawer
                    var edgeDrag by remember { mutableFloatStateOf(0f) }
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(20.dp)
                            .align(Alignment.CenterStart)
                            .pointerInput(Unit) {
                                detectHorizontalDragGestures(
                                    onDragStart = { edgeDrag = 0f },
                                    onHorizontalDrag = { _, dragAmount ->
                                        edgeDrag += dragAmount
                                        if (edgeDrag > 48f) {
                                            edgeDrag = 0f
                                            showTabsDrawer = true
                                        }
                                    }
                                )
                            }
                    )
                }

                // Address Bar Tap-Outside Scrim & Suggestions Dropdown (ONLY shown once user starts typing)
                if (isAddressFocused && hasTypedAddress) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.55f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { dismissAddressEdit() }
                    ) {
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
                            val typed = addressValue.text.trim()
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(vertical = 6.dp)
                            ) {
                                if (typed.isNotBlank()) {
                                    item(key = "direct_go") {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    dismissAddressEdit()
                                                    viewModel.openUrlInActiveOrNewTab(typed)
                                                }
                                                .padding(horizontal = 14.dp, vertical = 11.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Icon(Icons.Rounded.Search, contentDescription = null, tint = p.accent, modifier = Modifier.size(18.dp))
                                            Text(
                                                text = if (!typed.contains(' ') && typed.contains('.')) "Go to $typed" else "Search \"$typed\" with ${settings.searchEngine}",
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
                                    item {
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
                                                .clickable {
                                                    val target = sug.url ?: sug.text
                                                    dismissAddressEdit()
                                                    viewModel.openUrlInActiveOrNewTab(target)
                                                }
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
                                                    .size(30.dp)
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .clickable {
                                                        val filled = sug.url ?: sug.text
                                                        addressValue = TextFieldValue(filled, TextRange(filled.length))
                                                        viewModel.refreshAddressSuggestions(filled)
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
        }

        // Left Tabs Drawer
        BrowserTabsDrawer(
            visible = showTabsDrawer,
            tabs = tabs,
            activeTabId = activeTab.id,
            incognitoMode = incognitoMode,
            onCloseDrawer = { showTabsDrawer = false },
            onToggleIncognito = { viewModel.toggleIncognitoMode() },
            onAddTab = { viewModel.addBrowserTab() },
            onSwitchTab = { viewModel.switchBrowserTab(it) },
            onCloseTab = { viewModel.closeBrowserTab(it) },
            onCloseOtherTabs = { viewModel.closeOtherTabs() },
            onCloseAllTabs = { viewModel.closeAllTabs() }
        )

        // Right 3-Dot Browser Menu Drawer
        BrowserMenuDrawer(
            visible = showMenuDrawer,
            activeTab = activeTab,
            isBookmarked = isBookmarked,
            shields = shields,
            settings = settings,
            onCloseDrawer = { showMenuDrawer = false },
            onBack = { viewModel.handleBrowserBack() },
            onForward = { viewModel.getWebView(activeTab.id)?.goForward() },
            onRefresh = {
                viewModel.getWebView(activeTab.id)?.reload()
                viewModel.showToast("Page refreshed")
            },
            onToggleBookmark = { viewModel.toggleBookmarkForTab(activeTab) },
            onShare = {
                val url = activeTab.url.ifBlank { "https://start.udm.app" }
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, url)
                }
                context.startActivity(Intent.createChooser(sendIntent, "Share link"))
            },
            onNewTab = { viewModel.addBrowserTab(incognito = false) },
            onNewIncognitoTab = { viewModel.addBrowserTab(incognito = true) },
            onShowBookmarks = { viewModel.returnTabToStartPage(activeTab.id) },
            onShowHistory = { showHistoryDialog = true },
            onToggleCloudflareDns = {
                val next = !settings.cloudflareDns
                viewModel.updateSettings { it.copy(cloudflareDns = next) }
                viewModel.showToast(if (next) "Cloudflare 1.1.1.1 DNS enabled" else "System DNS enabled")
            },
            onOpenPasswordManager = { showPasswordDialog = true },
            onToggleBlockAds = { viewModel.updateSettings { it.copy(adBlocking = !it.adBlocking) } },
            onToggleBlockPopups = {
                viewModel.updateSettings { s ->
                    val nextBlock = !s.blockPopups
                    val nextPolicy = if (nextBlock) {
                        if (s.popupPolicy == PopupPolicy.ALWAYS_ALLOW) PopupPolicy.ASK_ME else s.popupPolicy
                    } else {
                        PopupPolicy.ALWAYS_ALLOW
                    }
                    s.copy(blockPopups = nextBlock, popupPolicy = nextPolicy)
                }
            },
            onToggleDisableAdblockSite = {
                viewModel.updateTab(activeTab.id) { it.copy(disableAdblockOnSite = !it.disableAdblockOnSite) }
                viewModel.getWebView(activeTab.id)?.reload()
            },
            onOpenFilesPopup = { showFilesDialog = true },
            onHideElement = {
                val wv = viewModel.getWebView(activeTab.id)
                if (wv == null || !hasPage) {
                    viewModel.showToast("Open a webpage first")
                } else {
                    wv.evaluateJavascript(AdBlockEngine.ELEMENT_HIDE_PICKER_JS) { res ->
                        if (res?.contains("on") == true) {
                            viewModel.showToast("Tap any banner/element to hide it")
                        }
                    }
                }
            },
            onFindInPage = {
                if (hasPage) showFindBar = true else viewModel.showToast("Open a webpage first")
            },
            onToggleDesktopSite = {
                val nextDesktop = !activeTab.desktopSite
                viewModel.updateTab(activeTab.id) { it.copy(desktopSite = nextDesktop) }
                viewModel.getWebView(activeTab.id)?.apply {
                    this.settings.userAgentString = if (nextDesktop) DESKTOP_UA else MOBILE_UA
                    reload()
                }
                viewModel.showToast("Desktop Site ${if (nextDesktop) "on" else "off"}")
            },
            onCopyLink = {
                val url = activeTab.url.ifBlank { "https://start.udm.app" }
                copyToClipboard(context, url)
                viewModel.showToast("Link copied")
            },
            onOpenInApp = {
                if (hasPage) {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(activeTab.url)))
                    }.onFailure { viewModel.showToast("No external app found") }
                } else {
                    viewModel.showToast("No active page URL")
                }
            },
            onRememberAndExit = {
                viewModel.selectMainTab(MainNavTab.TRANSFERS)
                viewModel.showToast("Tabs remembered • Switched to Transfers")
            },
            onExitBrowser = {
                viewModel.closeAllTabs()
                viewModel.selectMainTab(MainNavTab.TRANSFERS)
                viewModel.showToast("Exited Browser")
            }
        )

        // Fullscreen HTML5 Video Container
        fullscreenCustomView?.let { customView ->
            val activity = context as? Activity
            DisposableEffect(customView, settings.autoRotateFullscreen) {
                if (settings.autoRotateFullscreen) {
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
                }
                onDispose {
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                AndroidView(
                    factory = { customView },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    // Detected Files Modal
    if (showFilesDialog) {
        DetectedFilesDialog(
            detectedItems = detectedMedia,
            settings = settings,
            isRefreshLinkMode = refreshTargetDownloadId != null,
            onDismiss = { showFilesDialog = false },
            onPreview = { media ->
                showFilesDialog = false
                val subs = media.subtitles.ifEmpty { viewModel.mediaExtractor.getSubtitlesForTab(activeTab.id) }
                viewModel.launchPlayer(media.name, media.url, media.headers, subs)
            },
            onDownload = { media ->
                showFilesDialog = false
                if (refreshTargetDownloadId != null) {
                    viewModel.applyRefreshedMedia(media)
                } else {
                    viewModel.openDownloadPrompt(
                        url = media.url,
                        fileName = media.name,
                        pageUrl = media.pageUrl,
                        headers = media.headers,
                        isHls = media.isHls,
                        knownSizeBytes = media.sizeBytes
                    )
                }
            }
        )
    }

    // History Modal
    if (showHistoryDialog) {
        UdmDialogShell(
            title = "History",
            subtitle = "${history.size} visited pages",
            icon = Icons.Rounded.History,
            onDismiss = { showHistoryDialog = false }
        ) {
            if (history.isEmpty()) {
                Text(
                    "No browsing history yet.",
                    color = p.textSecondary,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(history, key = { it.id }) { h ->
                        BentoCard(
                            shape = RoundedCornerShape(14.dp),
                            backgroundColor = p.input,
                            onClick = {
                                showHistoryDialog = false
                                viewModel.openUrlInActiveOrNewTab(h.url)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(h.title, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(h.url, style = UdmMonoTextStyle, color = p.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                Button(
                    onClick = {
                        viewModel.clearHistory()
                        showHistoryDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.dangerBg, contentColor = p.danger),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Clear history", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    // Password Manager Modal
    if (showPasswordDialog) {
        var vaultUnlocked by remember { mutableStateOf(!viewModel.isVaultLocked()) }
        var pinAttempt by remember { mutableStateOf("") }
        var pinError by remember { mutableStateOf(false) }
        var host by remember { mutableStateOf(viewModel.adBlockEngine.extractHost(activeTab.url) ?: "") }
        var user by remember { mutableStateOf("") }
        var pass by remember { mutableStateOf("") }
        UdmDialogShell(
            title = "Password Manager",
            subtitle = if (!vaultUnlocked) "PIN locked" else "${credentials.size} saved entries",
            icon = if (!vaultUnlocked) Icons.Rounded.Lock else Icons.Rounded.Key,
            onDismiss = { showPasswordDialog = false }
        ) {
            if (!vaultUnlocked) {
                OutlinedTextField(
                    value = pinAttempt,
                    onValueChange = { pinAttempt = it; pinError = false },
                    label = { Text("Enter Vault PIN", fontSize = 12.sp) },
                    isError = pinError,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = p.accent,
                        unfocusedBorderColor = p.borderSubtle,
                        focusedTextColor = p.textPrimary,
                        unfocusedTextColor = p.textPrimary
                    )
                )
                if (pinError) {
                    Text("Incorrect PIN", color = p.danger, fontSize = 11.sp)
                }
                Button(
                    onClick = {
                        if (viewModel.verifyVaultPin(pinAttempt)) {
                            vaultUnlocked = true
                        } else {
                            pinError = true
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Unlock", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
            } else {
                OutlinedTextField(
                    value = host, onValueChange = { host = it },
                    label = { Text("Site domain", fontSize = 12.sp) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = user, onValueChange = { user = it },
                        label = { Text("Username", fontSize = 12.sp) },
                        singleLine = true, modifier = Modifier.weight(1f),
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                    )
                    OutlinedTextField(
                        value = pass, onValueChange = { pass = it },
                        label = { Text("Password", fontSize = 12.sp) },
                        singleLine = true, modifier = Modifier.weight(1f),
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = p.accent, unfocusedBorderColor = p.borderSubtle, focusedTextColor = p.textPrimary, unfocusedTextColor = p.textPrimary)
                    )
                }
                Button(
                    onClick = {
                        if (host.isNotBlank() && user.isNotBlank() && pass.isNotBlank()) {
                            viewModel.saveCredential(host.trim(), user.trim(), pass)
                            user = ""; pass = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentFg),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Save Credential", fontWeight = FontWeight.Bold, fontSize = 12.sp) }

                if (credentials.isNotEmpty()) {
                    LazyColumn(modifier = Modifier.heightIn(max = 180.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(credentials, key = { it.id }) { c ->
                            BentoCard(shape = RoundedCornerShape(12.dp), backgroundColor = p.input) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(c.host, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        Text(c.username, color = p.textSecondary, fontSize = 11.sp)
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Icon(
                                            Icons.Rounded.ContentCopy,
                                            contentDescription = "Copy password",
                                            tint = p.accent,
                                            modifier = Modifier.size(18.dp).clickable {
                                                val decoded = String(android.util.Base64.decode(c.encryptedPassword, android.util.Base64.NO_WRAP))
                                                copyToClipboard(context, decoded)
                                                viewModel.showToast("Password copied")
                                            }
                                        )
                                        Icon(
                                            Icons.Rounded.DeleteOutline,
                                            contentDescription = "Delete credential",
                                            tint = p.textSecondary,
                                            modifier = Modifier.size(18.dp).clickable { viewModel.deleteCredential(c.id) }
                                        )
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StartPageContent(
    startPageMode: String,
    bookmarks: List<BookmarkEntity>,
    history: List<HistoryEntity>,
    onOpenUrl: (String) -> Unit,
    onDeleteBookmark: (BookmarkEntity) -> Unit,
    onSwipeRightToTabs: () -> Unit,
    onTapBlank: () -> Unit
) {
    val p = LocalUdmPalette.current
    var dragAccum by remember { mutableFloatStateOf(0f) }

    val showOftenVisited = startPageMode.contains("Often visited", ignoreCase = true)
    val isBlankMode = startPageMode.equals("Blank page", ignoreCase = true)

    val topSites = remember(history, showOftenVisited) {
        if (!showOftenVisited) emptyList()
        else {
            history
                .filter { it.url.startsWith("http", ignoreCase = true) }
                .groupBy { h ->
                    runCatching { Uri.parse(h.url).host?.removePrefix("www.") ?: h.url }.getOrDefault(h.url)
                }
                .entries
                .sortedByDescending { it.value.size }
                .take(6)
                .map { (host, list) ->
                    val latest = list.first()
                    host to latest.url
                }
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
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (topSites.isNotEmpty()) {
                    item {
                        Text(
                            text = "OFTEN VISITED",
                            color = p.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.2.sp,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                        )
                    }
                    item {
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
                    item {
                        Text(
                            text = "BOOKMARKS",
                            color = p.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.2.sp,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                        )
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

private class WebViewUiCallbacks(
    var onFindMatches: (Int, Int) -> Unit,
    var onFullscreenShow: (View, WebChromeClient.CustomViewCallback) -> Unit,
    var onFullscreenHide: () -> Unit,
    var onLoadFinished: () -> Unit,
    var isDarkTheme: Boolean
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun UdmWebViewContainer(
    tab: BrowserTab,
    settings: UdmSettings,
    viewModel: UdmViewModel,
    onFindMatches: (Int, Int) -> Unit,
    onFullscreenShow: (View, WebChromeClient.CustomViewCallback) -> Unit,
    onFullscreenHide: () -> Unit,
    onLoadFinished: () -> Unit
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    val tabId = tab.id

    val webView = remember(tabId) {
        viewModel.getOrCreateWebView(tab, context) { wrappedContext ->
            val callbacks = WebViewUiCallbacks(
                onFindMatches = onFindMatches,
                onFullscreenShow = onFullscreenShow,
                onFullscreenHide = onFullscreenHide,
                onLoadFinished = onLoadFinished,
                isDarkTheme = p.isDark
            )

            WebView(wrappedContext).apply {
                tag = callbacks
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(android.graphics.Color.BLACK)

                this.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = !tab.incognito
                    mediaPlaybackRequiresUserGesture = false
                    allowFileAccess = false
                    allowContentAccess = true
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = false
                    loadWithOverviewMode = true
                    useWideViewPort = true
                    builtInZoomControls = true
                    displayZoomControls = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    userAgentString = if (tab.desktopSite) DESKTOP_UA else MOBILE_UA
                    textZoom = settings.textSizePct
                    cacheMode = if (tab.incognito) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
                    @Suppress("DEPRECATION")
                    saveFormData = !tab.incognito
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, !tab.incognito)

                setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                    (tag as? WebViewUiCallbacks)?.onFindMatches?.invoke(activeMatchOrdinal, numberOfMatches)
                }

                fun latestTab(): BrowserTab =
                    viewModel.browserTabs.value.firstOrNull { it.id == tabId } ?: tab

                fun latestSettings(): UdmSettings = viewModel.settings.value

                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onMediaDetected(url: String, mime: String, title: String, isNetworkHook: Boolean) {
                            val t = latestTab()
                            val s = latestSettings()
                            val page = t.url
                            val cookie = runCatching { CookieManager.getInstance().getCookie(page) }.getOrNull().orEmpty()
                            val ua = if (t.desktopSite) DESKTOP_UA else MOBILE_UA
                            val headers = buildMap {
                                if (page.isNotBlank()) put("Referer", page)
                                if (cookie.isNotBlank()) put("Cookie", cookie)
                                put("User-Agent", ua)
                            }
                            viewModel.mediaExtractor.onDomMediaDetected(
                                tabId = tabId,
                                url = url,
                                pageUrl = page,
                                mimeHint = mime,
                                titleHint = title,
                                headers = headers,
                                fromFetchOrXhr = isNetworkHook,
                                searchSources = s.searchSources,
                                subtitlesEnabled = s.subtitlesEnabled
                            )
                        }

                        @JavascriptInterface
                        fun onPopupAttempt(url: String, hasGesture: Boolean) {
                            post {
                                val t = latestTab()
                                val s = latestSettings()
                                val isKnownAd = viewModel.adBlockEngine.isPopupOrAdNavigation(url)
                                if (isKnownAd || !hasGesture) {
                                    when {
                                        !s.blockPopups && s.popupPolicy == PopupPolicy.ALWAYS_ALLOW ->
                                            viewModel.addBrowserTab(url, t.incognito)
                                        s.popupPolicy == PopupPolicy.ALWAYS_BLOCK || isKnownAd ->
                                            viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                        else ->
                                            viewModel.requestRedirectPermission(tabId, url, isPopup = true)
                                    }
                                } else {
                                    if (s.popupPolicy == PopupPolicy.ALWAYS_BLOCK) {
                                        viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                    } else {
                                        viewModel.addBrowserTab(url, t.incognito)
                                    }
                                }
                            }
                        }

                        @JavascriptInterface
                        fun onElementHidden(tagName: String) {
                            post { viewModel.showToast("Hidden <${tagName.lowercase()}> element") }
                        }
                    },
                    "UDMBridge"
                )

                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        val safeUrl = url ?: return
                        viewModel.updateTab(tabId) {
                            it.copy(
                                url = safeUrl,
                                subtitle = safeUrl,
                                isLoading = true,
                                canGoBack = view?.canGoBack() ?: false,
                                canGoForward = view?.canGoForward() ?: false
                            )
                        }
                        view?.evaluateJavascript(MediaExtractorEngine.MEDIA_SNIFFER_JS, null)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val cb = tag as? WebViewUiCallbacks
                        cb?.onLoadFinished?.invoke()
                        val safeUrl = url ?: return
                        val pageTitle = view?.title?.takeIf { it.isNotBlank() } ?: safeUrl
                        val t = latestTab()
                        val s = latestSettings()
                        viewModel.updateTab(tabId) {
                            it.copy(
                                url = safeUrl,
                                title = pageTitle,
                                subtitle = safeUrl,
                                isLoading = false,
                                loadProgress = 100,
                                canGoBack = view?.canGoBack() ?: false,
                                canGoForward = view?.canGoForward() ?: false
                            )
                        }
                        viewModel.recordHistoryIfEnabled(t, pageTitle, safeUrl)

                        if (s.adBlocking && !t.disableAdblockOnSite) {
                            view?.evaluateJavascript(AdBlockEngine.COSMETIC_ADBLOCK_JS, null)
                        }
                        if (s.darkPages && (cb?.isDarkTheme == true)) {
                            view?.evaluateJavascript(AdBlockEngine.DARK_PAGE_CSS_JS, null)
                        }
                        view?.evaluateJavascript(MediaExtractorEngine.MEDIA_SNIFFER_JS, null)
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val reqUrl = request?.url?.toString() ?: return null
                        val t = latestTab()
                        val s = latestSettings()
                        val pageUrl = t.url
                        val pageHost = viewModel.adBlockEngine.extractHost(pageUrl)

                        val verdict = viewModel.adBlockEngine.evaluateRequest(
                            requestUrl = reqUrl,
                            pageHost = pageHost,
                            adBlockingEnabled = s.adBlocking,
                            siteDisabled = t.disableAdblockOnSite,
                            allowedSites = s.allowedSites
                        )
                        if (verdict != BlockVerdict.ALLOW) {
                            viewModel.recordShieldBlock(verdict)
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }

                        val headers = buildMap {
                            request.requestHeaders?.forEach { (k, v) -> put(k, v) }
                            if (!containsKey("Referer") && pageUrl.isNotBlank()) put("Referer", pageUrl)
                            val cookie = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull()
                            if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                        }
                        viewModel.mediaExtractor.inspectNetworkRequest(
                            tabId = tabId,
                            url = reqUrl,
                            pageUrl = pageUrl,
                            headers = headers,
                            searchSources = s.searchSources,
                            subtitlesEnabled = s.subtitlesEnabled
                        )
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val targetUrl = request?.url?.toString() ?: return false
                        if (!targetUrl.startsWith("http://", true) && !targetUrl.startsWith("https://", true)) {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                            }
                            return true
                        }

                        if (!request.isForMainFrame) return false

                        val t = latestTab()
                        val s = latestSettings()
                        val hasGesture = request.hasGesture()
                        val isKnownAdPopup = viewModel.adBlockEngine.isPopupOrAdNavigation(targetUrl)

                        // Genuine user taps on normal links/search results pass straight through without prompts
                        if (hasGesture && !isKnownAdPopup) {
                            return false
                        }

                        if (viewModel.consumeOneTimeAllowed(targetUrl)) return false
                        if (viewModel.isRedirectAlreadyAllowed(t.url, targetUrl)) return false

                        val isCrossDomain = viewModel.adBlockEngine.isCrossDomainRedirect(t.url, targetUrl)
                        val isUnsolicitedAutoRedirect = !hasGesture && isCrossDomain && t.url.isNotBlank()

                        if (isKnownAdPopup || isUnsolicitedAutoRedirect) {
                            if (!s.blockPopups && s.popupPolicy == PopupPolicy.ALWAYS_ALLOW) {
                                return false
                            }
                            return when (s.popupPolicy) {
                                PopupPolicy.ALWAYS_ALLOW -> false
                                PopupPolicy.ALWAYS_BLOCK -> {
                                    viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                    true
                                }
                                PopupPolicy.ASK_ME -> {
                                    if (isKnownAdPopup && s.blockPopups) {
                                        viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                        true
                                    } else {
                                        viewModel.requestRedirectPermission(tabId, targetUrl, isPopup = false)
                                        true
                                    }
                                }
                            }
                        }
                        return false
                    }
                }

                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        viewModel.updateTab(tabId) {
                            it.copy(
                                loadProgress = newProgress,
                                isLoading = newProgress < 100,
                                canGoBack = view?.canGoBack() ?: it.canGoBack,
                                canGoForward = view?.canGoForward() ?: it.canGoForward
                            )
                        }
                    }

                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        if (!title.isNullOrBlank()) {
                            viewModel.updateTab(tabId) { it.copy(title = title) }
                        }
                    }

                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: Message?
                    ): Boolean {
                        val t = latestTab()
                        val s = latestSettings()
                        val hrefMsg = view?.handler?.obtainMessage()
                        val target = if (hrefMsg != null) {
                            view.requestFocusNodeHref(hrefMsg)
                            hrefMsg.data?.getString("url")?.takeIf { it.isNotBlank() }
                        } else null

                        val isKnownAdPopup = target != null && viewModel.adBlockEngine.isPopupOrAdNavigation(target)

                        if (isUserGesture && !isKnownAdPopup && target != null) {
                            if (s.popupPolicy == PopupPolicy.ALWAYS_BLOCK) {
                                viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                            } else {
                                viewModel.addBrowserTab(target, t.incognito)
                            }
                            return true
                        }

                        if (!isUserGesture || isKnownAdPopup) {
                            if (target != null && s.popupPolicy == PopupPolicy.ASK_ME && !isKnownAdPopup && !s.blockPopups) {
                                viewModel.requestRedirectPermission(tabId, target, isPopup = true)
                            } else if (target != null && s.popupPolicy == PopupPolicy.ASK_ME && !isKnownAdPopup) {
                                viewModel.requestRedirectPermission(tabId, target, isPopup = true)
                            } else if (s.popupPolicy == PopupPolicy.ALWAYS_ALLOW && !s.blockPopups && target != null) {
                                viewModel.addBrowserTab(target, t.incognito)
                            } else {
                                viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                            }
                            return true
                        }

                        if (s.popupPolicy == PopupPolicy.ALWAYS_BLOCK || s.blockPopups) {
                            viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                            return true
                        }
                        return false
                    }

                    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                        if (view != null && callback != null) {
                            (tag as? WebViewUiCallbacks)?.onFullscreenShow?.invoke(view, callback)
                        }
                    }

                    override fun onHideCustomView() {
                        (tag as? WebViewUiCallbacks)?.onFullscreenHide?.invoke()
                    }
                }

                setDownloadListener { dlUrl, userAgent, contentDisposition, mimetype, contentLength ->
                    val t = latestTab()
                    val cookie = runCatching { CookieManager.getInstance().getCookie(dlUrl) }.getOrNull().orEmpty()
                    val headers = buildMap {
                        if (t.url.isNotBlank()) put("Referer", t.url)
                        if (cookie.isNotBlank()) put("Cookie", cookie)
                        if (!userAgent.isNullOrBlank()) put("User-Agent", userAgent)
                    }
                    val name = android.webkit.URLUtil.guessFileName(dlUrl, contentDisposition, mimetype)
                    viewModel.openDownloadPrompt(
                        url = dlUrl,
                        fileName = name,
                        pageUrl = t.url,
                        headers = headers,
                        knownSizeBytes = contentLength
                    )
                }
            }
        }
    }

    DisposableEffect(tabId) {
        onDispose {
            viewModel.releaseWebViewContext(tabId)
        }
    }

    // Keep callbacks & display preferences up to date across tab switches without reloading
    LaunchedEffect(webView, settings.textSizePct, settings.darkPages, tab.desktopSite, tab.incognito, p.isDark, onFindMatches, onFullscreenShow, onFullscreenHide, onLoadFinished) {
        (webView.tag as? WebViewUiCallbacks)?.let { cb ->
            cb.onFindMatches = onFindMatches
            cb.onFullscreenShow = onFullscreenShow
            cb.onFullscreenHide = onFullscreenHide
            cb.onLoadFinished = onLoadFinished
            cb.isDarkTheme = p.isDark
        }
        webView.settings.textZoom = settings.textSizePct
        webView.settings.userAgentString = if (tab.desktopSite) DESKTOP_UA else MOBILE_UA
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, !tab.incognito)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, settings.darkPages && p.isDark)
        }
        if (tab.url.isNotBlank() && !viewModel.hasLoadedInitialUrl(tabId)) {
            viewModel.markInitialUrlLoaded(tabId)
            webView.loadUrl(tab.url)
        }
    }

    AndroidView(
        factory = { hostCtx ->
            FrameLayout(hostCtx).apply {
                (webView.parent as? ViewGroup)?.removeView(webView)
                addView(
                    webView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        },
        update = { container ->
            if (webView.parent !== container) {
                (webView.parent as? ViewGroup)?.removeView(webView)
                container.removeAllViews()
                container.addView(
                    webView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        },
        modifier = Modifier.fillMaxSize()
    )
}
