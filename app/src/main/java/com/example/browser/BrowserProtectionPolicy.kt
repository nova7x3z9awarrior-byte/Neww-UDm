package com.example.browser

import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import com.example.data.preferences.SiteProtectionConfig
import com.example.data.preferences.UdmSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.URI

enum class ShieldBlockCategory {
    AD,
    TRACKER,
    POPUP,
    REDIRECT
}

data class ProtectionCategoryCounts(
    val ads: Int = 0,
    val trackers: Int = 0,
    val popups: Int = 0,
    val redirects: Int = 0
) {
    val total: Int get() = ads + trackers + popups + redirects

    fun increment(category: ShieldBlockCategory): ProtectionCategoryCounts = when (category) {
        ShieldBlockCategory.AD -> copy(ads = ads + 1)
        ShieldBlockCategory.TRACKER -> copy(trackers = trackers + 1)
        ShieldBlockCategory.POPUP -> copy(popups = popups + 1)
        ShieldBlockCategory.REDIRECT -> copy(redirects = redirects + 1)
    }
}

data class ProtectionStatsSnapshot(
    val global: ProtectionCategoryCounts = ProtectionCategoryCounts(),
    val byTab: Map<String, ProtectionCategoryCounts> = emptyMap(),
    val bySite: Map<String, ProtectionCategoryCounts> = emptyMap()
)

data class TempAllowGrant(
    val host: String,
    val grantedAtMs: Long,
    val expiresAtMs: Long,
    val tabId: String? = null
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs >= expiresAtMs
}

data class EffectiveSiteProtection(
    val host: String,
    val adBlocking: Boolean,
    val trackerBlocking: Boolean,
    val cosmeticFiltering: Boolean,
    val popupBlocking: Boolean,
    val redirectBlocking: Boolean,
    val thirdPartyCookies: Boolean,
    val isTemporarilyAllowed: Boolean = false,
    val tempAllowRemainingSec: Long = 0L,
    val hasCustomSiteRule: Boolean = false
) {
    val allProtectionsDisabled: Boolean
        get() = !adBlocking && !trackerBlocking && !cosmeticFiltering && !popupBlocking && !redirectBlocking
}

sealed class BrowserPageError {
    abstract val url: String
    abstract val title: String
    abstract val description: String
    abstract val errorCode: Int

    data class NoInternet(
        override val url: String,
        override val errorCode: Int = -2
    ) : BrowserPageError() {
        override val title: String = "No Internet Connection"
        override val description: String = "Check your Wi-Fi or mobile data connection and try loading the page again."
    }

    data class DnsFailure(
        override val url: String,
        override val errorCode: Int = -2
    ) : BrowserPageError() {
        override val title: String = "Site Not Found"
        override val description: String = "The server IP address could not be found. Check the web address for typos or try again."
    }

    data class ConnectionFailed(
        override val url: String,
        override val errorCode: Int = -6,
        val detail: String = ""
    ) : BrowserPageError() {
        override val title: String = "Connection Unavailable"
        override val description: String = detail.ifBlank { "The site refused or dropped the connection before responding." }
    }

    data class Timeout(
        override val url: String,
        override val errorCode: Int = -8
    ) : BrowserPageError() {
        override val title: String = "Connection Timed Out"
        override val description: String = "The server took too long to respond. The site may be overloaded or offline."
    }

    data class InvalidUrl(
        override val url: String,
        override val errorCode: Int = -10
    ) : BrowserPageError() {
        override val title: String = "Unsupported or Invalid URL"
        override val description: String = "This web address cannot be opened in the browser."
    }

    data class SslCertificateError(
        override val url: String,
        val primaryError: Int,
        val reason: String,
        val issuedTo: String = "",
        val issuedBy: String = "",
        val validUntil: String = "",
        override val errorCode: Int = primaryError
    ) : BrowserPageError() {
        override val title: String = "Your Connection Is Not Private"
        override val description: String = reason
    }

    data class RendererCrash(
        override val url: String,
        val didCrash: Boolean = true,
        override val errorCode: Int = -1
    ) : BrowserPageError() {
        override val title: String = "Page Process Stopped"
        override val description: String = "This tab ran out of memory or stopped responding. Your other tabs were kept safe."
    }
}

object BrowserProtectionPolicy {

    private val AD_FILTER_LIST_IDS = setOf(
        AdBlockEngine.LIST_EASYLIST,
        AdBlockEngine.LIST_UBLOCK_FILTERS,
        AdBlockEngine.LIST_ADGUARD_MOBILE,
        AdBlockEngine.LIST_PETER_LOWE,
        AdBlockEngine.LIST_UBLOCK_ANNOYANCES
    )

