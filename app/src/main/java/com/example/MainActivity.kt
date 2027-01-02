package com.example

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.preferences.PostQueueAction
import com.example.ui.UdmViewModel
import kotlinx.coroutines.delay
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
        com.maglev.engine.util.UndoWindow.refreshFromSystem(this)
        handleIncomingIntent(intent)

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            var showSplash by rememberSaveable { mutableStateOf(true) }
            LaunchedEffect(Unit) {
                delay(850L)
                showSplash = false
            }
            UdmTheme(themeMode = settings.themeMode, accentPreset = settings.accentPreset) {
                Box(modifier = Modifier.fillMaxSize()) {
                    UdmRootApp(viewModel = viewModel)
                    AnimatedVisibility(
                        visible = showSplash,
                        enter = fadeIn(animationSpec = tween(0)),
                        exit = fadeOut(animationSpec = tween(280))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(colorResource(id = R.color.udm_brand_orange))
                                .testTag("udm_splash_screen"),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.ic_launcher_logo),
                                contentDescription = stringResource(id = R.string.app_name),
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.size(144.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        com.maglev.engine.util.UndoWindow.refreshFromSystem(this)
        val recovered = com.maglev.engine.RestartPrefs.checkAppOpenRecovery(
            this,
            com.example.download.DownloadForegroundService.isRunning
        )
        if (recovered) {
            (application as? UdmApplication)?.downloadEngine?.resumeAllPaused()
            viewModel.showToast(com.maglev.engine.RestartPrefs.STOPPED_NOTICE)
        }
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
            val rawUrl = SHARE_URL_REGEX.find(shared)?.value ?: return
            val url = rawUrl.trimEnd('.', ',', ';', ':', ')', ']', '}', '"', '\'', '>', '!')
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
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
            val lower = text.lowercase().substringBefore('?').substringBefore('#')
            val dot = lower.lastIndexOf('.')
            if (dot != -1 && lower.substring(dot) in DOWNLOADABLE_CLIPBOARD_EXTS) {
                lastClipboardUrl = text
                viewModel.openDownloadPrompt(text)
            }
        }
    }

    companion object {
        private val SHARE_URL_REGEX = Regex("https?://\\S+")
        private val DOWNLOADABLE_CLIPBOARD_EXTS = hashSetOf(
            ".mp4", ".m4v", ".m3u8", ".mpd", ".mkv", ".webm", ".mov", ".avi",
            ".flv", ".3gp", ".mpeg", ".mpg", ".ts",
            ".zip", ".rar", ".7z", ".tar", ".gz",
            ".apk", ".mp3", ".m4a", ".pdf", ".doc", ".docx", ".epub"
        )
    }
}

