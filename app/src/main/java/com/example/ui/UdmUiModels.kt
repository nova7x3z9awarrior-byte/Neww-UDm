package com.example.ui

import com.example.browser.BrowserPageError
import com.example.browser.NavigationInitiation
import com.example.browser.RedirectCategory

enum class TransferFilter(val label: String) {
    ALL("All"),
    DOWNLOADING("Downloading"),
    PAUSED("Paused"),
    FINISHED("Finished")
}

enum class SettingsPage {
    MAIN,
    APPEARANCE,
    BROWSER,
    BROWSER_GENERAL,
    BROWSER_POPUPS,
    BROWSER_FILTER_LISTS,
    BROWSER_REDIRECT_RULES,
    BROWSER_MORE
}

data class BrowserTab(
    val id: String,
    val title: String = "New Tab",
    val subtitle: String = "Start Page",
    val url: String = "",
    val incognito: Boolean = false,
    val desktopSite: Boolean = false,
    val disableAdblockOnSite: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isLoading: Boolean = false,
    val loadProgress: Int = 0,
    val scrollY: Int = 0,
    val pageError: BrowserPageError? = null,
    val slowLoading: Boolean = false,
    val antiAdblockMessage: String? = null,
    val initialReferer: String = ""
)

data class ShieldsStats(
    val adsBlocked: Int = 0,
    val popupsBlocked: Int = 0,
    val trackersBlocked: Int = 0,
    val redirectsBlocked: Int = 0
) {
    val totalBlocked: Int get() = adsBlocked + popupsBlocked + trackersBlocked + redirectsBlocked
}

data class PendingRedirectRequest(
    val tabId: String,
    val sourceUrl: String,
    val sourceDomain: String,
    val targetUrl: String,
    val targetDomain: String,
    val isPopup: Boolean,
    val reason: String = "Suspicious external redirect detected",
    val riskScore: Int = 50,
    val category: RedirectCategory = RedirectCategory.SUSPICIOUS_REDIRECT,
    val initiationMethod: NavigationInitiation = NavigationInitiation.UNKNOWN
)

data class PendingDownloadPrompt(
    val url: String,
    val fileName: String,
    val pageUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val isHls: Boolean = false,
    val knownSizeBytes: Long = -1L,
    val resumeSupported: Boolean? = null,
    val responseHeaders: Map<String, String> = emptyMap(),
    val isProbing: Boolean = false
)

data class RefreshMismatchPrompt(
    val downloadId: String,
    val targetFileName: String,
    val reason: String,
    val existingBytes: Long,
    val newTotalBytes: Long,
    val mediaUrl: String,
    val headers: Map<String, String>,
    val pageUrl: String,
    val isHls: Boolean? = null,
    val isDash: Boolean? = null,
    val suggestedFileName: String? = null
)