    private val TRACKER_FILTER_LIST_IDS = setOf(
        AdBlockEngine.LIST_EASYPRIVACY,
        AdBlockEngine.LIST_UBLOCK_PRIVACY,
        AdBlockEngine.LIST_HAGEZI_PRO
    )

    fun normalizeHost(urlOrHost: String?): String {
        val raw = urlOrHost?.trim().orEmpty()
        if (raw.isBlank()) return ""
        val extracted = if (raw.contains("://")) {
            runCatching { URI(raw).host }.getOrNull().orEmpty()
        } else {
            raw.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
        }
        return extracted.trim().lowercase().removePrefix("www.")
    }

    fun findSiteConfig(host: String, siteProtections: Map<String, SiteProtectionConfig>): Pair<String, SiteProtectionConfig>? {
        val clean = normalizeHost(host)
        if (clean.isBlank() || siteProtections.isEmpty()) return null
        siteProtections[clean]?.let { return clean to it }
        var matchedKey: String? = null
        for ((k, _) in siteProtections) {
            val ck = normalizeHost(k)
            if (ck.isNotBlank() && (clean == ck || clean.endsWith(".$ck"))) {
                if (matchedKey == null || ck.length > matchedKey.length) {
                    matchedKey = k
                }
            }
        }
        return matchedKey?.let { it to siteProtections.getValue(it) }
    }

    fun findDesktopModeOverride(host: String, perSiteDesktopMode: Map<String, Boolean>): Boolean? {
        val clean = normalizeHost(host)
        if (clean.isBlank() || perSiteDesktopMode.isEmpty()) return null
        var matchedKey: String? = null
        var matchedLen = -1
        for ((k, _) in perSiteDesktopMode) {
            val ck = normalizeHost(k)
            if (ck.isNotBlank() && (clean == ck || clean.endsWith(".$ck"))) {
                if (ck.length > matchedLen) {
                    matchedKey = k
                    matchedLen = ck.length
                }
            }
        }
        return matchedKey?.let { perSiteDesktopMode[it] }
    }

    fun resolveDesktopMode(urlOrHost: String, settings: UdmSettings): Boolean {
        val clean = normalizeHost(urlOrHost)
        if (clean.isNotBlank()) {
            findDesktopModeOverride(clean, settings.perSiteDesktopMode)?.let { return it }
        }
        return settings.desktopSiteByDefault
    }

    fun isInAllowedSites(host: String, allowedSites: List<String>): Boolean {
        val clean = normalizeHost(host)
        if (clean.isBlank()) return false
        return allowedSites.any { raw ->
            val c = normalizeHost(raw)
            c.isNotBlank() && (clean == c || clean.endsWith(".$c"))
        }
    }

    fun resolveEffective(
        host: String,
        settings: UdmSettings,
        tabSiteDisabled: Boolean = false,
        tempAllow: TempAllowGrant? = null,
        nowMs: Long = System.currentTimeMillis()
    ): EffectiveSiteProtection {
        val cleanHost = normalizeHost(host)
        val validTempAllow = tempAllow != null && !tempAllow.isExpired(nowMs) &&
            (cleanHost.isBlank() || cleanHost == normalizeHost(tempAllow.host) || cleanHost.endsWith(".${normalizeHost(tempAllow.host)}"))
        if (validTempAllow) {
            val remSec = ((tempAllow!!.expiresAtMs - nowMs) / 1000L).coerceAtLeast(1L)
            return EffectiveSiteProtection(
                host = cleanHost,
                adBlocking = false,
                trackerBlocking = false,
                cosmeticFiltering = false,
                popupBlocking = false,
                redirectBlocking = false,
                thirdPartyCookies = true,
                isTemporarilyAllowed = true,
                tempAllowRemainingSec = remSec,
                hasCustomSiteRule = false
            )
        }

        val siteMatch = findSiteConfig(cleanHost, settings.siteProtections)
        val allowedLegacy = isInAllowedSites(cleanHost, settings.allowedSites)
        val globalShieldActive = settings.protectionMode != ProtectionMode.DISABLED && settings.adBlocking
        val globalPopupsActive = settings.protectionMode != ProtectionMode.DISABLED &&
            settings.blockPopups && settings.popupPolicy != PopupPolicy.ALWAYS_ALLOW
        val globalRedirectsActive = settings.redirectProtectionMode != RedirectProtectionMode.DISABLED

        if (tabSiteDisabled || (allowedLegacy && siteMatch == null)) {
            return EffectiveSiteProtection(
                host = cleanHost,
                adBlocking = false,
                trackerBlocking = false,
                cosmeticFiltering = false,
                popupBlocking = false,
                redirectBlocking = false,
                thirdPartyCookies = true,
                isTemporarilyAllowed = false,
                hasCustomSiteRule = siteMatch != null
            )
        }

        val cfg = siteMatch?.second
        return if (cfg != null) {
            EffectiveSiteProtection(
                host = cleanHost,
                adBlocking = cfg.adBlocking && globalShieldActive,
                trackerBlocking = cfg.trackerBlocking && globalShieldActive,
                cosmeticFiltering = cfg.cosmeticFiltering && globalShieldActive,
                popupBlocking = cfg.popupBlocking && settings.popupPolicy != PopupPolicy.ALWAYS_ALLOW,
                redirectBlocking = cfg.redirectBlocking && globalRedirectsActive,
                thirdPartyCookies = cfg.thirdPartyCookies,
                isTemporarilyAllowed = false,
                hasCustomSiteRule = true
            )
        } else {
            EffectiveSiteProtection(
                host = cleanHost,
                adBlocking = globalShieldActive,
                trackerBlocking = globalShieldActive,
                cosmeticFiltering = globalShieldActive,
                popupBlocking = globalPopupsActive,
                redirectBlocking = globalRedirectsActive,
                thirdPartyCookies = false,
                isTemporarilyAllowed = false,
                hasCustomSiteRule = false
            )
        }
    }

