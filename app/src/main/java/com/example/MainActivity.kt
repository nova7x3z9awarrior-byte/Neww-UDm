package com.example

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.UdmViewModel
import com.example.ui.browser.BrowserScreen
import com.example.ui.components.MainNavTab
import com.example.ui.components.RedirectAlertBottomSheet
import com.example.ui.components.UdmBottomNav
import com.example.ui.settings.SettingsScreen
import com.example.ui.theme.LocalUdmPalette
import com.example.ui.theme.UdmTheme
import com.example.ui.transfers.DownloadFileDialog
import com.example.ui.transfers.TransfersScreen

class MainActivity : ComponentActivity() {

    private val viewModel: UdmViewModel by viewModels()
    private var lastClipboardUrl: String = ""
    private var enteredBackground: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            UdmTheme(themeMode = settings.themeMode, accentPreset = settings.accentPreset) {
                UdmRootApp(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.onHostResumed()
    }

    override fun onPause() {
        viewModel.onHostPaused()
        super.onPause()
    }

    override fun onStop() {
        enteredBackground = true
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && enteredBackground) {
            enteredBackground = false
            if (viewModel.settings.value.clipboardWatch) {
                checkClipboardForDownloadLink()
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: return
            val urlRegex = Regex("https?://\\S+")
            val url = urlRegex.find(shared)?.value ?: return
            viewModel.selectMainTab(MainNavTab.BROWSER)
            viewModel.openUrlInActiveOrNewTab(url, newTab = true)
        }
    }

    private fun checkClipboardForDownloadLink() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = cm.primaryClip ?: return
        if (clip.itemCount <= 0) return
        val text = clip.getItemAt(0).text?.toString()?.trim() ?: return
        if ((text.startsWith("http://", true) || text.startsWith("https://", true)) && text != lastClipboardUrl) {
            val lower = text.lowercase().substringBefore('?')
            val downloadableExts = listOf(
                ".mp4", ".m3u8", ".mpd", ".mkv", ".webm", ".mov", ".avi",
                ".zip", ".rar", ".7z", ".apk", ".mp3", ".m4a", ".pdf"
            )
            if (downloadableExts.any { lower.endsWith(it) }) {
                lastClipboardUrl = text
                viewModel.openDownloadPrompt(text)
            }
        }
    }
}

