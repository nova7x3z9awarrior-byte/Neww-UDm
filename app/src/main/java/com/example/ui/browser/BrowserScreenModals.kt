package com.example.ui.browser

import android.content.Intent
import android.webkit.CookieManager
import android.webkit.URLUtil
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.example.browser.BrowserProtectionPolicy
import com.example.browser.DetectedMediaItem
import com.example.browser.EffectiveSiteProtection
import com.example.browser.ProtectionStatsSnapshot
import com.example.data.local.BookmarkEntity
import com.example.data.local.BookmarkFolderEntity
import com.example.data.local.HistoryEntity
import com.example.data.local.SavedCredentialEntity
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.SiteProtectionConfig
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel
import com.example.ui.transfers.copyToClipboard

@Composable
internal fun BrowserScreenModals(
    activeTab: BrowserTab,
    hasPage: Boolean,
    settings: UdmSettings,
    viewModel: UdmViewModel,
    detectedMedia: List<DetectedMediaItem>,
    bookmarks: List<BookmarkEntity>,
    bookmarkFolders: List<BookmarkFolderEntity>,
    history: List<HistoryEntity>,
    credentials: List<SavedCredentialEntity>,
    effectiveSite: EffectiveSiteProtection,
    protectionStats: ProtectionStatsSnapshot,
    tempAllowRemainingSec: Long,
    refreshTargetDownloadId: String?,
    isRefreshInProgress: Boolean = false,
    longPressTarget: BrowserLongPressTarget?,
    onDismissLongPress: () -> Unit,
    showFilesDialog: Boolean,
    filesDialogCategoryOverride: String?,
    onDismissFilesDialog: () -> Unit,
    showHistoryDialog: Boolean,
    onDismissHistoryDialog: () -> Unit,
    selectedHistoryMenuEntry: HistoryEntity?,
    onSelectHistoryMenuEntry: (HistoryEntity?) -> Unit,
    showPasswordDialog: Boolean,
    onDismissPasswordDialog: () -> Unit,
    showSiteShieldSheet: Boolean,
    onDismissSiteShieldSheet: () -> Unit,
    showBookmarkManager: Boolean,
    onDismissBookmarkManager: () -> Unit
) {
    val context = LocalContext.current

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
            onDismiss = onDismissLongPress,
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

    if (showFilesDialog) {
        DetectedFilesDialog(
            detectedItems = detectedMedia,
            settings = settings,
            isRefreshLinkMode = refreshTargetDownloadId != null,
            isRefreshInProgress = isRefreshInProgress,
            currentPageUrl = activeTab.url,
            initialCategoryOverride = filesDialogCategoryOverride,
            onDismiss = onDismissFilesDialog,
            onDownload = { media ->
                val isRefreshing = viewModel.refreshTargetDownloadId.value != null || refreshTargetDownloadId != null
                if (isRefreshing && viewModel.refreshInProgress.value) {
                    return@DetectedFilesDialog
                }
                onDismissFilesDialog()
                if (isRefreshing) {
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

    if (showHistoryDialog) {
        BrowserHistoryDialog(
            history = history,
            viewModel = viewModel,
            onDismiss = onDismissHistoryDialog,
            onLongPressEntry = onSelectHistoryMenuEntry
        )
    }

    selectedHistoryMenuEntry?.let { entry ->
        BrowserHistoryItemMenuDialog(
            entry = entry,
            activeTabIncognito = activeTab.incognito,
            viewModel = viewModel,
            onDismiss = { onSelectHistoryMenuEntry(null) },
            onCloseHistoryModal = onDismissHistoryDialog
        )
    }

    if (showPasswordDialog) {
        BrowserPasswordManagerDialog(
            activeTabUrl = activeTab.url,
            credentials = credentials,
            viewModel = viewModel,
            onDismiss = onDismissPasswordDialog
        )
    }

    if (showSiteShieldSheet) {
        val siteHost = BrowserProtectionPolicy.normalizeHost(activeTab.url)
        BrowserSiteProtectionSheet(
            tabId = activeTab.id,
            host = siteHost,
            globalMode = settings.protectionMode,
            effective = effectiveSite,
            statsSnapshot = protectionStats,
            tempAllowRemainingSec = tempAllowRemainingSec,
            globalAdBlockingEnabled = settings.adBlocking,
            globalPopupBlockingEnabled = settings.protectionMode != ProtectionMode.DISABLED &&
                settings.blockPopups && settings.popupPolicy != PopupPolicy.ALWAYS_ALLOW,
            globalRedirectBlockingEnabled = settings.redirectProtectionMode != RedirectProtectionMode.DISABLED,
            onGrantTempAllow = { viewModel.grantTemporaryAllow(activeTab.id, activeTab.url) },
            onRevokeTempAllow = { viewModel.revokeTemporaryAllow(activeTab.id) },
            onUpdateSiteConfig = { ad, tracker, cosmetic, popup, redirect, cookies ->
                viewModel.updateSiteProtectionConfig(siteHost) { cur: SiteProtectionConfig ->
                    cur.copy(
                        adBlocking = ad ?: cur.adBlocking,
                        trackerBlocking = tracker ?: cur.trackerBlocking,
                        cosmeticFiltering = cosmetic ?: cur.cosmeticFiltering,
                        popupBlocking = popup ?: cur.popupBlocking,
                        redirectBlocking = redirect ?: cur.redirectBlocking,
                        thirdPartyCookies = cookies ?: cur.thirdPartyCookies
                    )
                }
            },
            onResetSiteDefaults = { viewModel.resetSiteProtection(siteHost, activeTab.id) },
            onReloadPage = { viewModel.getWebView(activeTab.id)?.reload() },
            onDismiss = onDismissSiteShieldSheet
        )
    }

    if (showBookmarkManager) {
        BrowserBookmarkManagerDialog(
            bookmarks = bookmarks,
            folders = bookmarkFolders,
            activePageTitle = if (hasPage) activeTab.title else "",
            activePageUrl = if (hasPage) activeTab.url else "",
            onOpenUrl = { url -> viewModel.openUrlInActiveOrNewTab(url) },
            onSaveBookmark = { id, title, url, folderId ->
                viewModel.saveOrUpdateBookmark(id, title, url, folderId)
            },
            onDeleteBookmark = { id -> viewModel.deleteBookmark(id) },
            onCreateFolder = { name -> viewModel.createBookmarkFolder(name) },
            onRenameFolder = { id, name -> viewModel.renameBookmarkFolder(id, name) },
            onDeleteFolder = { id -> viewModel.deleteBookmarkFolder(id) },
            onDismiss = onDismissBookmarkManager
        )
    }
}