    fun filterEnabledListsForSite(
        baseEnabledLists: Set<String>,
        effective: EffectiveSiteProtection
    ): Set<String> {
        if (!effective.adBlocking && !effective.trackerBlocking) return emptySet()
        return baseEnabledLists.filterTo(hashSetOf()) { id ->
            when (id) {
                in AD_FILTER_LIST_IDS -> effective.adBlocking
                in TRACKER_FILTER_LIST_IDS -> effective.trackerBlocking
                else -> effective.adBlocking || effective.trackerBlocking
            }
        }
    }

    fun mapVerdictToCategory(verdict: BlockVerdict): ShieldBlockCategory? = when (verdict) {
        BlockVerdict.BLOCK_AD -> ShieldBlockCategory.AD
        BlockVerdict.BLOCK_TRACKER -> ShieldBlockCategory.TRACKER
        BlockVerdict.BLOCK_POPUP -> ShieldBlockCategory.POPUP
        BlockVerdict.ALLOW -> null
    }
}

class ProtectionStatsTracker {
    private val _snapshot = MutableStateFlow(ProtectionStatsSnapshot())
    val snapshot: StateFlow<ProtectionStatsSnapshot> = _snapshot.asStateFlow()

    private val recentEvents = object : LinkedHashMap<String, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 256
    }

    @Synchronized
    fun record(
        category: ShieldBlockCategory,
        tabId: String?,
        siteUrlOrHost: String?,
        dedupTarget: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val siteHost = BrowserProtectionPolicy.normalizeHost(siteUrlOrHost)
        if (!dedupTarget.isNullOrBlank()) {
            val cleanKey = "${tabId.orEmpty()}|${category.name}|${dedupTarget.substringBefore('?').lowercase()}"
            val prev = recentEvents[cleanKey]
            if (prev != null && (nowMs - prev) in 0L..1200L) {
                return false
            }
            recentEvents[cleanKey] = nowMs
        }
        _snapshot.update { cur ->
            val nextGlobal = cur.global.increment(category)
            val nextByTab = if (!tabId.isNullOrBlank()) {
                val updated = (cur.byTab[tabId] ?: ProtectionCategoryCounts()).increment(category)
                cur.byTab + (tabId to updated)
            } else {
                cur.byTab
            }
            val nextBySite = if (siteHost.isNotBlank()) {
                val updated = (cur.bySite[siteHost] ?: ProtectionCategoryCounts()).increment(category)
                cur.bySite + (siteHost to updated)
            } else {
                cur.bySite
            }
            ProtectionStatsSnapshot(global = nextGlobal, byTab = nextByTab, bySite = nextBySite)
        }
        return true
    }

    @Synchronized
    fun clearTab(tabId: String) {
        _snapshot.update { cur ->
            if (!cur.byTab.containsKey(tabId)) cur
            else cur.copy(byTab = cur.byTab - tabId)
        }
    }

    @Synchronized
    fun clearAll() {
        recentEvents.clear()
        _snapshot.value = ProtectionStatsSnapshot()
    }
}