@Composable
private fun UdmRootApp(viewModel: UdmViewModel) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val activeMainTab by viewModel.activeMainTab.collectAsStateWithLifecycle()
    val settingsPage by viewModel.settingsPage.collectAsStateWithLifecycle()
    val transfers by viewModel.transfers.collectAsStateWithLifecycle()
    val transferFilter by viewModel.transferFilter.collectAsStateWithLifecycle()
    val transferSearchOpen by viewModel.transferSearchOpen.collectAsStateWithLifecycle()
    val transferSearchQuery by viewModel.transferSearchQuery.collectAsStateWithLifecycle()
    val transferSortNewest by viewModel.transferSortNewest.collectAsStateWithLifecycle()

    val browserTabs by viewModel.browserTabs.collectAsStateWithLifecycle()
    val activeBrowserTabId by viewModel.activeBrowserTabId.collectAsStateWithLifecycle()
    val incognitoMode by viewModel.incognitoMode.collectAsStateWithLifecycle()
    val bookmarks by viewModel.bookmarks.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val credentials by viewModel.savedCredentials.collectAsStateWithLifecycle()
    val detectedMediaMap by viewModel.detectedMediaByTab.collectAsStateWithLifecycle()
    val shields by viewModel.shieldsStats.collectAsStateWithLifecycle()
    val pendingRedirect by viewModel.pendingRedirect.collectAsStateWithLifecycle()
    val refreshTargetDownloadId by viewModel.refreshTargetDownloadId.collectAsStateWithLifecycle()
    val pendingDownloadPrompt by viewModel.pendingDownloadPrompt.collectAsStateWithLifecycle()
    val recentFolders by viewModel.recentFolders.collectAsStateWithLifecycle()
    val toastMessage by viewModel.toastMessage.collectAsStateWithLifecycle()

    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            settings.notificationsEnabled &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val activeTab = remember(browserTabs, activeBrowserTabId) {
        browserTabs.firstOrNull { it.id == activeBrowserTabId } ?: browserTabs.first()
    }
    val tabDetectedMedia = detectedMediaMap[activeTab.id].orEmpty()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.outer),
        contentAlignment = Alignment.TopCenter
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxSize()
                .background(p.canvas)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
            ) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (activeMainTab) {
                        MainNavTab.TRANSFERS -> TransfersScreen(
                            viewModel = viewModel,
                            transfers = transfers,
                            settings = settings,
                            filter = transferFilter,
                            searchOpen = transferSearchOpen,
                            searchQuery = transferSearchQuery,
                            sortNewest = transferSortNewest
                        )
                        MainNavTab.BROWSER -> BrowserScreen(
                            viewModel = viewModel,
                            tabs = browserTabs,
                            activeTab = activeTab,
                            incognitoMode = incognitoMode,
                            settings = settings,
                            bookmarks = bookmarks,
                            history = history,
                            credentials = credentials,
                            detectedMedia = tabDetectedMedia,
                            shields = shields,
                            refreshTargetDownloadId = refreshTargetDownloadId
                        )
                        MainNavTab.SETTINGS -> SettingsScreen(
                            viewModel = viewModel,
                            settings = settings,
                            settingsPage = settingsPage,
                            transfers = transfers,
                            history = history
                        )
                    }

                    // Redirect / Pop-up Confirmation Sheet (AMOLED Black + Lime)
                    val redirectReq = pendingRedirect
                    if (activeMainTab == MainNavTab.BROWSER && redirectReq != null) {
                        RedirectAlertBottomSheet(
                            targetDomain = redirectReq.targetDomain,
                            targetUrl = redirectReq.targetUrl,
                            sourceDomain = redirectReq.sourceDomain,
                            reason = redirectReq.reason,
                            isPopup = redirectReq.isPopup,
                            onAlwaysAllow = { viewModel.allowRedirectAlways() },
                            onAllowOnce = { viewModel.allowRedirectOnce() },
                            onBlock = { viewModel.blockPendingRedirect() }
                        )
                    }

                    // Floating '+' Action Button (Transfers tab only)
                    if (activeMainTab == MainNavTab.TRANSFERS) {
                        FloatingActionButton(
                            onClick = { viewModel.openEmptyDownloadPrompt() },
                            containerColor = p.accent,
                            contentColor = p.accentFg,
                            shape = RoundedCornerShape(16.dp),
                            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 8.dp),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 20.dp, bottom = 16.dp)
                                .size(52.dp)
                                .testTag("fab_add_download")
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = "Add download")
                        }
                    }

                    // Bottom floating toast pill overlay
                    androidx.compose.animation.AnimatedVisibility(
                        visible = !toastMessage.isNullOrBlank(),
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 20.dp, vertical = 14.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = p.surface2,
                            shadowElevation = 6.dp,
                            modifier = Modifier.border(1.dp, p.borderStrong, RoundedCornerShape(999.dp))
                        ) {
                            Text(
                                text = toastMessage.orEmpty(),
                                color = p.textPrimary,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
                            )
                        }
                    }
                }

                // Fixed Solid Bottom Footer (Transfers, Browser, Settings)
                UdmBottomNav(
                    activeTab = activeMainTab,
                    onSelectTab = { viewModel.selectMainTab(it) }
                )
            }

            // OneDM Pre-Download Confirmation Modal ("Download file!")
            pendingDownloadPrompt?.let { prompt ->
                var isMetered by remember(prompt.url) {
                    mutableStateOf(viewModel.downloadEngine.isCurrentlyOnMeteredNetwork())
                }
                DisposableEffect(context, prompt.url) {
                    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                            isMetered = !networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                        }
                        override fun onLost(network: Network) {
                            isMetered = viewModel.downloadEngine.isCurrentlyOnMeteredNetwork()
                        }
                    }
                    runCatching { cm?.registerDefaultNetworkCallback(cb) }
                    onDispose {
                        runCatching { cm?.unregisterNetworkCallback(cb) }
                    }
                }
                DownloadFileDialog(
                    prompt = prompt,
                    settings = settings,
                    recentFolders = recentFolders,
                    isMeteredNetwork = isMetered,
                    onProbeUrl = { u, host, port ->
                        viewModel.probePromptUrl(u, prompt.headers, host, port)
                    },
                    onCopyToast = { msg -> viewModel.showToast(msg) },
                    onDismiss = { viewModel.dismissDownloadPrompt() },
                    onConfirm = { opts -> viewModel.confirmDownloadPrompt(opts) }
                )
            }
        }
    }
}