@Composable
private fun UdmRootApp(viewModel: UdmViewModel) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val activeMainTab by viewModel.activeMainTab.collectAsStateWithLifecycle()
    val settingsPage by viewModel.settingsPage.collectAsStateWithLifecycle()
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
    val refreshMismatchPrompt by viewModel.refreshMismatchPrompt.collectAsStateWithLifecycle()
    val pendingDownloadPrompt by viewModel.pendingDownloadPrompt.collectAsStateWithLifecycle()
    val duplicateConflict by viewModel.duplicateFileConflict.collectAsStateWithLifecycle()
    val recentFolders by viewModel.recentFolders.collectAsStateWithLifecycle()
    val toastMessage by viewModel.toastMessage.collectAsStateWithLifecycle()
    val isFullscreenVideo by viewModel.isFullscreenVideo.collectAsStateWithLifecycle()
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val hideFooter = isFullscreenVideo || (isLandscape && activeMainTab == MainNavTab.BROWSER)
    val view = LocalView.current

    DisposableEffect(isFullscreenVideo, view) {
        val window = (context as? ComponentActivity)?.window
        val controller = window?.let { WindowInsetsControllerCompat(it, view) }
        if (isFullscreenVideo) {
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (isFullscreenVideo) {
                controller?.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            settings.notificationsEnabled &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.postQueueEvents.collect { event ->
            when (event.action) {
                PostQueueAction.NONE -> Unit
                PostQueueAction.NOTIFY_ONLY -> {
                    viewModel.showToast("Queue finished (${event.completedInCycle} completed)")
                }
                PostQueueAction.VIBRATE_AND_SOUND -> {
                    viewModel.showToast("Queue finished (${event.completedInCycle} completed)")
                    runCatching {
                        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                        RingtoneManager.getRingtone(context, uri)?.play()
                    }
                    runCatching {
                        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
                        } else {
                            @Suppress("DEPRECATION")
                            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            vibrator?.vibrate(VibrationEffect.createOneShot(250L, VibrationEffect.DEFAULT_AMPLITUDE))
                        } else {
                            @Suppress("DEPRECATION")
                            vibrator?.vibrate(250L)
                        }
                    }
                }
                PostQueueAction.CLOSE_APP_WHEN_DONE -> {
                    viewModel.showToast("Queue finished — closing UDM...")
                    delay(1200L)
                    (context as? ComponentActivity)?.finishAndRemoveTask()
                }
            }
        }
    }

    val activeTab = remember(browserTabs, activeBrowserTabId) {
        browserTabs.firstOrNull { it.id == activeBrowserTabId }
            ?: browserTabs.firstOrNull()
            ?: com.example.ui.BrowserTab(id = "tab_fallback")
    }
    val tabDetectedMedia = detectedMediaMap[activeTab.id].orEmpty()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.outer),
        contentAlignment = Alignment.TopCenter
    ) {
        Box(
            modifier = (if (isFullscreenVideo) Modifier else Modifier.widthIn(max = 840.dp))
                .fillMaxSize()
                .background(if (isFullscreenVideo) androidx.compose.ui.graphics.Color.Black else p.canvas)
        ) {
            Column(
                modifier = if (isFullscreenVideo) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.statusBars)
                }
            ) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (activeMainTab) {
                        MainNavTab.TRANSFERS -> {
                            val transfers by viewModel.transfers.collectAsStateWithLifecycle()
                            TransfersScreen(
                                viewModel = viewModel,
                                transfers = transfers,
                                settings = settings,
                                filter = transferFilter,
                                searchOpen = transferSearchOpen,
                                searchQuery = transferSearchQuery,
                                sortNewest = transferSortNewest
                            )
                        }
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
                        MainNavTab.SETTINGS -> {
                            val transfers by viewModel.transfers.collectAsStateWithLifecycle()
                            SettingsScreen(
                                viewModel = viewModel,
                                settings = settings,
                                settingsPage = settingsPage,
                                transfers = transfers,
                                history = history
                            )
                        }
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

                // Fixed Solid Bottom Footer (hidden during fullscreen video or landscape browser)
                if (!hideFooter) {
                    UdmBottomNav(
                        activeTab = activeMainTab,
                        onSelectTab = { viewModel.selectMainTab(it) }
                    )
                }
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

            if (refreshTargetDownloadId == null) {
                duplicateConflict?.let { conflict ->
                    com.example.ui.transfers.DuplicateFileDialog(
                        conflict = conflict,
                        onKeepBoth = { viewModel.resolveDuplicateKeepBoth() },
                        onRename = { newName -> viewModel.resolveDuplicateRename(newName) },
                        onOverwrite = { viewModel.resolveDuplicateOverwrite() },
                        onDismiss = { viewModel.dismissDuplicateConflict() }
                    )
                }
            }

            refreshMismatchPrompt?.let { mismatch ->
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { viewModel.dismissRefreshMismatchPrompt() },
                    containerColor = p.surface2,
                    titleContentColor = p.textPrimary,
                    textContentColor = p.textSecondary,
                    title = {
                        Text(
                            text = "Refreshed link mismatch",
                            fontSize = 16.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                        )
                    },
                    text = {
                        val sizeLine = buildString {
                            if (mismatch.existingBytes > 0L) {
                                append("Saved: ${com.example.ui.transfers.formatBytes(mismatch.existingBytes)}")
                            }
                            if (mismatch.newTotalBytes > 0L) {
                                if (isNotEmpty()) append(" • ")
                                append("New size: ${com.example.ui.transfers.formatBytes(mismatch.newTotalBytes)}")
                            }
                        }
                        Column {
                            Text(text = mismatch.reason, fontSize = 13.sp, color = p.textSecondary)
                            if (sizeLine.isNotBlank()) {
                                Text(
                                    text = sizeLine,
                                    fontSize = 12.sp,
                                    color = p.textPrimary,
                                    modifier = Modifier.padding(top = 8.dp)
                                )
                            }
                            Text(
                                text = "Keep existing partial data or safely restart this same download entry from scratch.",
                                fontSize = 12.sp,
                                color = p.textSecondary,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { viewModel.confirmRefreshMismatchRestart() }
                        ) {
                            Text("Restart safely", color = p.accent, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { viewModel.dismissRefreshMismatchPrompt() }
                        ) {
                            Text("Cancel", color = p.textPrimary)
                        }
                    }
                )
            }
        }
    }
}
