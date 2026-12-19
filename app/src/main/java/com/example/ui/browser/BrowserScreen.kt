package com.example.ui.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.browser.AdBlockEngine
import com.example.browser.BlockVerdict
import com.example.browser.DetectedMediaItem
import com.example.browser.MediaExtractorEngine
import com.example.browser.NavigationInitiation
import com.example.browser.RedirectAction
import com.example.browser.RedirectNavigationContext
import com.example.browser.ResourceType
import com.example.data.local.BookmarkEntity
import com.example.data.local.HistoryEntity
import com.example.data.local.SavedCredentialEntity
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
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

private fun isMediaOrStreamUrlForCookies(url: String): Boolean {
    val lower = url.lowercase()
    val path = lower.substringBefore('?')
    if (path.endsWith(".css") || path.endsWith(".js") || path.endsWith(".mjs") ||
        path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
        path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".svg") ||
        path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ico")
    ) {
        return false
    }
    return path.endsWith(".m3u8") || path.endsWith(".mpd") || path.endsWith(".mp4") ||
        path.endsWith(".m4v") || path.endsWith(".mkv") || path.endsWith(".webm") ||
        path.endsWith(".mov") || path.endsWith(".avi") || path.endsWith(".flv") ||
        path.endsWith(".3gp") || path.endsWith(".wmv") || path.endsWith(".m2ts") ||
        path.endsWith(".ogv") || path.endsWith(".mpeg") || path.endsWith(".mpg") ||
        path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".aac") ||
        path.endsWith(".ogg") || path.endsWith(".opus") || path.endsWith(".flac") ||
        path.endsWith(".wav") || path.endsWith(".vtt") || path.endsWith(".srt") ||
        path.endsWith(".zip") || path.endsWith(".rar") || path.endsWith(".7z") ||
        path.endsWith(".pdf") || path.endsWith(".apk") ||
        lower.contains("videoplayback") || lower.contains("mime=video") ||
        lower.contains("mime=audio") || lower.contains("/manifest") ||
        lower.contains("/playlist") || lower.contains("/hls") || lower.contains("/dash") ||
        lower.contains("/stream") || lower.contains("/get_video") || lower.contains("/get_file") ||
        lower.contains("/dl/") || lower.contains("/media/") ||
        lower.contains("master.txt") || lower.contains("index.txt") ||
        lower.contains("playlist.txt") || lower.contains("stream.txt")
}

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
    var addressFieldEverFocused by remember { mutableStateOf(false) }
    var hasTypedAddress by remember(activeTab.id) { mutableStateOf(false) }
    val addressFocusRequester = remember { FocusRequester() }

    LaunchedEffect(activeTab.id, activeTab.url, isAddressFocused) {
        if (!isAddressFocused) {
            addressValue = TextFieldValue(activeTab.url, TextRange.Zero)
        }
    }

    // Request focus and select the entire URL when entering edit mode (cursor stays hidden while all-selected)
    LaunchedEffect(isAddressFocused) {
        if (isAddressFocused) {
            addressFieldEverFocused = false
            if (!hasTypedAddress) {
                val txt = activeTab.url
                addressValue = TextFieldValue(txt, selection = TextRange(0, txt.length))
            }
            runCatching { addressFocusRequester.requestFocus() }
            if (!hasTypedAddress && activeTab.url.isNotEmpty()) {
                delay(40L)
                if (isAddressFocused && !hasTypedAddress) {
                    val txt = addressValue.text
                    addressValue = addressValue.copy(selection = TextRange(0, txt.length))
                }
            }
        } else {
            addressFieldEverFocused = false
        }
    }

    var showTabsDrawer by remember { mutableStateOf(false) }
    var showMenuDrawer by remember { mutableStateOf(false) }
    var showFilesDialog by remember { mutableStateOf(false) }
    var filesDialogCategoryOverride by remember { mutableStateOf<String?>(null) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var findMatchSummary by remember { mutableStateOf("0/0") }
    var fullscreenCustomView by remember { mutableStateOf<View?>(null) }
    var fullscreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    var isPullRefreshing by remember { mutableStateOf(false) }
    var longPressTarget by remember { mutableStateOf<BrowserLongPressTarget?>(null) }
    var selectedHistoryMenuEntry by remember { mutableStateOf<HistoryEntity?>(null) }

    LaunchedEffect(isPullRefreshing) {
        if (isPullRefreshing) {
            delay(8000L)
            isPullRefreshing = false
        }
    }

    val hasPage = activeTab.url.isNotBlank()
    val isBookmarked = hasPage && bookmarks.any { it.url == activeTab.url }

    val currentPageKey = remember(activeTab.url) {
        MediaExtractorEngine.normalizePageKey(activeTab.url)
    }

    val visibleDetectedCount = remember(
        detectedMedia,
        currentPageKey,
        settings.hideSmallFilesInFindVideos,
        settings.minVideoFileSizeBytes,
        settings.defaultFilesCategory
    ) {
        detectedMedia.count { item ->
            val matchesPage = currentPageKey.isBlank() ||
                item.pageUrl.isBlank() ||
                MediaExtractorEngine.normalizePageKey(item.pageUrl) == currentPageKey
            if (!matchesPage) return@count false

            val passesCategory = when (settings.defaultFilesCategory) {
                "Video" -> item.category == com.example.browser.MediaCategory.VIDEO
                "Audio" -> item.category == com.example.browser.MediaCategory.AUDIO
                "Image" -> item.category == com.example.browser.MediaCategory.IMAGE
                else -> item.category != com.example.browser.MediaCategory.IMAGE || item.sizeBytes >= 50L * 1024L
            }
            if (!passesCategory) return@count false

            if (!settings.hideSmallFilesInFindVideos) true
            else if ((item.isHls || item.isDash) && item.sizeBytes <= 0L) true
            else if (item.category == com.example.browser.MediaCategory.IMAGE) item.sizeBytes >= 50L * 1024L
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
            // Top Browser Bar (compact screenshot-matched proportions)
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
                            .size(width = 36.dp, height = 40.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { showTabsDrawer = true }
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
                                text = tabs.size.toString(),
                                color = if (activeTab.incognito) p.accent else p.textPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }

                // Address / Search Pill
                BentoCard(
                    shape = CircleShape,
                    backgroundColor = p.surface,
                    borderColor = if (isAddressFocused) p.accent else p.borderSubtle,
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(start = 10.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (hasPage || isAddressFocused) {
                            Icon(
                                imageVector = when {
                                    isHttpsPage -> Icons.Rounded.Lock
                                    hasPage -> Icons.Rounded.Language
                                    else -> Icons.Rounded.Search
                                },
                                contentDescription = if (isHttpsPage) "Secure connection" else null,
                                tint = when {
                                    isHttpsPage -> Color(0xFF4ADE80)
                                    isAddressFocused -> p.accent
                                    else -> p.textSecondary
                                },
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .then(
                                    if (!isAddressFocused) {
                                        Modifier.clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) {
                                            hasTypedAddress = false
                                            addressValue = TextFieldValue(
                                                text = activeTab.url,
                                                selection = TextRange(0, activeTab.url.length)
                                            )
                                            isAddressFocused = true
                                        }
                                    } else {
                                        Modifier
                                    }
                                ),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (!isAddressFocused) {
                                if (hasPage) {
                                    Text(
                                        text = activeTab.url,
                                        color = p.textPrimary,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("browser_address_input")
                                    )
                                } else {
                                    Text(
                                        text = "Search",
                                        color = p.textSecondary,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("browser_address_input")
                                    )
                                }
                            } else {
                                if (addressValue.text.isEmpty()) {
                                    Text(
                                        text = "Search with ${settings.searchEngine} or type address",
                                        color = p.textSecondary,
                                        fontSize = 14.sp,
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
                                    textStyle = TextStyle(color = p.textPrimary, fontSize = 14.sp),
                                    cursorBrush = if (isAllSelected) SolidColor(Color.Transparent) else SolidColor(p.accent),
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
                                        .focusRequester(addressFocusRequester)
                                        .onFocusChanged { fs ->
                                            if (fs.isFocused) {
                                                addressFieldEverFocused = true
                                            } else if (addressFieldEverFocused && isAddressFocused) {
                                                addressFieldEverFocused = false
                                                isAddressFocused = false
                                                hasTypedAddress = false
                                                viewModel.clearAddressSuggestions()
                                                addressValue = TextFieldValue(activeTab.url, TextRange.Zero)
                                            }
                                        }
                                        .testTag("browser_address_input")
                                )
                            }
                        }

                        if (isAddressFocused) {
                            if (addressValue.text.isNotEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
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
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        } else if (hasPage && (activeTab.isLoading || isPullRefreshing)) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .clickable {
                                        viewModel.getWebView(activeTab.id)?.stopLoading()
                                        isPullRefreshing = false
                                        viewModel.updateTab(activeTab.id) { it.copy(isLoading = false) }
                                    }
                                    .testTag("browser_stop_btn"),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Stop loading",
                                    tint = p.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .clickable {
                                        if (hasPage) {
                                            viewModel.markUserInitiatedHistoryNav(activeTab.id)
                                            viewModel.getWebView(activeTab.id)?.reload()
                                        } else {
                                            viewModel.showToast("Open a page to refresh")
                                        }
                                    }
                                    .testTag("browser_refresh_btn"),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Refresh page",
                                    tint = p.textSecondary,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }
                }

                // Extracted Files / Download button with live badge + 3-dot Menu
                AnimatedVisibility(visible = !isAddressFocused) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Box(
                                modifier = Modifier
                                    .size(width = 34.dp, height = 40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        filesDialogCategoryOverride = null
                                        showFilesDialog = true
                                    }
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

                        // 3-Dot Browser Menu
                        Box(
                            modifier = Modifier
                                .size(width = 30.dp, height = 40.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { showMenuDrawer = true }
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
                            .minimumInteractiveComponentSize()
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
                            .minimumInteractiveComponentSize()
                            .size(22.dp)
                            .clickable { viewModel.getWebView(activeTab.id)?.findNext(false) }
                    )
                    Icon(
                        Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "Next",
                        tint = p.textPrimary,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(22.dp)
                            .clickable { viewModel.getWebView(activeTab.id)?.findNext(true) }
                    )
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Close find",
                        tint = p.textSecondary,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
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
                                    val prevView = fullscreenCustomView
                                    val prevCb = fullscreenCallback
                                    if (prevView != null && prevView !== view) {
                                        runCatching { (prevView.parent as? ViewGroup)?.removeView(prevView) }
                                    }
                                    if (prevCb != null && prevCb !== cb) {
                                        runCatching { prevCb.onCustomViewHidden() }
                                    }
                                    fullscreenCustomView = view
                                    fullscreenCallback = cb
                                },
                                onFullscreenHide = {
                                    fullscreenCustomView?.let { v ->
                                        runCatching { (v.parent as? ViewGroup)?.removeView(v) }
                                    }
                                    fullscreenCustomView = null
                                    fullscreenCallback = null
                                },
                                onLoadFinished = { isPullRefreshing = false },
                                onLongPressTarget = { target ->
                                    longPressTarget = target
                                }
                            )
                        }
                    }

                    if (settings.pullToRefresh) {
                        PullToRefreshBox(
                            isRefreshing = isPullRefreshing,
                            onRefresh = {
                                isPullRefreshing = true
                                viewModel.markUserInitiatedHistoryNav(activeTab.id)
                                viewModel.updateTab(activeTab.id) { it.copy(isLoading = true) }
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

                // Address Bar Tap-Outside Click Shield (keeps webpage fully visible below while consuming taps)
                if (isAddressFocused) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(if (hasTypedAddress) Color.Black.copy(alpha = 0.45f) else Color.Transparent)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { dismissAddressEdit() }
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
                                                    .minimumInteractiveComponentSize()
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
            onForward = {
                viewModel.markUserInitiatedHistoryNav(activeTab.id)
                viewModel.getWebView(activeTab.id)?.goForward()
            },
            onRefresh = {
                viewModel.markUserInitiatedHistoryNav(activeTab.id)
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
            onToggleBlockAds = {
                viewModel.setProtectionMode(
                    if (settings.protectionMode == ProtectionMode.DISABLED || !settings.adBlocking) {
                        ProtectionMode.STANDARD
                    } else {
                        ProtectionMode.DISABLED
                    }
                )
            },
            onToggleBlockPopups = { viewModel.toggleBlockPopups() },
            onToggleDisableAdblockSite = {
                viewModel.toggleSiteException(activeTab.id, activeTab.url)
            },
            onOpenFilesPopup = { category ->
                filesDialogCategoryOverride = category
                showFilesDialog = true
            },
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
                    this.settings.userAgentString = if (nextDesktop) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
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
                (context as? Activity)?.finish()
            }
        )

        // Exit fullscreen cleanly if the active tab changes
        LaunchedEffect(activeTab.id) {
            if (fullscreenCustomView != null || fullscreenCallback != null) {
                fullscreenCallback?.let { cb -> runCatching { cb.onCustomViewHidden() } }
                fullscreenCustomView?.let { v -> runCatching { (v.parent as? ViewGroup)?.removeView(v) } }
                fullscreenCustomView = null
                fullscreenCallback = null
            }
        }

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
                    factory = { hostCtx ->
                        FrameLayout(hostCtx).apply {
                            (customView.parent as? ViewGroup)?.removeView(customView)
                            addView(
                                customView,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                    },
                    update = { container ->
                        if (customView.parent !== container) {
                            (customView.parent as? ViewGroup)?.removeView(customView)
                            container.removeAllViews()
                            container.addView(
                                customView,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                    },
                    onRelease = { container ->
                        container.removeAllViews()
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    // Long-press Link / Image Context Menu
    longPressTarget?.let { target ->
        fun cleanActionUrl(raw: String): String {
            val unwrapped = viewModel.adBlockEngine.unwrapSearchClickUrl(raw) ?: raw
            val enabledLists = viewModel.adBlockEngine.enabledSet(settings.filterLists)
            return if (settings.adBlocking && !activeTab.disableAdblockOnSite) {
                viewModel.adBlockEngine.stripTrackingParams(unwrapped, enabledLists)
            } else {
                unwrapped
            }
        }

        BrowserLinkContextSheet(
            target = target,
            onDismiss = { longPressTarget = null },
            onOpenInNewTab = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                if (viewModel.adBlockEngine.isSearchEngineHost(activeTab.url)) {
                    viewModel.markSearchTransitionGrace(activeTab.id, 10_000L)
                }
                viewModel.addBrowserTab(resolved, incognito = activeTab.incognito, switchToTab = true)
            },
            onOpenInBackgroundTab = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                viewModel.addBrowserTab(resolved, incognito = activeTab.incognito, switchToTab = false)
            },
            onCopyLink = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                copyToClipboard(context, resolved)
                viewModel.showToast("Link copied")
            },
            onDownloadLink = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                val cookie = runCatching { CookieManager.getInstance().getCookie(resolved) }.getOrNull().orEmpty()
                val ua = if (activeTab.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
                val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
                    buildMap {
                        if (activeTab.url.isNotBlank()) put("Referer", activeTab.url)
                        if (cookie.isNotBlank()) put("Cookie", cookie)
                        put("User-Agent", ua)
                    },
                    fallbackReferer = activeTab.url
                )
                val fileName = URLUtil.guessFileName(resolved, null, null)
                viewModel.openDownloadPrompt(
                    url = resolved,
                    fileName = fileName,
                    pageUrl = activeTab.url,
                    headers = headers
                )
            },
            onShareLink = { rawUrl ->
                val resolved = cleanActionUrl(rawUrl)
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, resolved)
                }
                runCatching {
                    context.startActivity(Intent.createChooser(sendIntent, "Share link"))
                }
            }
        )
    }

    // Detected Files Modal
    if (showFilesDialog) {
        DetectedFilesDialog(
            detectedItems = detectedMedia,
            settings = settings,
            isRefreshLinkMode = refreshTargetDownloadId != null,
            currentPageUrl = activeTab.url,
            initialCategoryOverride = filesDialogCategoryOverride,
            onDismiss = { showFilesDialog = false },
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
                        val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                        @OptIn(ExperimentalFoundationApi::class)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(p.input)
                                .border(1.dp, p.borderSubtle, RoundedCornerShape(14.dp))
                                .combinedClickable(
                                    onClick = {
                                        showHistoryDialog = false
                                        viewModel.openUrlInActiveOrNewTab(h.url)
                                    },
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        selectedHistoryMenuEntry = h
                                    }
                                )
                                .padding(12.dp)
                        ) {
                            Column {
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

    // History Long-Press Options Modal
    selectedHistoryMenuEntry?.let { entry ->
        UdmDialogShell(
            title = entry.title.ifBlank { "History item" },
            subtitle = entry.url,
            icon = Icons.Rounded.History,
            onDismiss = { selectedHistoryMenuEntry = null }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BentoCard(
                    shape = RoundedCornerShape(12.dp),
                    backgroundColor = p.input,
                    onClick = {
                        selectedHistoryMenuEntry = null
                        showHistoryDialog = false
                        viewModel.openUrlInActiveOrNewTab(entry.url)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Open in current tab", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
                }
                BentoCard(
                    shape = RoundedCornerShape(12.dp),
                    backgroundColor = p.input,
                    onClick = {
                        selectedHistoryMenuEntry = null
                        showHistoryDialog = false
                        viewModel.addBrowserTab(entry.url, incognito = activeTab.incognito, switchToTab = true)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Open in new tab", color = p.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
                }
                BentoCard(
                    shape = RoundedCornerShape(12.dp),
                    backgroundColor = p.input,
                    onClick = {
                        selectedHistoryMenuEntry = null
                        viewModel.addBrowserTab(entry.url, incognito = activeTab.incognito, switchToTab = false)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Open in background tab", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
                }
                BentoCard(
                    shape = RoundedCornerShape(12.dp),
                    backgroundColor = p.input,
                    onClick = {
                        selectedHistoryMenuEntry = null
                        copyToClipboard(context, entry.url)
                        viewModel.showToast("Link copied")
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Copy link", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
                }
                BentoCard(
                    shape = RoundedCornerShape(12.dp),
                    backgroundColor = p.dangerBg,
                    onClick = {
                        selectedHistoryMenuEntry = null
                        viewModel.deleteHistoryEntry(entry.id)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Delete from history", color = p.danger, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp))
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
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .size(18.dp)
                                                .clickable {
                                                    val decoded = viewModel.decryptCredentialPassword(c.encryptedPassword)
                                                    copyToClipboard(context, decoded, isSensitive = true)
                                                    viewModel.showToast("Password copied")
                                                }
                                        )
                                        Icon(
                                            Icons.Rounded.DeleteOutline,
                                            contentDescription = "Delete credential",
                                            tint = p.textSecondary,
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .size(18.dp)
                                                .clickable { viewModel.deleteCredential(c.id) }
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

private val EMPTY_BYTES = ByteArray(0)
private val EMPTY_JS_BYTES = "/* */".toByteArray(Charsets.UTF_8)
private val EMPTY_HTML_BYTES = "<!doctype html><html><body></body></html>".toByteArray(Charsets.UTF_8)
private val EMPTY_JSON_BYTES = "{}".toByteArray(Charsets.UTF_8)
private val EMPTY_VAST_BYTES = "<VAST version=\"3.0\"></VAST>".toByteArray(Charsets.UTF_8)
private val IMA_STUB_BYTES = """
(function(){
  window.google=window.google||{};
  var noop=function(){};
  var AdEvType={ALL_ADS_COMPLETED:'allAdsCompleted',CONTENT_RESUME_REQUESTED:'contentResumeRequested',CONTENT_PAUSE_REQUESTED:'contentPauseRequested',COMPLETE:'complete',LOADED:'loaded',STARTED:'started',SKIPPED:'skipped'};
  var ErrEvType={AD_ERROR:'adError'};
  var MgrEvType={ADS_MANAGER_LOADED:'adsManagerLoaded'};
  function FakeAdsManager(){
    this._ls={};
    this.addEventListener=function(t,fn){(this._ls[t]=this._ls[t]||[]).push(fn);};
    this.removeEventListener=noop;
    this._emit=function(t,d){var a=this._ls[t]||[];for(var i=0;i<a.length;i++){try{a[i](d||{});}catch(e){}}};
    this.init=noop;
    this.resize=noop;
    this.setVolume=noop;
    this.getVolume=function(){return 1;};
    this.getRemainingTime=function(){return 0;};
    this.destroy=noop;
    this.stop=noop;
    this.pause=noop;
    this.resume=noop;
    this.start=function(){
      var self=this;
      setTimeout(function(){
        self._emit(AdEvType.CONTENT_RESUME_REQUESTED,{});
        self._emit(AdEvType.ALL_ADS_COMPLETED,{});
        self._emit(AdEvType.COMPLETE,{});
      },0);
    };
  }
  window.google.ima={
    settings:{setVpaidMode:noop,setLocale:noop,setDisableCustomPlaybackForIOS10Plus:noop,setNumRedirects:noop,setPlayerType:noop,setPlayerVersion:noop},
    ViewMode:{NORMAL:'normal',FULLSCREEN:'fullscreen'},
    ImaSdkSettings:{VpaidMode:{DISABLED:0,ENABLED:1,INSECURE:2}},
    AdDisplayContainer:function(){this.initialize=noop;this.destroy=noop;},
    AdsRenderingSettings:function(){},
    AdsRequest:function(){},
    AdEvent:{Type:AdEvType},
    AdErrorEvent:{Type:ErrEvType},
    AdsManagerLoadedEvent:{Type:MgrEvType},
    AdsLoader:function(){
      this._ls={};
      this.getSettings=function(){return window.google.ima.settings;};
      this.addEventListener=function(t,fn){(this._ls[t]=this._ls[t]||[]).push(fn);};
      this.removeEventListener=noop;
      this.contentComplete=noop;
      this.destroy=noop;
      this.requestAds=function(){
        var ls=this._ls;
        setTimeout(function(){
          var mgr=new FakeAdsManager();
          var loaded=(ls[MgrEvType.ADS_MANAGER_LOADED]||[]);
          if(loaded.length){
            for(var i=0;i<loaded.length;i++){try{loaded[i]({getAdsManager:function(){return mgr;}});}catch(e){}}
          }else{
            var errs=ls[ErrEvType.AD_ERROR]||[];
            for(var j=0;j<errs.length;j++){try{errs[j]({getError:function(){return {getMessage:function(){return 'Ad blocked';}};}});}catch(e){}}
          }
        },0);
      };
    }
  };
})();
""".trimIndent().toByteArray(Charsets.UTF_8)

private class WebViewUiCallbacks(
    var onFindMatches: (Int, Int) -> Unit,
    var onFullscreenShow: (View, WebChromeClient.CustomViewCallback) -> Unit,
    var onFullscreenHide: () -> Unit,
    var onLoadFinished: () -> Unit,
    var onLongPressTarget: (BrowserLongPressTarget) -> Unit,
    var isDarkTheme: Boolean,
    @Volatile var currentMainUrl: String = "",
    @Volatile var lastLegacyInjectedUrl: String = ""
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
    onLoadFinished: () -> Unit,
    onLongPressTarget: (BrowserLongPressTarget) -> Unit
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    val tabId = tab.id
    val rendererGens by viewModel.rendererGeneration.collectAsStateWithLifecycle()
    val rendererGen = rendererGens[tabId] ?: 0

    val webView = remember(tabId, rendererGen) {
        viewModel.getOrCreateWebView(tab, context) { wrappedContext ->
                val callbacks = WebViewUiCallbacks(
                onFindMatches = onFindMatches,
                onFullscreenShow = onFullscreenShow,
                onFullscreenHide = onFullscreenHide,
                onLoadFinished = onLoadFinished,
                onLongPressTarget = onLongPressTarget,
                isDarkTheme = p.isDark,
                currentMainUrl = tab.url
            )

            WebView(wrappedContext).apply {
                tag = callbacks
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(
                    if (p.isDark) android.graphics.Color.parseColor("#0A0A0A")
                    else android.graphics.Color.WHITE
                )

                this.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    @Suppress("DEPRECATION")
                    databaseEnabled = !tab.incognito
                    mediaPlaybackRequiresUserGesture = false
                    allowFileAccess = false
                    allowContentAccess = true
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = true
                    loadWithOverviewMode = true
                    useWideViewPort = true
                    builtInZoomControls = true
                    displayZoomControls = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    userAgentString = if (tab.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
                    textZoom = settings.textSizePct
                    cacheMode = if (tab.incognito) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
                    @Suppress("DEPRECATION")
                    saveFormData = !tab.incognito
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                        WebSettingsCompat.setAlgorithmicDarkeningAllowed(this, settings.darkPages && p.isDark)
                    }
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, !tab.incognito)

                setOnLongClickListener { v ->
                    val wv = v as? WebView ?: return@setOnLongClickListener false
                    val hit = wv.hitTestResult
                    val cb = tag as? WebViewUiCallbacks ?: return@setOnLongClickListener false
                    when (hit.type) {
                        WebView.HitTestResult.SRC_ANCHOR_TYPE,
                        @Suppress("DEPRECATION") WebView.HitTestResult.ANCHOR_TYPE -> {
                            val link = hit.extra?.trim().orEmpty()
                            if (link.startsWith("http://", true) || link.startsWith("https://", true)) {
                                wv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                cb.onLongPressTarget(BrowserLongPressTarget(linkUrl = link))
                                true
                            } else {
                                false
                            }
                        }
                        WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                            val imgSrc = hit.extra?.trim()?.takeIf {
                                it.startsWith("http://", true) || it.startsWith("https://", true)
                            }
                            wv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            val handler = Handler(Looper.getMainLooper()) { msg ->
                                val bundle = msg.data
                                val href = bundle.getString("url")?.trim()?.takeIf {
                                    it.startsWith("http://", true) || it.startsWith("https://", true)
                                }
                                val src = bundle.getString("src")?.trim()?.takeIf {
                                    it.startsWith("http://", true) || it.startsWith("https://", true)
                                } ?: imgSrc
                                if (href != null || src != null) {
                                    cb.onLongPressTarget(BrowserLongPressTarget(linkUrl = href, imageUrl = src))
                                }
                                true
                            }
                            wv.requestFocusNodeHref(handler.obtainMessage())
                            true
                        }
                        WebView.HitTestResult.IMAGE_TYPE -> {
                            val img = hit.extra?.trim().orEmpty()
                            if (img.startsWith("http://", true) || img.startsWith("https://", true)) {
                                wv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                cb.onLongPressTarget(BrowserLongPressTarget(imageUrl = img))
                                true
                            } else {
                                false
                            }
                        }
                        else -> false
                    }
                }

                setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                    (tag as? WebViewUiCallbacks)?.onFindMatches?.invoke(activeMatchOrdinal, numberOfMatches)
                }

                fun latestTab(): BrowserTab =
                    viewModel.browserTabs.value.firstOrNull { it.id == tabId } ?: tab

                fun latestSettings(): UdmSettings = viewModel.settings.value

                val tapTargetState = object {
                    @Volatile var tapType: String = ""
                    @Volatile var href: String = ""
                    @Volatile var ts: Long = 0L
                }

                val navLoopGuard = object {
                    @Volatile var lastAutoLoadedUrl: String = ""
                    @Volatile var lastAutoLoadedTs: Long = 0L
                    @Volatile var lastEvaluatedMainUrl: String = ""
                    @Volatile var lastEvaluatedMainTs: Long = 0L
                    @Volatile var lastAllowedMainUrl: String = ""
                    @Volatile var lastAllowedBase: String = ""
                    @Volatile var lastAllowedTs: Long = 0L
                    val httpFallbackTried = java.util.Collections.synchronizedSet(hashSetOf<String>())
                }

                fun clearTapTarget() {
                    tapTargetState.tapType = ""
                    tapTargetState.href = ""
                    tapTargetState.ts = 0L
                }

                fun loadUrlOnce(targetView: WebView?, urlToLoad: String): Boolean {
                    val now = System.currentTimeMillis()
                    if (navLoopGuard.lastAutoLoadedUrl == urlToLoad && (now - navLoopGuard.lastAutoLoadedTs) < 2500L) {
                        return false
                    }
                    navLoopGuard.lastAutoLoadedUrl = urlToLoad
                    navLoopGuard.lastAutoLoadedTs = now
                    targetView?.loadUrl(urlToLoad)
                    return true
                }

                fun isSiteShieldExempt(pageUrl: String?, s: UdmSettings, t: BrowserTab): Boolean {
                    if (s.protectionMode == ProtectionMode.DISABLED || !s.adBlocking || t.disableAdblockOnSite) return true
                    val ph = viewModel.adBlockEngine.extractHost(pageUrl.orEmpty()) ?: return false
                    return s.allowedSites.any { allowed ->
                        val clean = allowed.lowercase().removePrefix("www.")
                        ph == clean || ph.endsWith(".$clean")
                    }
                }

                fun isAuthOrCheckoutUrl(url: String): Boolean =
                    viewModel.adBlockEngine.isCompatProtectedUrl(url)

                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onPageUrlChanged(newUrl: String) {
                            if (newUrl.startsWith("http://", true) || newUrl.startsWith("https://", true)) {
                                (tag as? WebViewUiCallbacks)?.currentMainUrl = newUrl
                                viewModel.mediaExtractor.onPageNavigated(tabId, newUrl)
                            }
                        }

                        @JavascriptInterface
                        fun onMediaDetected(url: String, mime: String, title: String, isNetworkHook: Boolean) {
                            onMediaDetectedFromFrameV2(url, mime, title, isNetworkHook, "", false, true)
                        }

                        @JavascriptInterface
                        fun onMediaDetectedFromFrame(
                            url: String,
                            mime: String,
                            title: String,
                            isNetworkHook: Boolean,
                            frameUrl: String,
                            isPlaying: Boolean
                        ) {
                            onMediaDetectedFromFrameV2(url, mime, title, isNetworkHook, frameUrl, isPlaying, frameUrl.isBlank())
                        }

                        @JavascriptInterface
                        fun onMediaDetectedFromFrameV2(
                            url: String,
                            mime: String,
                            title: String,
                            isNetworkHook: Boolean,
                            frameUrl: String,
                            isPlaying: Boolean,
                            isTopFrame: Boolean
                        ) {
                            val mediaUri = runCatching { Uri.parse(url) }.getOrNull() ?: return
                            val scheme = mediaUri.scheme?.lowercase()
                            if (scheme != "http" && scheme != "https") return
                            val mediaHost = mediaUri.host?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return

                            val t = latestTab()
                            val s = latestSettings()
                            val page = (tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
                            val pageHost = runCatching { Uri.parse(page).host?.lowercase()?.removePrefix("[")?.removeSuffix("]") }.getOrNull()
                            if (isPrivateOrLoopbackHost(mediaHost) && mediaHost != pageHost) return

                            val effectiveReferer = frameUrl.takeIf {
                                it.startsWith("http://", true) || it.startsWith("https://", true)
                            } ?: page
                            val cookie = runCatching {
                                CookieManager.getInstance().getCookie(url)
                                    ?: CookieManager.getInstance().getCookie(effectiveReferer)
                            }.getOrNull().orEmpty()
                            val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
                            val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
                                buildMap {
                                    if (effectiveReferer.isNotBlank()) put("Referer", effectiveReferer)
                                    if (cookie.isNotBlank()) put("Cookie", cookie)
                                    put("User-Agent", ua)
                                },
                                fallbackReferer = effectiveReferer
                            )
                            viewModel.mediaExtractor.onDomMediaDetected(
                                tabId = tabId,
                                url = url,
                                pageUrl = page,
                                mimeHint = mime,
                                titleHint = title,
                                headers = headers,
                                fromFetchOrXhr = isNetworkHook,
                                searchSources = s.searchSources,
                                subtitlesEnabled = s.subtitlesEnabled,
                                isPlaying = isPlaying,
                                isTopFrame = isTopFrame,
                                frameUrl = effectiveReferer,
                                preferredSubtitleLang = s.subtitlesLanguage
                            )
                        }

                        @JavascriptInterface
                        fun onActiveIframesChanged(iframeUrlsJoined: String) {
                            val t = latestTab()
                            val page = (tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
                            val urls = iframeUrlsJoined.split('\n').filter { it.isNotBlank() }
                            viewModel.mediaExtractor.onActiveIframesChanged(tabId, page, urls)
                        }

                        @JavascriptInterface
                        fun onFramePlaybackActive(frameUrl: String, title: String) {
                            val t = latestTab()
                            val page = (tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
                            viewModel.mediaExtractor.onFramePlaybackActive(tabId, page, frameUrl, title)
                        }

                        @JavascriptInterface
                        fun onDomMediaSnapshot(activeUrlsJoined: String, playingUrl: String, title: String) {
                            val t = latestTab()
                            val s = latestSettings()
                            val page = (tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
                            val cookie = runCatching { CookieManager.getInstance().getCookie(page) }.getOrNull().orEmpty()
                            val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
                            val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
                                buildMap {
                                    if (page.isNotBlank()) put("Referer", page)
                                    if (cookie.isNotBlank()) put("Cookie", cookie)
                                    put("User-Agent", ua)
                                },
                                fallbackReferer = page
                            )
                            val activeUrls = activeUrlsJoined.split('\n').filter { it.isNotBlank() }
                            viewModel.mediaExtractor.onDomMediaSnapshot(
                                tabId = tabId,
                                pageUrl = page,
                                activeUrls = activeUrls,
                                playingUrl = playingUrl,
                                titleHint = title,
                                headers = headers,
                                searchSources = s.searchSources,
                                subtitlesEnabled = s.subtitlesEnabled,
                                preferredSubtitleLang = s.subtitlesLanguage
                            )
                        }

                        @JavascriptInterface
                        fun onTapClassified(tapType: String, url: String) {
                            tapTargetState.tapType = tapType
                            tapTargetState.href = if ((tapType == "link" || tapType == "download") &&
                                (url.startsWith("http://", true) || url.startsWith("https://", true))
                            ) url else ""
                            tapTargetState.ts = System.currentTimeMillis()
                        }

                        @JavascriptInterface
                        fun onRealLinkTapped(url: String) {
                            onTapClassified("link", url)
                        }

                        @JavascriptInterface
                        fun onJsNavigationAttempt(url: String, method: String, hasGesture: Boolean) {
                            viewModel.redirectProtectionEngine.recordJsNavigationHint(
                                tabId = tabId,
                                url = url,
                                methodName = method,
                                hasGesture = hasGesture
                            )
                        }

                        @JavascriptInterface
                        fun onPopupAttempt(url: String, hasGesture: Boolean) {
                            post {
                                val t = latestTab()
                                val s = latestSettings()
                                val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
                                val searchUnwrapped = viewModel.adBlockEngine.unwrapSearchClickUrl(url)
                                val searchTarget = searchUnwrapped ?: url
                                val cleanUrl = if (s.adBlocking && !t.disableAdblockOnSite) {
                                    viewModel.adBlockEngine.stripTrackingParams(searchTarget, enabledLists)
                                } else {
                                    searchTarget
                                }
                                if (!cleanUrl.startsWith("http", true)) {
                                    viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                    return@post
                                }

                                if (viewModel.redirectProtectionEngine.isWithinBlockCooldown(tabId, cleanUrl)) {
                                    return@post
                                }
                                if (viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, cleanUrl)) {
                                    viewModel.addBrowserTab(cleanUrl, t.incognito)
                                    return@post
                                }

                                val isFromSearch = viewModel.adBlockEngine.isSearchEngineHost(t.url)
                                val siteExempt = isSiteShieldExempt(t.url, s, t)
                                val age = System.currentTimeMillis() - tapTargetState.ts
                                val isFreshTap = age in 0..1600L
                                val unwrapped = if (!siteExempt) {
                                    viewModel.adBlockEngine.unwrapRedirectTarget(cleanUrl, enabledLists)
                                } else null
                                val finalUrl = unwrapped ?: cleanUrl

                                val decision = viewModel.redirectProtectionEngine.evaluate(
                                    context = RedirectNavigationContext(
                                        tabId = tabId,
                                        sourceUrl = t.url,
                                        destinationUrl = finalUrl,
                                        isMainFrame = true,
                                        isNewWindow = true,
                                        hasUserGesture = hasGesture || isFromSearch || searchUnwrapped != null,
                                        isServerRedirect = false,
                                        initiationMethod = NavigationInitiation.JS_OPEN,
                                        intendedTargetUrl = if (isFreshTap) tapTargetState.href.takeIf { it.isNotBlank() } else null,
                                        tapType = if (isFreshTap) tapTargetState.tapType else "",
                                        inSearchGrace = isFromSearch || searchUnwrapped != null || viewModel.isWithinSearchGrace(tabId)
                                    ),
                                    redirectMode = s.redirectProtectionMode,
                                    adProtectionMode = s.protectionMode,
                                    adBlockingEnabled = s.adBlocking,
                                    siteDisabled = t.disableAdblockOnSite,
                                    allowedSites = s.allowedSites,
                                    allowedRedirectPairs = viewModel.mergedAllowedRedirectPairs(),
                                    blockedRedirectPairs = viewModel.mergedBlockedRedirectPairs(),
                                    allowedRedirectDomains = s.allowedRedirectDomains,
                                    blockedRedirectDomains = s.blockedRedirectDomains,
                                    popupPolicy = s.popupPolicy,
                                    enabledLists = enabledLists
                                )
                                when (decision.action) {
                                    RedirectAction.BLOCK -> {
                                        viewModel.redirectProtectionEngine.recordBlockedCooldown(tabId, decision.resolvedUrl)
                                        viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                    }
                                    RedirectAction.CONFIRM -> {
                                        viewModel.requestRedirectPermission(
                                            tabId = tabId,
                                            targetUrl = decision.resolvedUrl,
                                            isPopup = true,
                                            sourceUrl = t.url,
                                            reason = decision.reason,
                                            riskScore = decision.riskScore,
                                            category = decision.category,
                                            initiationMethod = NavigationInitiation.JS_OPEN
                                        )
                                    }
                                    RedirectAction.ALLOW -> {
                                        if (isFromSearch || searchUnwrapped != null) {
                                            viewModel.markSearchTransitionGrace(tabId)
                                        }
                                        viewModel.addBrowserTab(decision.resolvedUrl, t.incognito)
                                    }
                                }
                            }
                        }

                        @JavascriptInterface
                        fun isShieldActiveForUrl(url: String): Boolean {
                            val t = latestTab()
                            val s = latestSettings()
                            if (!s.adBlocking || s.protectionMode == ProtectionMode.DISABLED || t.disableAdblockOnSite) {
                                return false
                            }
                            val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
                            if (!enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) &&
                                !enabledLists.contains(AdBlockEngine.LIST_EASYLIST)
                            ) {
                                return false
                            }
                            val mainUrl = t.url
                            val targetUrl = url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: mainUrl
                            if (targetUrl.isNotBlank() && (
                                    isSiteShieldExempt(targetUrl, s, t) ||
                                        isAuthOrCheckoutUrl(targetUrl) ||
                                        viewModel.adBlockEngine.isSearchEngineHost(targetUrl)
                                    )
                            ) {
                                return false
                            }
                            if (mainUrl.isNotBlank() && isSiteShieldExempt(mainUrl, s, t)) {
                                return false
                            }
                            return true
                        }

                        @JavascriptInterface
                        fun isPrivacyActiveForUrl(url: String): Boolean {
                            val t = latestTab()
                            val s = latestSettings()
                            if (!s.adBlocking || s.protectionMode == ProtectionMode.DISABLED || t.disableAdblockOnSite) {
                                return false
                            }
                            val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
                            if (!enabledLists.contains(AdBlockEngine.LIST_EASYPRIVACY) &&
                                !enabledLists.contains(AdBlockEngine.LIST_UBLOCK_PRIVACY)
                            ) {
                                return false
                            }
                            val targetUrl = url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: t.url
                            return targetUrl.isBlank() || (
                                !isSiteShieldExempt(targetUrl, s, t) &&
                                    !isAuthOrCheckoutUrl(targetUrl) &&
                                    !viewModel.adBlockEngine.isSearchEngineHost(targetUrl)
                                )
                        }

                        @JavascriptInterface
                        fun isQuickFixesActiveForUrl(url: String): Boolean {
                            val t = latestTab()
                            val s = latestSettings()
                            if (!s.adBlocking || s.protectionMode == ProtectionMode.DISABLED || t.disableAdblockOnSite) {
                                return false
                            }
                            val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
                            if (!enabledLists.contains(AdBlockEngine.LIST_UBLOCK_QUICKFIXES)) {
                                return false
                            }
                            val targetUrl = url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: t.url
                            return targetUrl.isBlank() || (
                                !isSiteShieldExempt(targetUrl, s, t) &&
                                    !isAuthOrCheckoutUrl(targetUrl) &&
                                    !viewModel.adBlockEngine.isSearchEngineHost(targetUrl)
                                )
                        }

                        @JavascriptInterface
                        fun onElementHidden(tagName: String) {
                            post { viewModel.showToast("Hidden <${tagName.lowercase()}> element") }
                        }
                    },
                    "UDMBridge"
                )

                val hasDocStartScript = if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(this, AdBlockEngine.EARLY_SHIELD_JS, setOf("*"))
                        WebViewCompat.addDocumentStartJavaScript(this, BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS, setOf("*"))
                        WebViewCompat.addDocumentStartJavaScript(this, MediaExtractorEngine.MEDIA_SNIFFER_JS, setOf("*"))
                        val earlyPrivacyAndFixes = """
                            (function() {
                                try {
                                    var u = String((window.location && window.location.href) || '');
                                    if (window.UDMBridge && window.UDMBridge.isPrivacyActiveForUrl && window.UDMBridge.isPrivacyActiveForUrl(u)) {
                                        ${AdBlockEngine.PRIVACY_SHIELD_JS}
                                    }
                                    if (window.UDMBridge && window.UDMBridge.isQuickFixesActiveForUrl && window.UDMBridge.isQuickFixesActiveForUrl(u)) {
                                        ${AdBlockEngine.QUICK_FIXES_JS}
                                    }
                                } catch (e) {}
                            })();
                        """.trimIndent()
                        WebViewCompat.addDocumentStartJavaScript(this, earlyPrivacyAndFixes, setOf("*"))
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }

                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        val safeUrl = url ?: return
                        val cb = view?.tag as? WebViewUiCallbacks
                        cb?.currentMainUrl = safeUrl
                        cb?.lastLegacyInjectedUrl = ""
                        viewModel.mediaExtractor.onPageNavigated(tabId, safeUrl)
                        if (System.currentTimeMillis() - tapTargetState.ts > 1600L) {
                            clearTapTarget()
                        }
                        val t = latestTab()
                        val s = latestSettings()
                        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
                        if (viewModel.adBlockEngine.isSearchClickRedirect(safeUrl)) {
                            viewModel.markSearchTransitionGrace(tabId, 10_000L)
                        }
                        viewModel.updateTab(tabId) {
                            it.copy(
                                url = safeUrl,
                                subtitle = safeUrl,
                                isLoading = true,
                                canGoBack = view?.canGoBack() ?: false,
                                canGoForward = view?.canGoForward() ?: false
                            )
                        }
                        if (!hasDocStartScript) {
                            val skipRuntimeShield = isSiteShieldExempt(safeUrl, s, t) ||
                                isAuthOrCheckoutUrl(safeUrl) ||
                                viewModel.adBlockEngine.isSearchEngineHost(safeUrl)
                            if (!skipRuntimeShield) {
                                if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) ||
                                    enabledLists.contains(AdBlockEngine.LIST_EASYLIST)
                                ) {
                                    view?.evaluateJavascript(AdBlockEngine.EARLY_SHIELD_JS, null)
                                }
                                if (enabledLists.contains(AdBlockEngine.LIST_EASYPRIVACY) ||
                                    enabledLists.contains(AdBlockEngine.LIST_UBLOCK_PRIVACY)
                                ) {
                                    view?.evaluateJavascript(AdBlockEngine.PRIVACY_SHIELD_JS, null)
                                }
                                if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_QUICKFIXES)) {
                                    view?.evaluateJavascript(AdBlockEngine.QUICK_FIXES_JS, null)
                                }
                            }
                            view?.evaluateJavascript(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS, null)
                            view?.evaluateJavascript(MediaExtractorEngine.MEDIA_SNIFFER_JS, null)
                        }
                    }

                    override fun onPageCommitVisible(view: WebView?, url: String?) {
                        super.onPageCommitVisible(view, url)
                        val cb = view?.tag as? WebViewUiCallbacks
                        if (!url.isNullOrBlank()) {
                            cb?.currentMainUrl = url
                        }
                        val safeUrl = url ?: cb?.currentMainUrl ?: latestTab().url
                        val t = latestTab()
                        val s = latestSettings()
                        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
                        val skipRuntimeShield = isSiteShieldExempt(safeUrl, s, t) ||
                            isAuthOrCheckoutUrl(safeUrl) ||
                            viewModel.adBlockEngine.isSearchEngineHost(safeUrl)
                        if (!skipRuntimeShield && safeUrl.isNotBlank()) {
                            val pageHost = viewModel.adBlockEngine.extractHost(safeUrl)
                            if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) ||
                                enabledLists.contains(AdBlockEngine.LIST_EASYLIST)
                            ) {
                                if (!hasDocStartScript) {
                                    view?.evaluateJavascript(AdBlockEngine.EARLY_SHIELD_JS, null)
                                }
                                view?.evaluateJavascript(
                                    viewModel.adBlockEngine.buildCosmeticScript(pageHost, enabledLists, s.protectionMode),
                                    null
                                )
                            }
                        }
                        if (s.darkPages && (cb?.isDarkTheme == true) &&
                            !WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)
                        ) {
                            view.evaluateJavascript(AdBlockEngine.DARK_PAGE_CSS_JS, null)
                        }
                        if (!hasDocStartScript) {
                            view?.evaluateJavascript(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS, null)
                        }
                        view?.requestLayout()
                        view?.invalidate()
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val cb = view?.tag as? WebViewUiCallbacks
                        cb?.onLoadFinished?.invoke()
                        val safeUrl = url ?: return
                        cb?.currentMainUrl = safeUrl
                        viewModel.mediaExtractor.onPageNavigated(tabId, safeUrl)
                        val pageTitle = view?.title?.takeIf { it.isNotBlank() } ?: safeUrl
                        viewModel.mediaExtractor.onPageTitleUpdated(tabId, safeUrl, pageTitle)
                        val t = latestTab()
                        val s = latestSettings()
                        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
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
                        if (!viewModel.adBlockEngine.isSearchEngineHost(safeUrl) &&
                            !viewModel.adBlockEngine.isSearchClickRedirect(safeUrl)
                        ) {
                            viewModel.clearSearchTransitionGrace(tabId)
                        }

                        val skipRuntimeShield = isSiteShieldExempt(safeUrl, s, t) ||
                            isAuthOrCheckoutUrl(safeUrl) ||
                            viewModel.adBlockEngine.isSearchEngineHost(safeUrl)
                        if (!skipRuntimeShield) {
                            val pageHost = viewModel.adBlockEngine.extractHost(safeUrl)
                            if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) ||
                                enabledLists.contains(AdBlockEngine.LIST_EASYLIST)
                            ) {
                                view?.evaluateJavascript(
                                    viewModel.adBlockEngine.buildCosmeticScript(pageHost, enabledLists, s.protectionMode),
                                    null
                                )
                            }
                        }
                        if (s.darkPages && (cb?.isDarkTheme == true) &&
                            !WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)
                        ) {
                            view.evaluateJavascript(AdBlockEngine.DARK_PAGE_CSS_JS, null)
                        }
                        if (!hasDocStartScript && cb?.lastLegacyInjectedUrl != safeUrl) {
                            cb?.lastLegacyInjectedUrl = safeUrl
                            if (!skipRuntimeShield) {
                                if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_FILTERS) ||
                                    enabledLists.contains(AdBlockEngine.LIST_EASYLIST)
                                ) {
                                    view?.evaluateJavascript(AdBlockEngine.EARLY_SHIELD_JS, null)
                                }
                                if (enabledLists.contains(AdBlockEngine.LIST_EASYPRIVACY) ||
                                    enabledLists.contains(AdBlockEngine.LIST_UBLOCK_PRIVACY)
                                ) {
                                    view?.evaluateJavascript(AdBlockEngine.PRIVACY_SHIELD_JS, null)
                                }
                                if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_QUICKFIXES)) {
                                    view?.evaluateJavascript(AdBlockEngine.QUICK_FIXES_JS, null)
                                }
                            }
                            view?.evaluateJavascript(BrowserMediaHelpers.VIDEO_PLAYBACK_SHIELD_JS, null)
                            view?.evaluateJavascript(MediaExtractorEngine.MEDIA_SNIFFER_JS, null)
                        }
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val reqUrl = request?.url?.toString() ?: return null
                        val t = latestTab()
                        val s = latestSettings()
                        val liveMainUrl = (tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
                        val refererHeader = if (!request.isForMainFrame) {
                            request.requestHeaders?.entries?.firstOrNull {
                                it.key.equals("Referer", ignoreCase = true)
                            }?.value?.trim()?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                        } else null
                        val pageUrl = when {
                            request.isForMainFrame -> reqUrl
                            refererHeader != null -> refererHeader
                            else -> liveMainUrl
                        }
                        val pageHost = viewModel.adBlockEngine.extractHost(pageUrl)
                        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
                        val resType = AdBlockEngine.inferResourceType(reqUrl, request.requestHeaders, request.isForMainFrame)

                        if (!request.isForMainFrame) {
                            val verdict = viewModel.adBlockEngine.evaluateRequest(
                                requestUrl = reqUrl,
                                pageHost = pageHost,
                                adBlockingEnabled = s.adBlocking,
                                siteDisabled = t.disableAdblockOnSite,
                                allowedSites = s.allowedSites,
                                enabledLists = enabledLists,
                                isMainFrame = false,
                                resourceType = resType,
                                protectionMode = s.protectionMode
                            )
                            if (verdict != BlockVerdict.ALLOW) {
                                viewModel.recordShieldBlock(verdict)
                                val lowerReq = reqUrl.lowercase()
                                if (lowerReq.contains("imasdk.googleapis.com") || lowerReq.contains("ima3.js")) {
                                    return WebResourceResponse("application/javascript", "utf-8", ByteArrayInputStream(IMA_STUB_BYTES))
                                }
                                if (lowerReq.contains("/vast") || lowerReq.contains("/vmap") || lowerReq.contains("vast.xml") || lowerReq.contains("vmap.xml")) {
                                    return WebResourceResponse("application/xml", "utf-8", ByteArrayInputStream(EMPTY_VAST_BYTES))
                                }
                                val cleanPath = reqUrl.substringBefore('?').lowercase()
                                val acceptHeader = request.requestHeaders?.entries
                                    ?.firstOrNull { it.key.equals("Accept", true) }?.value?.lowercase().orEmpty()
                                return when {
                                    resType == ResourceType.SCRIPT || cleanPath.endsWith(".js") || cleanPath.endsWith(".mjs") ->
                                        WebResourceResponse("application/javascript", "utf-8", ByteArrayInputStream(EMPTY_JS_BYTES))
                                    resType == ResourceType.IMAGE || cleanPath.endsWith(".gif") || cleanPath.endsWith(".png") ||
                                        cleanPath.endsWith(".jpg") || cleanPath.endsWith(".jpeg") || cleanPath.endsWith(".webp") ->
                                        WebResourceResponse("image/gif", "utf-8", ByteArrayInputStream(BrowserMediaHelpers.TRANSPARENT_GIF_BYTES))
                                    resType == ResourceType.STYLESHEET || cleanPath.endsWith(".css") ->
                                        WebResourceResponse("text/css", "utf-8", ByteArrayInputStream(EMPTY_BYTES))
                                    resType == ResourceType.SUBDOCUMENT ->
                                        WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(EMPTY_HTML_BYTES))
                                    resType == ResourceType.XHR || cleanPath.endsWith(".json") || acceptHeader.contains("application/json") ->
                                        WebResourceResponse("application/json", "utf-8", ByteArrayInputStream(EMPTY_JSON_BYTES))
                                    else ->
                                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(EMPTY_BYTES))
                                }
                            }
                        }

                        if (isMediaOrStreamUrlForCookies(reqUrl)) {
                            val reqReferer = request.requestHeaders?.entries
                                ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
                                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                            val effectiveRef = reqReferer ?: pageUrl
                            val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
                                buildMap {
                                    request.requestHeaders?.forEach { (k, v) -> put(k, v) }
                                    val cookie = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull()
                                    if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                                },
                                fallbackReferer = effectiveRef
                            )
                            viewModel.mediaExtractor.inspectNetworkRequest(
                                tabId = tabId,
                                url = reqUrl,
                                pageUrl = pageUrl,
                                headers = headers,
                                searchSources = s.searchSources,
                                subtitlesEnabled = s.subtitlesEnabled,
                                frameUrl = reqReferer.orEmpty(),
                                preferredSubtitleLang = s.subtitlesLanguage
                            )
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onLoadResource(view: WebView?, url: String?) {
                        super.onLoadResource(view, url)
                        val resUrl = url ?: return
                        if (!resUrl.startsWith("http://", true) && !resUrl.startsWith("https://", true)) return
                        if (!isMediaOrStreamUrlForCookies(resUrl)) return
                        val t = latestTab()
                        val s = latestSettings()
                        val liveMainUrl = (view?.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
                        val cookie = runCatching { CookieManager.getInstance().getCookie(resUrl) }.getOrNull()
                        val ua = if (t.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
                        val headers = BrowserMediaHelpers.sanitizeAndEnrichMediaHeaders(
                            buildMap {
                                if (liveMainUrl.isNotBlank()) put("Referer", liveMainUrl)
                                if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                                put("User-Agent", ua)
                            },
                            fallbackReferer = liveMainUrl
                        )
                        viewModel.mediaExtractor.inspectNetworkRequest(
                            tabId = tabId,
                            url = resUrl,
                            pageUrl = liveMainUrl,
                            headers = headers,
                            searchSources = s.searchSources,
                            subtitlesEnabled = s.subtitlesEnabled,
                            preferredSubtitleLang = s.subtitlesLanguage
                        )
                    }

                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                        super.doUpdateVisitedHistory(view, url, isReload)
                        val newUrl = url ?: return
                        if (isReload || (!newUrl.startsWith("http://", true) && !newUrl.startsWith("https://", true))) return
                        val now = System.currentTimeMillis()
                        if (navLoopGuard.lastEvaluatedMainUrl == newUrl && (now - navLoopGuard.lastEvaluatedMainTs) < 3000L) {
                            return
                        }
                        val t = latestTab()
                        val s = latestSettings()
                        val prevUrl = (view?.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: t.url
                        if (newUrl != prevUrl) {
                            val title = view?.title?.takeIf { it.isNotBlank() } ?: newUrl
                            viewModel.recordHistoryIfEnabled(t, title, newUrl)
                        }
                        val srcHost = viewModel.adBlockEngine.extractHost(prevUrl)
                        val dstHost = viewModel.adBlockEngine.extractHost(newUrl)
                        val dstBase = dstHost?.let(viewModel.adBlockEngine::extractBaseDomain).orEmpty()
                        val alreadyAllowed = (navLoopGuard.lastAllowedMainUrl == newUrl ||
                            (dstBase.isNotBlank() && navLoopGuard.lastAllowedBase == dstBase)) &&
                            (now - navLoopGuard.lastAllowedTs) < 12_000L
                        val isCrossDomainChange = srcHost != null && dstHost != null &&
                            viewModel.adBlockEngine.extractBaseDomain(srcHost) != dstBase
                        if (isCrossDomainChange &&
                            !alreadyAllowed &&
                            !viewModel.isWithinSearchGrace(tabId) &&
                            !viewModel.isWithinUserHistoryNav(tabId) &&
                            !viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, newUrl)
                        ) {
                            val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
                            val decision = viewModel.redirectProtectionEngine.evaluate(
                                context = RedirectNavigationContext(
                                    tabId = tabId,
                                    sourceUrl = prevUrl,
                                    destinationUrl = newUrl,
                                    isMainFrame = true,
                                    isNewWindow = false,
                                    hasUserGesture = false,
                                    isServerRedirect = false,
                                    initiationMethod = viewModel.redirectProtectionEngine.consumeRecentJsInitiation(tabId, newUrl)
                                        ?: NavigationInitiation.JS_LOCATION,
                                    inSearchGrace = viewModel.isWithinSearchGrace(tabId)
                                ),
                                redirectMode = s.redirectProtectionMode,
                                adProtectionMode = s.protectionMode,
                                adBlockingEnabled = s.adBlocking,
                                siteDisabled = t.disableAdblockOnSite,
                                allowedSites = s.allowedSites,
                                allowedRedirectPairs = viewModel.mergedAllowedRedirectPairs(),
                                blockedRedirectPairs = viewModel.mergedBlockedRedirectPairs(),
                                allowedRedirectDomains = s.allowedRedirectDomains,
                                blockedRedirectDomains = s.blockedRedirectDomains,
                                popupPolicy = s.popupPolicy,
                                enabledLists = enabledLists
                            )
                            if (decision.action == RedirectAction.BLOCK) {
                                viewModel.redirectProtectionEngine.recordBlockedCooldown(tabId, decision.resolvedUrl)
                                viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                if (view?.canGoBack() == true) {
                                    viewModel.markUserInitiatedHistoryNav(tabId)
                                    view.goBack()
                                }
                                return
                            } else if (decision.action == RedirectAction.CONFIRM) {
                                if (view?.canGoBack() == true) {
                                    viewModel.markUserInitiatedHistoryNav(tabId)
                                    view.goBack()
                                }
                                viewModel.requestRedirectPermission(
                                    tabId = tabId,
                                    targetUrl = decision.resolvedUrl,
                                    isPopup = false,
                                    sourceUrl = prevUrl,
                                    reason = decision.reason,
                                    riskScore = decision.riskScore,
                                    category = decision.category,
                                    initiationMethod = NavigationInitiation.JS_LOCATION
                                )
                                return
                            }
                        }
                        (view?.tag as? WebViewUiCallbacks)?.currentMainUrl = newUrl
                        viewModel.mediaExtractor.onPageNavigated(tabId, newUrl)
                        viewModel.updateTab(tabId) {
                            it.copy(
                                url = newUrl,
                                subtitle = newUrl,
                                canGoBack = view?.canGoBack() ?: it.canGoBack,
                                canGoForward = view?.canGoForward() ?: it.canGoForward
                            )
                        }
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val targetUrl = request?.url?.toString() ?: return false
                        val lowerTarget = targetUrl.lowercase()
                        if (lowerTarget.startsWith("javascript:")) return true
                        if (lowerTarget.startsWith("about:")) {
                            return request.isForMainFrame
                        }
                        if (lowerTarget.startsWith("blob:") || lowerTarget.startsWith("data:")) {
                            return false
                        }
                        val t = latestTab()
                        val s = latestSettings()
                        if (!targetUrl.startsWith("http://", true) && !targetUrl.startsWith("https://", true)) {
                            val inSearchOrGesture = request.hasGesture() ||
                                viewModel.isWithinSearchGrace(tabId) ||
                                viewModel.adBlockEngine.isSearchEngineHost(t.url)
                            if (!inSearchOrGesture) return true
                            if (lowerTarget.startsWith("intent://")) {
                                val parsed = runCatching { Intent.parseUri(targetUrl, Intent.URI_INTENT_SCHEME) }.getOrNull()
                                if (parsed != null) {
                                    parsed.addCategory(Intent.CATEGORY_BROWSABLE)
                                    parsed.component = null
                                    parsed.selector = null
                                    val resolved = context.packageManager.resolveActivity(parsed, 0)
                                    if (resolved != null) {
                                        runCatching { context.startActivity(parsed) }
                                        return true
                                    }
                                    val fallback = parsed.getStringExtra("browser_fallback_url")
                                    if (!fallback.isNullOrBlank() &&
                                        (fallback.startsWith("http://", true) || fallback.startsWith("https://", true))
                                    ) {
                                        view?.post { loadUrlOnce(view, fallback) }
                                    }
                                }
                                return true
                            }
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                            }
                            return true
                        }
                        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)

                        // Monitor sub-frame navigations as well while preserving CAPTCHA/payment/OAuth embeds
                        if (!request.isForMainFrame) {
                            val subVerdict = viewModel.adBlockEngine.evaluateRequest(
                                requestUrl = targetUrl,
                                pageHost = viewModel.adBlockEngine.extractHost(t.url),
                                adBlockingEnabled = s.adBlocking,
                                siteDisabled = t.disableAdblockOnSite,
                                allowedSites = s.allowedSites,
                                enabledLists = enabledLists,
                                isMainFrame = false,
                                resourceType = ResourceType.SUBDOCUMENT,
                                protectionMode = s.protectionMode
                            )
                            if (subVerdict != BlockVerdict.ALLOW) {
                                viewModel.recordShieldBlock(subVerdict)
                                return true
                            }
                            return false
                        }

                        val nowMs = System.currentTimeMillis()
                        navLoopGuard.lastEvaluatedMainUrl = targetUrl
                        navLoopGuard.lastEvaluatedMainTs = nowMs

                        if (viewModel.redirectProtectionEngine.isWithinBlockCooldown(tabId, targetUrl)) {
                            clearTapTarget()
                            return true
                        }

                        val isFromSearchPage = viewModel.adBlockEngine.isSearchEngineHost(t.url)
                        val searchUnwrapped = viewModel.adBlockEngine.unwrapSearchClickUrl(targetUrl)
                        if (searchUnwrapped != null) {
                            clearTapTarget()
                            viewModel.markSearchTransitionGrace(tabId, 10_000L)
                            val cleanedSearchTarget = if (s.adBlocking && !t.disableAdblockOnSite) {
                                viewModel.adBlockEngine.stripTrackingParams(searchUnwrapped, enabledLists)
                            } else {
                                searchUnwrapped
                            }
                            val decision = viewModel.redirectProtectionEngine.evaluate(
                                context = RedirectNavigationContext(
                                    tabId = tabId,
                                    sourceUrl = t.url,
                                    destinationUrl = cleanedSearchTarget,
                                    isMainFrame = true,
                                    isNewWindow = false,
                                    hasUserGesture = true,
                                    isServerRedirect = request.isRedirect,
                                    initiationMethod = NavigationInitiation.LINK_CLICK,
                                    intendedTargetUrl = cleanedSearchTarget,
                                    tapType = "link",
                                    inSearchGrace = true,
                                    timestampMs = nowMs
                                ),
                                redirectMode = s.redirectProtectionMode,
                                adProtectionMode = s.protectionMode,
                                adBlockingEnabled = s.adBlocking,
                                siteDisabled = t.disableAdblockOnSite,
                                allowedSites = s.allowedSites,
                                allowedRedirectPairs = viewModel.mergedAllowedRedirectPairs(),
                                blockedRedirectPairs = viewModel.mergedBlockedRedirectPairs(),
                                allowedRedirectDomains = s.allowedRedirectDomains,
                                blockedRedirectDomains = s.blockedRedirectDomains,
                                popupPolicy = s.popupPolicy,
                                enabledLists = enabledLists
                            )
                            when (decision.action) {
                                RedirectAction.BLOCK -> {
                                    viewModel.redirectProtectionEngine.recordBlockedCooldown(tabId, decision.resolvedUrl)
                                    viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                }
                                RedirectAction.CONFIRM -> {
                                    viewModel.requestRedirectPermission(
                                        tabId = tabId,
                                        targetUrl = decision.resolvedUrl,
                                        isPopup = false,
                                        sourceUrl = t.url,
                                        reason = decision.reason,
                                        riskScore = decision.riskScore,
                                        category = decision.category,
                                        initiationMethod = NavigationInitiation.LINK_CLICK
                                    )
                                }
                                RedirectAction.ALLOW -> {
                                    viewModel.redirectProtectionEngine.issueOneTimeApproval(tabId, decision.resolvedUrl)
                                    navLoopGuard.lastEvaluatedMainUrl = decision.resolvedUrl
                                    navLoopGuard.lastEvaluatedMainTs = nowMs
                                    navLoopGuard.lastAllowedMainUrl = decision.resolvedUrl
                                    navLoopGuard.lastAllowedBase = viewModel.adBlockEngine.extractHost(decision.resolvedUrl)
                                        ?.let(viewModel.adBlockEngine::extractBaseDomain).orEmpty()
                                    navLoopGuard.lastAllowedTs = nowMs
                                    view?.post { loadUrlOnce(view, decision.resolvedUrl) }
                                }
                            }
                            return true
                        }

                        val cleanedUrl = if (s.adBlocking && !t.disableAdblockOnSite) {
                            viewModel.adBlockEngine.stripTrackingParams(targetUrl, enabledLists)
                        } else {
                            targetUrl
                        }

                        if (viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, targetUrl, request.isRedirect, nowMs) ||
                            viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, cleanedUrl, request.isRedirect, nowMs)
                        ) {
                            clearTapTarget()
                            navLoopGuard.lastAllowedMainUrl = cleanedUrl
                            navLoopGuard.lastAllowedBase = viewModel.adBlockEngine.extractHost(cleanedUrl)
                                ?.let(viewModel.adBlockEngine::extractBaseDomain).orEmpty()
                            navLoopGuard.lastAllowedTs = nowMs
                            if (cleanedUrl != targetUrl && cleanedUrl != t.url) {
                                viewModel.redirectProtectionEngine.issueOneTimeApproval(tabId, cleanedUrl, nowMs)
                                navLoopGuard.lastEvaluatedMainUrl = cleanedUrl
                                navLoopGuard.lastEvaluatedMainTs = nowMs
                                view?.post { loadUrlOnce(view, cleanedUrl) }
                                return true
                            }
                            return false
                        }

                        val tapType = tapTargetState.tapType
                        val tappedHref = tapTargetState.href
                        val tapAgeMs = nowMs - tapTargetState.ts
                        val isFreshTap = tapAgeMs in 0..1600L
                        val cleanTappedHref = if (isFreshTap && tappedHref.isNotBlank() && s.adBlocking && !t.disableAdblockOnSite) {
                            viewModel.adBlockEngine.stripTrackingParams(tappedHref, enabledLists)
                        } else if (isFreshTap) {
                            tappedHref
                        } else ""

                        val siteExempt = isSiteShieldExempt(t.url, s, t)
                        val unwrappedTarget = if (!siteExempt) {
                            viewModel.adBlockEngine.unwrapRedirectTarget(cleanedUrl, enabledLists)
                        } else null
                        val finalCandidateUrl = unwrappedTarget ?: cleanedUrl

                        val isPaidAdClick = finalCandidateUrl.lowercase().contains("/aclk?")
                        if (isFromSearchPage && !isPaidAdClick) {
                            viewModel.markSearchTransitionGrace(tabId, 10_000L)
                        }
                        val inSearchGrace = viewModel.isWithinSearchGrace(tabId)

                        val jsHint = viewModel.redirectProtectionEngine.consumeRecentJsInitiation(tabId, finalCandidateUrl, nowMs)
                        val initiation = when {
                            jsHint != null -> jsHint
                            request.isRedirect -> NavigationInitiation.HTTP_REDIRECT
                            isFreshTap && tapType == "download" -> NavigationInitiation.DOWNLOAD_BUTTON
                            isFreshTap && tapType == "link" -> NavigationInitiation.LINK_CLICK
                            else -> NavigationInitiation.UNKNOWN
                        }
                        clearTapTarget()

                        val decision = viewModel.redirectProtectionEngine.evaluate(
                            context = RedirectNavigationContext(
                                tabId = tabId,
                                sourceUrl = t.url,
                                destinationUrl = finalCandidateUrl,
                                isMainFrame = true,
                                isNewWindow = false,
                                hasUserGesture = request.hasGesture() || isFromSearchPage || inSearchGrace,
                                isServerRedirect = request.isRedirect,
                                initiationMethod = initiation,
                                intendedTargetUrl = cleanTappedHref.takeIf { it.isNotBlank() },
                                tapType = if (isFreshTap) tapType else "",
                                inSearchGrace = inSearchGrace,
                                timestampMs = nowMs
                            ),
                            redirectMode = s.redirectProtectionMode,
                            adProtectionMode = s.protectionMode,
                            adBlockingEnabled = s.adBlocking,
                            siteDisabled = t.disableAdblockOnSite,
                            allowedSites = s.allowedSites,
                            allowedRedirectPairs = viewModel.mergedAllowedRedirectPairs(),
                            blockedRedirectPairs = viewModel.mergedBlockedRedirectPairs(),
                            allowedRedirectDomains = s.allowedRedirectDomains,
                            blockedRedirectDomains = s.blockedRedirectDomains,
                            popupPolicy = s.popupPolicy,
                            enabledLists = enabledLists
                        )

                        return when (decision.action) {
                            RedirectAction.BLOCK -> {
                                viewModel.redirectProtectionEngine.recordBlockedCooldown(tabId, decision.resolvedUrl)
                                viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                true
                            }
                            RedirectAction.CONFIRM -> {
                                viewModel.requestRedirectPermission(
                                    tabId = tabId,
                                    targetUrl = decision.resolvedUrl,
                                    isPopup = false,
                                    sourceUrl = t.url,
                                    reason = decision.reason,
                                    riskScore = decision.riskScore,
                                    category = decision.category,
                                    initiationMethod = initiation
                                )
                                true
                            }
                            RedirectAction.ALLOW -> {
                                navLoopGuard.lastAllowedMainUrl = decision.resolvedUrl
                                navLoopGuard.lastAllowedBase = viewModel.adBlockEngine.extractHost(decision.resolvedUrl)
                                    ?.let(viewModel.adBlockEngine::extractBaseDomain).orEmpty()
                                navLoopGuard.lastAllowedTs = nowMs
                                if (!siteExempt && unwrappedTarget != null && unwrappedTarget != t.url) {
                                    viewModel.redirectProtectionEngine.issueOneTimeApproval(tabId, decision.resolvedUrl, nowMs)
                                    navLoopGuard.lastEvaluatedMainUrl = decision.resolvedUrl
                                    navLoopGuard.lastEvaluatedMainTs = nowMs
                                    viewModel.recordShieldBlock(BlockVerdict.BLOCK_TRACKER)
                                    view?.post { loadUrlOnce(view, decision.resolvedUrl) }
                                    true
                                } else if (decision.resolvedUrl != targetUrl && decision.resolvedUrl != t.url) {
                                    viewModel.redirectProtectionEngine.issueOneTimeApproval(tabId, decision.resolvedUrl, nowMs)
                                    navLoopGuard.lastEvaluatedMainUrl = decision.resolvedUrl
                                    navLoopGuard.lastEvaluatedMainTs = nowMs
                                    view?.post { loadUrlOnce(view, decision.resolvedUrl) }
                                    true
                                } else {
                                    false
                                }
                            }
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame != true) return
                        val failingUrl = request.url?.toString().orEmpty()
                        val s = latestSettings()
                        val code = error?.errorCode
                        if (s.tryHttpsFirst &&
                            failingUrl.startsWith("https://", ignoreCase = true) &&
                            (code == ERROR_CONNECT || code == ERROR_FAILED_SSL_HANDSHAKE || code == ERROR_TIMEOUT) &&
                            navLoopGuard.httpFallbackTried.add(failingUrl)
                        ) {
                            val httpUrl = "http://" + failingUrl.removePrefix("https://")
                            view?.post { view.loadUrl(httpUrl) }
                            return
                        }
                        (tag as? WebViewUiCallbacks)?.onLoadFinished?.invoke()
                        viewModel.updateTab(tabId) {
                            it.copy(isLoading = false, loadProgress = 100)
                        }
                    }

                    override fun onReceivedSslError(
                        view: WebView?,
                        handler: SslErrorHandler?,
                        error: SslError?
                    ) {
                        handler?.cancel()
                        val errUrl = error?.url.orEmpty()
                        val currentMain = (view?.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() } ?: latestTab().url
                        val isMainFrameSsl = errUrl.isBlank() ||
                            errUrl.equals(currentMain, ignoreCase = true) ||
                            viewModel.adBlockEngine.extractHost(errUrl)?.equals(
                                viewModel.adBlockEngine.extractHost(currentMain),
                                ignoreCase = true
                            ) == true
                        if (!isMainFrameSsl) return
                        (tag as? WebViewUiCallbacks)?.onLoadFinished?.invoke()
                        viewModel.updateTab(tabId) {
                            it.copy(isLoading = false, loadProgress = 100)
                        }
                    }

                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        viewModel.onWebViewRendererCrashed(tabId)
                        return true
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
                            val t = latestTab()
                            viewModel.updateTab(tabId) { it.copy(title = title) }
                            val mainUrl = (view?.tag as? WebViewUiCallbacks)?.currentMainUrl?.takeIf { it.isNotBlank() }
                                ?: t.url
                            if (mainUrl.isNotBlank()) {
                                viewModel.mediaExtractor.onPageTitleUpdated(tabId, mainUrl, title)
                                viewModel.updateHistoryTitleIfEnabled(t, mainUrl, title)
                            }
                        }
                    }

                    override fun onPermissionRequest(request: PermissionRequest?) {
                        if (request == null) return
                        val protectedMedia = request.resources?.filter {
                            it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                        }.orEmpty()
                        if (protectedMedia.isNotEmpty()) {
                            request.grant(protectedMedia.toTypedArray())
                        } else {
                            request.deny()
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
                        val enabledLists = viewModel.adBlockEngine.enabledSet(s.filterLists)
                        val hit = view?.hitTestResult
                        val nativeAnchorUrl = if (hit?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
                            hit.extra?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                        } else null

                        fun handleResolvedPopupTarget(target: String) {
                            val searchUnwrapped = viewModel.adBlockEngine.unwrapSearchClickUrl(target)
                            val baseTarget = searchUnwrapped ?: target
                            val cleanTarget = if (s.adBlocking && !t.disableAdblockOnSite) {
                                viewModel.adBlockEngine.stripTrackingParams(baseTarget, enabledLists)
                            } else {
                                baseTarget
                            }
                            if (viewModel.redirectProtectionEngine.isWithinBlockCooldown(tabId, cleanTarget)) {
                                return
                            }
                            if (viewModel.redirectProtectionEngine.consumeOneTimeApproval(tabId, cleanTarget)) {
                                viewModel.addBrowserTab(cleanTarget, t.incognito)
                                return
                            }

                            val isFromSearch = viewModel.adBlockEngine.isSearchEngineHost(t.url)
                            val siteExempt = isSiteShieldExempt(t.url, s, t)
                            val age = System.currentTimeMillis() - tapTargetState.ts
                            val isFreshTap = age in 0..1600L

                            val unwrapped = if (!siteExempt) {
                                viewModel.adBlockEngine.unwrapRedirectTarget(cleanTarget, enabledLists)
                            } else null
                            val resolvedTarget = unwrapped ?: cleanTarget

                            val decision = viewModel.redirectProtectionEngine.evaluate(
                                context = RedirectNavigationContext(
                                    tabId = tabId,
                                    sourceUrl = t.url,
                                    destinationUrl = resolvedTarget,
                                    isMainFrame = true,
                                    isNewWindow = true,
                                    hasUserGesture = isUserGesture || isFromSearch || searchUnwrapped != null,
                                    isServerRedirect = false,
                                    initiationMethod = NavigationInitiation.JS_OPEN,
                                    intendedTargetUrl = if (isFreshTap) tapTargetState.href.takeIf { it.isNotBlank() } else null,
                                    tapType = if (isFreshTap) tapTargetState.tapType else "",
                                    inSearchGrace = isFromSearch || searchUnwrapped != null || viewModel.isWithinSearchGrace(tabId)
                                ),
                                redirectMode = s.redirectProtectionMode,
                                adProtectionMode = s.protectionMode,
                                adBlockingEnabled = s.adBlocking,
                                siteDisabled = t.disableAdblockOnSite,
                                allowedSites = s.allowedSites,
                                allowedRedirectPairs = viewModel.mergedAllowedRedirectPairs(),
                                blockedRedirectPairs = viewModel.mergedBlockedRedirectPairs(),
                                allowedRedirectDomains = s.allowedRedirectDomains,
                                blockedRedirectDomains = s.blockedRedirectDomains,
                                popupPolicy = s.popupPolicy,
                                enabledLists = enabledLists
                            )
                            when (decision.action) {
                                RedirectAction.BLOCK -> {
                                    viewModel.redirectProtectionEngine.recordBlockedCooldown(tabId, decision.resolvedUrl)
                                    viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                                }
                                RedirectAction.CONFIRM -> {
                                    viewModel.requestRedirectPermission(
                                        tabId = tabId,
                                        targetUrl = decision.resolvedUrl,
                                        isPopup = true,
                                        sourceUrl = t.url,
                                        reason = decision.reason,
                                        riskScore = decision.riskScore,
                                        category = decision.category,
                                        initiationMethod = NavigationInitiation.JS_OPEN
                                    )
                                }
                                RedirectAction.ALLOW -> {
                                    if (isFromSearch || searchUnwrapped != null) {
                                        viewModel.markSearchTransitionGrace(tabId, 10_000L)
                                    }
                                    viewModel.addBrowserTab(decision.resolvedUrl, t.incognito)
                                }
                            }
                        }

                        if (nativeAnchorUrl != null) {
                            handleResolvedPopupTarget(nativeAnchorUrl)
                            return true
                        }

                        val transport = resultMsg?.obj as? WebView.WebViewTransport
                        val age = System.currentTimeMillis() - tapTargetState.ts
                        val isFromSearch = viewModel.adBlockEngine.isSearchEngineHost(t.url)
                        val knownPassiveTap = !isUserGesture && !isFromSearch &&
                            age in 0..1600L && tapTargetState.tapType == "passive" && !isSiteShieldExempt(t.url, s, t)
                        val allowTransportProbe = isSiteShieldExempt(t.url, s, t) || isFromSearch || (
                            !knownPassiveTap &&
                                (isUserGesture || (s.protectionMode != ProtectionMode.STRICT && s.popupPolicy != PopupPolicy.ALWAYS_BLOCK))
                            )
                        if (transport != null && allowTransportProbe) {
                            val probeWebView = WebView(wrappedContext).apply {
                                setWillNotDraw(true)
                                setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                                this.settings.javaScriptEnabled = isFromSearch || isUserGesture
                                this.settings.javaScriptCanOpenWindowsAutomatically = false
                                this.settings.domStorageEnabled = false
                                this.settings.loadsImagesAutomatically = false
                            }
                            var handled = false
                            val probeHandler = Handler(Looper.getMainLooper())
                            fun disposeProbe(pv: WebView?) {
                                if (pv == null) return
                                probeHandler.post {
                                    runCatching {
                                        pv.onPause()
                                        pv.stopLoading()
                                        pv.loadUrl("about:blank")
                                    }
                                    probeHandler.postDelayed({
                                        runCatching {
                                            (pv.parent as? ViewGroup)?.removeView(pv)
                                            pv.destroy()
                                        }
                                    }, 180L)
                                }
                            }
                            probeWebView.webViewClient = object : WebViewClient() {
                                private fun consume(pv: WebView?, target: String?) {
                                    if (handled) return
                                    if (target.isNullOrBlank() || target == "about:blank" ||
                                        (!target.startsWith("http://", true) && !target.startsWith("https://", true))
                                    ) return
                                    handled = true
                                    handleResolvedPopupTarget(target)
                                    disposeProbe(pv)
                                }

                                override fun shouldInterceptRequest(
                                    pv: WebView?,
                                    req: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val reqUrl = req?.url?.toString().orEmpty()
                                    if (req?.isForMainFrame == true &&
                                        (reqUrl.startsWith("http://", true) || reqUrl.startsWith("https://", true))
                                    ) {
                                        pv?.post { consume(pv, reqUrl) }
                                        return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                    }
                                    return if (reqUrl.startsWith("http://", true) || reqUrl.startsWith("https://", true)) {
                                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                    } else null
                                }

                                override fun shouldOverrideUrlLoading(
                                    pv: WebView?,
                                    req: WebResourceRequest?
                                ): Boolean {
                                    consume(pv, req?.url?.toString())
                                    return true
                                }

                                override fun onPageStarted(
                                    pv: WebView?,
                                    url: String?,
                                    favicon: Bitmap?
                                ) {
                                    consume(pv, url)
                                }

                                override fun onReceivedSslError(
                                    pv: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?
                                ) {
                                    handler?.cancel()
                                    handled = true
                                    disposeProbe(pv)
                                }

                                override fun onRenderProcessGone(
                                    pv: WebView?,
                                    detail: RenderProcessGoneDetail?
                                ): Boolean {
                                    handled = true
                                    disposeProbe(pv)
                                    return true
                                }
                            }
                            probeHandler.postDelayed({
                                if (!handled) {
                                    handled = true
                                    disposeProbe(probeWebView)
                                }
                            }, 4000L)
                            transport.webView = probeWebView
                            resultMsg.sendToTarget()
                            return true
                        }

                        viewModel.recordShieldBlock(BlockVerdict.BLOCK_POPUP)
                        return true
                    }

                    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                        if (view != null && callback != null) {
                            (tag as? WebViewUiCallbacks)?.onFullscreenShow?.invoke(view, callback)
                        }
                    }

                    override fun onHideCustomView() {
                        (tag as? WebViewUiCallbacks)?.onFullscreenHide?.invoke()
                    }

                    override fun getDefaultVideoPoster(): Bitmap? {
                        return BrowserMediaHelpers.defaultVideoPosterBitmap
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

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(tabId, webView, lifecycleOwner) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            runCatching {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    if (viewModel.activeBrowserTabId.value == tabId &&
                        viewModel.activeMainTab.value == MainNavTab.BROWSER
                    ) {
                        runCatching {
                            webView.onResume()
                            webView.resumeTimers()
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    runCatching { webView.onPause() }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { webView.onPause() }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                runCatching {
                    webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
                }
            }
            viewModel.releaseWebViewContext(tabId)
        }
    }

    // Keep callbacks & display preferences up to date across tab switches without reloading
    LaunchedEffect(webView, tab.url, settings.textSizePct, settings.darkPages, tab.desktopSite, tab.incognito, p.isDark, onFindMatches, onFullscreenShow, onFullscreenHide, onLoadFinished, onLongPressTarget) {
        (webView.tag as? WebViewUiCallbacks)?.let { cb ->
            cb.onFindMatches = onFindMatches
            cb.onFullscreenShow = onFullscreenShow
            cb.onFullscreenHide = onFullscreenHide
            cb.onLoadFinished = onLoadFinished
            cb.onLongPressTarget = onLongPressTarget
            cb.isDarkTheme = p.isDark
            if (tab.url.isNotBlank()) {
                cb.currentMainUrl = tab.url
            }
        }
        webView.setBackgroundColor(
            if (p.isDark) android.graphics.Color.parseColor("#0A0A0A")
            else android.graphics.Color.WHITE
        )
        webView.settings.textZoom = settings.textSizePct
        webView.settings.userAgentString = if (tab.desktopSite) BrowserMediaHelpers.DESKTOP_UA else BrowserMediaHelpers.getMobileUserAgent(context)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, !tab.incognito)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, settings.darkPages && p.isDark)
        }
    }

    fun resumeIfVisibleAndActive() {
        val isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val isActiveTab = viewModel.activeBrowserTabId.value == tabId &&
            viewModel.activeMainTab.value == MainNavTab.BROWSER
        if (isResumed && isActiveTab) {
            runCatching {
                webView.onResume()
                webView.resumeTimers()
            }
        }
    }

    AndroidView(
        factory = { hostCtx ->
            FrameLayout(hostCtx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                (webView.parent as? ViewGroup)?.removeView(webView)
                addView(
                    webView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                webView.visibility = View.VISIBLE
                resumeIfVisibleAndActive()
                if (tab.url.isNotBlank() && !viewModel.hasLoadedInitialUrl(tabId)) {
                    viewModel.markInitialUrlLoaded(tabId)
                    post {
                        resumeIfVisibleAndActive()
                        webView.loadUrl(tab.url)
                    }
                }
            }
        },
        update = { container ->
            val reattached = webView.parent !== container
            if (reattached) {
                (webView.parent as? ViewGroup)?.removeView(webView)
                container.removeAllViews()
                container.addView(
                    webView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                webView.visibility = View.VISIBLE
                resumeIfVisibleAndActive()
            }
            if (tab.url.isNotBlank() && !viewModel.hasLoadedInitialUrl(tabId)) {
                viewModel.markInitialUrlLoaded(tabId)
                container.post {
                    resumeIfVisibleAndActive()
                    webView.loadUrl(tab.url)
                }
            }
        },
        onRelease = { container ->
            runCatching { webView.onPause() }
            container.removeAllViews()
        },
        modifier = Modifier.fillMaxSize()
    )
}

private fun isPrivateOrLoopbackHost(host: String): Boolean {
    val clean = host.trim().lowercase().removePrefix("[").removeSuffix("]")
    if (clean == "localhost" || clean == "0.0.0.0" || clean == "::1" ||
        clean.startsWith("fe80:") || clean.startsWith("fc") || clean.startsWith("fd") ||
        clean.endsWith(".local")
    ) {
        return true
    }
    val octets = clean.split('.')
    if (octets.size == 4) {
        val a = octets[0].toIntOrNull() ?: return false
        val b = octets[1].toIntOrNull() ?: return false
        if (a == 127 || a == 10 || a == 0) return true
        if (a == 169 && b == 254) return true
        if (a == 192 && b == 168) return true
        if (a == 172 && b in 16..31) return true
    }
    return false
}
