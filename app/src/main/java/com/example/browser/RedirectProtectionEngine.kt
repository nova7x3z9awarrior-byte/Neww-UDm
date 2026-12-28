package com.example.browser

import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import com.example.data.preferences.RedirectProtectionMode
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

enum class NavigationInitiation {
    LINK_CLICK,
    DOWNLOAD_BUTTON,
    JS_LOCATION,
    JS_OPEN,
    META_REFRESH,
    FORM_SUBMIT,
    HTTP_REDIRECT,
    DIRECT_LOAD,
    UNKNOWN
}

enum class RedirectCategory {
    TRUSTED_NORMAL,
    SUSPICIOUS_REDIRECT,
    HIGHLY_SUSPICIOUS,
    UNKNOWN
}

enum class RedirectAction {
    ALLOW,
    CONFIRM,
    BLOCK
}

data class RedirectScoringConfig(
    val standardConfirmThreshold: Int = 45,
    val strictConfirmThreshold: Int = 30,
    val highRiskBlockThreshold: Int = 85,
    val weightCrossDomain: Int = 10,
    val weightMissingGesture: Int = 16,
    val weightJsInitiated: Int = 14,
    val weightMetaOrForm: Int = 16,
    val weightHttpAutoRedirect: Int = 14,
    val weightPopupWindow: Int = 16,
    val weightDownloadHijack: Int = 35,
    val weightIntentMismatch: Int = 26,
    val weightFilterMatch: Int = 38,
    val weightBadwareMatch: Int = 95,
    val weightRedirectChain2Hop: Int = 28,
    val weightRedirectChain3Hop: Int = 48
)

data class RedirectNavigationContext(
    val tabId: String,
    val sourceUrl: String,
    val destinationUrl: String,
    val isMainFrame: Boolean = true,
    val isNewWindow: Boolean = false,
    val hasUserGesture: Boolean = true,
    val isServerRedirect: Boolean = false,
    val initiationMethod: NavigationInitiation = NavigationInitiation.UNKNOWN,
    val intendedTargetUrl: String? = null,
    val tapType: String = "",
    val inSearchGrace: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

data class RedirectDecision(
    val category: RedirectCategory,
    val action: RedirectAction,
    val riskScore: Int,
    val reason: String,
    val sourceDomain: String,
    val destinationDomain: String,
    val resolvedUrl: String,
    val triggeredSignals: List<String> = emptyList()
)

/**
 * Context-aware 1DM-style Intelligent Redirect Protection Engine.
 * Evaluates weighted navigation signals, domain context, user intent, CDN/auth/payment exceptions,
 * redirect chains, and per-tab one-time/always-allow state without mutating unrelated browsing.
 */
class RedirectProtectionEngine(
    private val adBlockEngine: AdBlockEngine,
    private val config: RedirectScoringConfig = RedirectScoringConfig()
) {
    private data class JsNavHint(
        val destinationHost: String,
        val initiation: NavigationInitiation,
        val hasGesture: Boolean,
        val timestampMs: Long
    )

    private data class OneTimeToken(
        val tabId: String,
        val exactUrl: String,
        val targetBaseDomain: String,
        val expiresAtMs: Long
    )

    private data class ReputationCacheEntry(
        val isDownloadOrCdnHost: Boolean,
        val isBadware: Boolean,
        val cachedAtMs: Long
    )

    private val perTabJsHints = ConcurrentHashMap<String, JsNavHint>()
    private val perTabCooldowns = ConcurrentHashMap<String, MutableMap<String, Long>>()
    private val oneTimeTokens = ConcurrentHashMap<String, OneTimeToken>()

    // Bounded LRU cache for host reputation checks on low-end devices
    private val reputationCache = object : LinkedHashMap<String, ReputationCacheEntry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReputationCacheEntry>?): Boolean {
            return size > 512
        }
    }
    private val reputationLock = Any()

    enum class DownloadFileRisk {
        MEDIA,
        DOCUMENT,
        ARCHIVE,
        APK_PACKAGE,
        EXECUTABLE,
        UNKNOWN
    }

    private val trustedCdnHosts = setOf(
        "akamaized.net", "akamaihd.net", "fastly.net",
        "cloudflarestorage.com", "objects.githubusercontent.com",
        "githubusercontent.com", "sourceforge.net", "mediafire.com", "mega.nz",
        "drive.google.com", "dropbox.com", "dropboxusercontent.com", "1drv.ms",
        "onedrive.live.com", "archive.org", "cdn.jsdelivr.net", "unpkg.com"
    )

    // Weak signal only — never sufficient by itself to auto-trust an unknown domain.
    private val cdnSubdomainPrefixes = listOf(
        "cdn.", "cdn1.", "cdn2.", "cdn3.", "dl.", "dl1.", "dl2.", "download.",
        "downloads.", "files.", "file.", "media.", "video.", "stream.", "assets.",
        "static.", "mirror.", "edge.", "cache."
    )

    private val mediaExtensions = setOf(
        ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".flv", ".3gp", ".wmv",
        ".ts", ".m2ts", ".m4s", ".m3u8", ".mpd", ".ogv", ".mpeg", ".mpg",
        ".mp3", ".aac", ".m4a", ".ogg", ".flac", ".wav", ".vtt", ".srt"
    )

    private val documentExtensions = setOf(
        ".pdf", ".epub", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx"
    )

    private val archiveExtensions = setOf(
        ".zip", ".rar", ".7z", ".tar", ".gz", ".iso"
    )

    private val apkExtensions = setOf(
        ".apk", ".xapk", ".apkm", ".aab"
    )

    private val executableExtensions = setOf(
        ".exe", ".msi", ".dmg", ".pkg", ".bat", ".cmd", ".scr", ".ps1", ".sh",
        ".deb", ".rpm", ".appimage"
    )

    private val promoRedirectKeywords = listOf(
        "/offer", "/promo", "/bonus", "/prize", "/winner", "/reward",
        "/claim", "/spin", "/casino", "/betting", "/sweepstakes", "/install-app",
        "/download-manager", "/update-browser", "afu.php", "apu.php", "ntfc.php"
    )

    private val stateWriteCounter = java.util.concurrent.atomic.AtomicInteger(0)

    fun classifyDownloadExtension(url: String): DownloadFileRisk {
        val path = url.lowercase().substringBefore('?').substringBefore('#')
        val dot = path.lastIndexOf('.')
        if (dot == -1) return DownloadFileRisk.UNKNOWN
        val ext = path.substring(dot)
        return when {
            ext in mediaExtensions -> DownloadFileRisk.MEDIA
            ext in documentExtensions -> DownloadFileRisk.DOCUMENT
            ext in archiveExtensions -> DownloadFileRisk.ARCHIVE
            ext in apkExtensions -> DownloadFileRisk.APK_PACKAGE
            ext in executableExtensions -> DownloadFileRisk.EXECUTABLE
            else -> DownloadFileRisk.UNKNOWN
        }
    }

    fun hasWeakCdnSubdomainHint(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val cleanHost = host.lowercase().removePrefix("www.")
        return cdnSubdomainPrefixes.any { cleanHost.startsWith(it) }
    }

    fun pruneExpiredState(nowMs: Long = System.currentTimeMillis()) {
        // Prune expired JS navigation hints (> 2.5s old) and enforce bounded size
        perTabJsHints.entries.removeIf { nowMs - it.value.timestampMs > JS_HINT_TTL_MS }
        if (perTabJsHints.size > MAX_JS_HINTS) {
            perTabJsHints.entries
                .sortedBy { it.value.timestampMs }
                .take(perTabJsHints.size - MAX_JS_HINTS)
                .forEach { perTabJsHints.remove(it.key, it.value) }
        }

        // Prune expired one-time approval tokens and enforce bounded size
        oneTimeTokens.entries.removeIf { nowMs > it.value.expiresAtMs }
        if (oneTimeTokens.size > MAX_ONE_TIME_TOKENS) {
            oneTimeTokens.entries
                .sortedBy { it.value.expiresAtMs }
                .take(oneTimeTokens.size - MAX_ONE_TIME_TOKENS)
                .forEach { oneTimeTokens.remove(it.key, it.value) }
        }

        // Prune expired cooldown entries and remove empty tab maps
        val emptyTabs = mutableListOf<String>()
        for ((tabId, map) in perTabCooldowns.entries) {
            map.entries.removeIf { nowMs > it.value }
            if (map.isEmpty()) emptyTabs.add(tabId)
        }
        emptyTabs.forEach { perTabCooldowns.remove(it) }
        if (perTabCooldowns.size > MAX_COOLDOWN_TABS) {
            perTabCooldowns.keys
                .take(perTabCooldowns.size - MAX_COOLDOWN_TABS)
                .forEach { perTabCooldowns.remove(it) }
        }
    }

    private fun maybePruneExpiredState(nowMs: Long) {
        val count = stateWriteCounter.incrementAndGet()
        if (count % 32 == 0 ||
            oneTimeTokens.size > MAX_ONE_TIME_TOKENS ||
            perTabJsHints.size > MAX_JS_HINTS ||
            perTabCooldowns.size > MAX_COOLDOWN_TABS
        ) {
            pruneExpiredState(nowMs)
        }
    }

    internal fun debugStateSizes(): Triple<Int, Int, Int> =
        Triple(oneTimeTokens.size, perTabJsHints.size, perTabCooldowns.size)

    fun recordJsNavigationHint(
        tabId: String,
        url: String,
        methodName: String,
        hasGesture: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val host = adBlockEngine.extractHost(url) ?: return
        val initiation = when (methodName.lowercase()) {
            "js_location", "assign", "replace" -> NavigationInitiation.JS_LOCATION
            "js_open", "open" -> NavigationInitiation.JS_OPEN
            "meta_refresh" -> NavigationInitiation.META_REFRESH
            "form_submit", "submit" -> NavigationInitiation.FORM_SUBMIT
            "download_button" -> NavigationInitiation.DOWNLOAD_BUTTON
            else -> NavigationInitiation.UNKNOWN
        }
        perTabJsHints[tabId] = JsNavHint(
            destinationHost = adBlockEngine.extractBaseDomain(host),
            initiation = initiation,
            hasGesture = hasGesture,
            timestampMs = nowMs
        )
        maybePruneExpiredState(nowMs)
    }

    fun consumeRecentJsInitiation(
        tabId: String,
        destinationUrl: String,
        nowMs: Long = System.currentTimeMillis()
    ): NavigationInitiation? {
        val hint = perTabJsHints[tabId] ?: return null
        if (nowMs - hint.timestampMs > 2500L) {
            perTabJsHints.remove(tabId, hint)
            return null
        }
        val destHost = adBlockEngine.extractHost(destinationUrl)?.let(adBlockEngine::extractBaseDomain)
        return if (destHost == null || destHost == hint.destinationHost) {
            perTabJsHints.remove(tabId, hint)
            hint.initiation
        } else null
    }

    fun issueOneTimeApproval(
        tabId: String,
        targetUrl: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val clean = normalizeUrlForMatch(targetUrl)
        val base = adBlockEngine.extractHost(targetUrl)?.let(adBlockEngine::extractBaseDomain).orEmpty()
        oneTimeTokens["$tabId|$clean"] = OneTimeToken(
            tabId = tabId,
            exactUrl = clean,
            targetBaseDomain = base,
            expiresAtMs = nowMs + ONE_TIME_TOKEN_TTL_MS
        )
        maybePruneExpiredState(nowMs)
    }

    fun consumeOneTimeApproval(
        tabId: String,
        targetUrl: String,
        isServerRedirect: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val clean = normalizeUrlForMatch(targetUrl)
        val exactKey = "$tabId|$clean"
        val exact = oneTimeTokens[exactKey]
        if (exact != null) {
            if (nowMs <= exact.expiresAtMs) {
                oneTimeTokens.remove(exactKey)
                return true
            }
            oneTimeTokens.remove(exactKey)
        }
        if (isServerRedirect) {
            val base = adBlockEngine.extractHost(targetUrl)?.let(adBlockEngine::extractBaseDomain).orEmpty()
            if (base.isNotBlank()) {
                val match = oneTimeTokens.values.firstOrNull {
                    it.tabId == tabId && it.targetBaseDomain == base && nowMs <= it.expiresAtMs
                }
                if (match != null) {
                    oneTimeTokens.remove("${match.tabId}|${match.exactUrl}")
                    return true
                }
            }
        }
        return false
    }

    fun recordBlockedCooldown(
        tabId: String,
        targetUrl: String,
        nowMs: Long = System.currentTimeMillis(),
        durationMs: Long = 5_000L
    ) {
        val base = adBlockEngine.extractHost(targetUrl)?.let(adBlockEngine::extractBaseDomain) ?: return
        val map = perTabCooldowns.getOrPut(tabId) { ConcurrentHashMap() }
        map[base] = nowMs + durationMs
        maybePruneExpiredState(nowMs)
    }

    fun isWithinBlockCooldown(
        tabId: String,
        targetUrl: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val map = perTabCooldowns[tabId] ?: return false
        val base = adBlockEngine.extractHost(targetUrl)?.let(adBlockEngine::extractBaseDomain) ?: return false
        val until = map[base] ?: return false
        if (nowMs <= until) return true
        map.remove(base)
        return false
    }

    fun clearTabState(tabId: String) {
        perTabJsHints.remove(tabId)
        perTabCooldowns.remove(tabId)
        val keys = oneTimeTokens.keys.filter { it.startsWith("$tabId|") }
        keys.forEach { oneTimeTokens.remove(it) }
        pruneExpiredState()
        adBlockEngine.clearTabState(tabId)
    }

    fun clearCaches() {
        synchronized(reputationLock) {
            reputationCache.clear()
        }
    }

    fun isCdnOrDownloadDestination(url: String, host: String?): Boolean {
        if (url.isBlank()) return false
        val extRisk = classifyDownloadExtension(url)
        // Dangerous binaries and Android packages are never auto-trusted by extension alone
        if (extRisk == DownloadFileRisk.MEDIA || extRisk == DownloadFileRisk.DOCUMENT) {
            return true
        }
        if (host.isNullOrBlank()) return false
        val cleanHost = host.lowercase().removePrefix("www.")
        // Only verified trusted CDN/file-host suffixes qualify; generic prefixes like "cdn." or "dl."
        // are treated strictly as weak signals via hasWeakCdnSubdomainHint().
        if (trustedCdnHosts.any { cleanHost == it || cleanHost.endsWith(".$it") }) return true
        return false
    }

    fun isPairAlwaysAllowed(
        sourceUrl: String?,
        destinationUrl: String,
        allowedRedirectPairs: Map<String, Set<String>>,
        allowedRedirectDomains: List<String> = emptyList()
    ): Boolean {
        val dstHost = adBlockEngine.extractHost(destinationUrl)?.lowercase()?.removePrefix("www.") ?: return false
        val dstBase = adBlockEngine.extractBaseDomain(dstHost)
        if (allowedRedirectDomains.any { d ->
                val clean = d.trim().lowercase().removePrefix("www.")
                clean.isNotEmpty() && (dstBase == clean || dstHost == clean || dstHost.endsWith(".$clean"))
            }
        ) return true
        if (allowedRedirectPairs["*"]?.contains(dstBase) == true) return true
        val srcBase = adBlockEngine.extractHost(sourceUrl.orEmpty())?.let(adBlockEngine::extractBaseDomain) ?: return false
        return allowedRedirectPairs[srcBase]?.contains(dstBase) == true
    }

    fun isPairAlwaysBlocked(
        sourceUrl: String?,
        destinationUrl: String,
        blockedRedirectPairs: Map<String, Set<String>>,
        blockedRedirectDomains: List<String> = emptyList()
    ): Boolean {
        val dstHost = adBlockEngine.extractHost(destinationUrl)?.lowercase()?.removePrefix("www.") ?: return false
        val dstBase = adBlockEngine.extractBaseDomain(dstHost)
        if (blockedRedirectDomains.any { d ->
                val clean = d.trim().lowercase().removePrefix("www.")
                clean.isNotEmpty() && (dstBase == clean || dstHost == clean || dstHost.endsWith(".$clean"))
            }
        ) return true
        if (blockedRedirectPairs["*"]?.contains(dstBase) == true) return true
        val srcBase = adBlockEngine.extractHost(sourceUrl.orEmpty())?.let(adBlockEngine::extractBaseDomain) ?: return false
        return blockedRedirectPairs[srcBase]?.contains(dstBase) == true
    }

    fun evaluate(
        context: RedirectNavigationContext,
        redirectMode: RedirectProtectionMode,
        adProtectionMode: ProtectionMode,
        adBlockingEnabled: Boolean,
        siteDisabled: Boolean,
        allowedSites: List<String>,
        allowedRedirectPairs: Map<String, Set<String>>,
        popupPolicy: PopupPolicy,
        enabledLists: Set<String>,
        blockedRedirectPairs: Map<String, Set<String>> = emptyMap(),
        allowedRedirectDomains: List<String> = emptyList(),
        blockedRedirectDomains: List<String> = emptyList()
    ): RedirectDecision {
        val cleanUrl = if (adBlockingEnabled && !siteDisabled) {
            adBlockEngine.stripTrackingParams(context.destinationUrl, enabledLists)
        } else {
            context.destinationUrl
        }
        val destHost = adBlockEngine.extractHost(cleanUrl).orEmpty()
        val srcHost = adBlockEngine.extractHost(context.sourceUrl).orEmpty()
        val destDomainDisplay = destHost.ifBlank { cleanUrl.take(48) }
        val srcDomainDisplay = srcHost

        // 0. Non-HTTP/blank schemes pass to caller handler
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) {
            return RedirectDecision(
                category = RedirectCategory.TRUSTED_NORMAL,
                action = RedirectAction.ALLOW,
                riskScore = 0,
                reason = "Non-web destination",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl
            )
        }

        // 1. Sub-frames are handled by resource blocking, never by main redirect alert sheet
        if (!context.isMainFrame && !context.isNewWindow) {
            return RedirectDecision(
                category = RedirectCategory.TRUSTED_NORMAL,
                action = RedirectAction.ALLOW,
                riskScore = 0,
                reason = "Embedded frame navigation",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl
            )
        }

        val srcBase = if (srcHost.isNotBlank()) adBlockEngine.extractBaseDomain(srcHost) else ""
        val dstBase = if (destHost.isNotBlank()) adBlockEngine.extractBaseDomain(destHost) else ""
        val isCrossDomain = srcBase.isNotBlank() && dstBase.isNotBlank() && srcBase != dstBase

        // 2. Check confirmed badware / malicious threat even when redirect mode is DISABLED
        val rep = getOrComputeReputation(cleanUrl, destHost, srcHost, enabledLists)
        val threat = if (isCrossDomain && !adBlockEngine.isCompatProtectedUrl(cleanUrl) && !adBlockEngine.isSearchEngineHost(cleanUrl)) {
            adBlockEngine.assessThreat(cleanUrl, context.sourceUrl, enabledLists)
        } else {
            ThreatAssessment(0)
        }

        val isBadwareOrHighMalicious = rep.isBadware || threat.score >= config.highRiskBlockThreshold
        if (isBadwareOrHighMalicious) {
            return RedirectDecision(
                category = RedirectCategory.HIGHLY_SUSPICIOUS,
                action = RedirectAction.BLOCK,
                riskScore = maxOf(config.weightBadwareMatch, threat.score),
                reason = if (rep.isBadware) "Blocked known scam or malicious domain" else "Blocked high-risk advertising redirect chain",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl,
                triggeredSignals = listOf("badware_or_malicious") + threat.reasons
            )
        }

        // 3. Respect DISABLED mode, per-site bypass, search transitions, and Always-Allow pairs
        if (redirectMode == RedirectProtectionMode.DISABLED ||
            adProtectionMode == ProtectionMode.DISABLED ||
            isSiteAllowlisted(srcHost, siteDisabled, allowedSites)
        ) {
            return RedirectDecision(
                category = RedirectCategory.TRUSTED_NORMAL,
                action = RedirectAction.ALLOW,
                riskScore = 0,
                reason = "Redirect protection disabled for this site",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl
            )
        }

        if (isPairAlwaysBlocked(context.sourceUrl, cleanUrl, blockedRedirectPairs, blockedRedirectDomains)) {
            return RedirectDecision(
                category = RedirectCategory.HIGHLY_SUSPICIOUS,
                action = RedirectAction.BLOCK,
                riskScore = 95,
                reason = "Blocked by your redirect rule",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl,
                triggeredSignals = listOf("user_blocked_rule")
            )
        }

        if (isPairAlwaysAllowed(context.sourceUrl, cleanUrl, allowedRedirectPairs, allowedRedirectDomains)) {
            return RedirectDecision(
                category = RedirectCategory.TRUSTED_NORMAL,
                action = RedirectAction.ALLOW,
                riskScore = 0,
                reason = "Always allowed by user rule",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl
            )
        }

        // 4. Legitimate search, OAuth/SSO, payments, CAPTCHAs, media & CDN downloads -> TRUSTED_NORMAL
        val isSearchOrigin = adBlockEngine.isSearchEngineHost(context.sourceUrl) ||
            adBlockEngine.isSearchClickRedirect(context.sourceUrl)
        val allowViaSearchGrace = context.inSearchGrace &&
            (!context.isNewWindow || isSearchOrigin) &&
            threat.score < 55 &&
            !isAdFilterMatched(cleanUrl, context.sourceUrl, context.isNewWindow, adBlockingEnabled, enabledLists)
        if (adBlockEngine.isSearchEngineHost(cleanUrl) ||
            adBlockEngine.isSearchClickRedirect(cleanUrl) ||
            allowViaSearchGrace
        ) {
            return RedirectDecision(
                category = RedirectCategory.TRUSTED_NORMAL,
                action = RedirectAction.ALLOW,
                riskScore = 0,
                reason = "Search navigation",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl
            )
        }

        if (adBlockEngine.isCompatProtectedUrl(cleanUrl)) {
            return RedirectDecision(
                category = RedirectCategory.TRUSTED_NORMAL,
                action = RedirectAction.ALLOW,
                riskScore = 0,
                reason = "Trusted authentication, payment, or security flow",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl
            )
        }

        val extRisk = classifyDownloadExtension(cleanUrl)
        val isDangerousBinary = extRisk == DownloadFileRisk.APK_PACKAGE || extRisk == DownloadFileRisk.EXECUTABLE
        val isTrustedCdnHost = trustedCdnHosts.any {
            destHost.lowercase().removePrefix("www.").let { ch -> ch == it || ch.endsWith(".$it") }
        }
        if (isDangerousBinary && isCrossDomain && !isTrustedCdnHost) {
            val isSilentOrPopup = context.isNewWindow ||
                !context.hasUserGesture ||
                context.initiationMethod == NavigationInitiation.JS_LOCATION ||
                context.initiationMethod == NavigationInitiation.JS_OPEN ||
                context.initiationMethod == NavigationInitiation.META_REFRESH
            val label = if (extRisk == DownloadFileRisk.APK_PACKAGE) "Android package (APK)" else "executable file"
            return RedirectDecision(
                category = if (isSilentOrPopup) RedirectCategory.HIGHLY_SUSPICIOUS else RedirectCategory.SUSPICIOUS_REDIRECT,
                action = if (isSilentOrPopup && !context.hasUserGesture) RedirectAction.BLOCK else RedirectAction.CONFIRM,
                riskScore = if (isSilentOrPopup) 80 else 60,
                reason = "Cross-domain redirect to $label requires confirmation",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl,
                triggeredSignals = listOf("dangerous_download_ext", extRisk.name.lowercase())
            )
        }

        val isDownloadOrCdn = rep.isDownloadOrCdnHost || isCdnOrDownloadDestination(cleanUrl, destHost)
        val hasSafeMediaOrTrustedCdn = (extRisk == DownloadFileRisk.MEDIA) ||
            (extRisk == DownloadFileRisk.DOCUMENT && !context.isNewWindow && context.hasUserGesture) ||
            isTrustedCdnHost
        val allowCdnAutoBypass = isDownloadOrCdn &&
            !isDangerousBinary &&
            (!context.isNewWindow || hasSafeMediaOrTrustedCdn) &&
            threat.score < 40 &&
            !isAdFilterMatched(cleanUrl, context.sourceUrl, context.isNewWindow, adBlockingEnabled, enabledLists)
        if (allowCdnAutoBypass) {
            return RedirectDecision(
                category = RedirectCategory.TRUSTED_NORMAL,
                action = RedirectAction.ALLOW,
                riskScore = 0,
                reason = "Legitimate media or CDN download destination",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl
            )
        }

        // 5. Same-domain navigation is normal browsing (unless confirmed ad script/popup inside same site)
        if (context.isNewWindow &&
            context.initiationMethod != NavigationInitiation.FORM_SUBMIT &&
            context.sourceUrl.isNotBlank() &&
            normalizeUrlForMatch(cleanUrl) == normalizeUrlForMatch(context.sourceUrl)
        ) {
            return RedirectDecision(
                category = RedirectCategory.HIGHLY_SUSPICIOUS,
                action = RedirectAction.BLOCK,
                riskScore = 85,
                reason = "Blocked duplicate same-page pop-under",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl,
                triggeredSignals = listOf("same_url_popunder")
            )
        }

        if (!isCrossDomain && !context.isNewWindow && context.initiationMethod != NavigationInitiation.META_REFRESH) {
            return RedirectDecision(
                category = RedirectCategory.TRUSTED_NORMAL,
                action = RedirectAction.ALLOW,
                riskScore = 0,
                reason = "Same-site navigation",
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl
            )
        }

        // 6. Context & weighted signal scoring
        var score = 0
        val signals = mutableListOf<String>()

        if (isCrossDomain) {
            score += config.weightCrossDomain
            signals += "cross_domain"
        }

        if (!context.hasUserGesture && isCrossDomain) {
            score += config.weightMissingGesture
            signals += "no_user_gesture"
        }

        when (context.initiationMethod) {
            NavigationInitiation.JS_LOCATION, NavigationInitiation.JS_OPEN -> {
                if (isCrossDomain) {
                    score += config.weightJsInitiated
                    signals += "js_navigation"
                }
            }
            NavigationInitiation.META_REFRESH, NavigationInitiation.FORM_SUBMIT -> {
                if (isCrossDomain && !context.hasUserGesture) {
                    score += config.weightMetaOrForm
                    signals += "auto_meta_or_form"
                }
            }
            NavigationInitiation.HTTP_REDIRECT -> {
                if (isCrossDomain && !context.hasUserGesture) {
                    score += config.weightHttpAutoRedirect
                    signals += "auto_http_redirect"
                }
            }
            NavigationInitiation.DOWNLOAD_BUTTON -> {
                // Download button redirecting to a non-CDN, non-download cross-domain webpage!
                if (isCrossDomain && !isDownloadOrCdn) {
                    score += config.weightDownloadHijack
                    signals += "download_button_hijack"
                }
            }
            else -> Unit
        }

        // Explicit download tap type from DOM classifier works even if initiation came via WebView LINK_CLICK
        if (context.tapType == "download" && isCrossDomain && !isDownloadOrCdn &&
            !signals.contains("download_button_hijack")
        ) {
            score += config.weightDownloadHijack
            signals += "download_button_hijack"
        }

        // Passive body tap leading to cross-domain navigation without gesture
        if (context.tapType == "passive" && isCrossDomain && !context.hasUserGesture) {
            score += 22
            signals += "passive_body_tap"
        }

        // Intent vs actual destination mismatch (user tapped link to host A, browser sent to unrelated host B)
        val intendedBase = context.intendedTargetUrl
            ?.takeIf { it.isNotBlank() }
            ?.let(adBlockEngine::extractHost)
            ?.let(adBlockEngine::extractBaseDomain)
        val matchesIntendedTarget = intendedBase != null && dstBase.isNotBlank() && intendedBase == dstBase
        if (intendedBase != null && !matchesIntendedTarget && !context.isServerRedirect && isCrossDomain) {
            score += config.weightIntentMismatch
            signals += "intent_mismatch"
        }

        // Popup / new window signal (cross-domain or same-domain JS_OPEN redirector not matching a tapped <a href>)
        val isExpectedSameSiteTap = context.hasUserGesture &&
            (context.tapType == "link" || context.tapType == "download")
        val isSameSiteRedirectorPopup = context.isNewWindow && !isCrossDomain &&
            context.initiationMethod == NavigationInitiation.JS_OPEN &&
            !matchesIntendedTarget &&
            (!isExpectedSameSiteTap || SAME_SITE_REDIRECTOR_REGEX.containsMatchIn(cleanUrl))
        if (isSameSiteRedirectorPopup) {
            score += 48
            signals += "unexpected_new_window"
        } else if (context.isNewWindow && isCrossDomain && (!context.hasUserGesture || !matchesIntendedTarget)) {
            score += if (!matchesIntendedTarget && context.initiationMethod == NavigationInitiation.JS_OPEN) {
                24
            } else {
                config.weightPopupWindow
            }
            signals += "unexpected_new_window"
        }

        // Known advertising / popup filter match
        val navFilterVerdict = if (adBlockingEnabled) {
            adBlockEngine.evaluateNavigation(
                targetUrl = cleanUrl,
                pageUrl = context.sourceUrl,
                isNewWindow = context.isNewWindow,
                hasGesture = context.hasUserGesture,
                adBlockingEnabled = true,
                siteDisabled = siteDisabled,
                allowedSites = allowedSites,
                popupPolicy = PopupPolicy.ASK_ME,
                enabledLists = enabledLists,
                protectionMode = adProtectionMode
            )
        } else NavigationVerdict.ALLOW

        val matchedAdRule = navFilterVerdict == NavigationVerdict.BLOCK ||
            (adBlockingEnabled && adBlockEngine.isPopupOrAdNavigation(cleanUrl, enabledLists, srcHost))
        if (matchedAdRule) {
            score += config.weightFilterMatch
            signals += "ad_filter_match"
        }

        // Threat telemetry (DGA domains, TDS paths, ad attribution query clusters)
        if (threat.score > 0) {
            score += (threat.score * 0.75f).toInt()
            signals += threat.reasons
        }

        val lowerUrl = cleanUrl.lowercase()
        if (isCrossDomain && !isDownloadOrCdn && promoRedirectKeywords.any { lowerUrl.contains(it) }) {
            score += 18
            signals += "promo_pattern"
        }

        // Multi-hop redirect chain tracking per tab
        val explicitLinkTap = context.initiationMethod == NavigationInitiation.LINK_CLICK &&
            context.hasUserGesture &&
            (matchesIntendedTarget || intendedBase == null)
        val isRapidChain = isCrossDomain && adBlockEngine.recordAndCheckRapidRedirectChain(
            tabId = context.tabId,
            fromUrl = context.sourceUrl,
            toUrl = cleanUrl,
            hasExplicitLinkTap = explicitLinkTap && !context.isServerRedirect,
            nowMs = context.timestampMs,
            isServerRedirect = context.isServerRedirect,
            threatScore = threat.score
        )
        if (isRapidChain) {
            score += if (signals.contains("ad_filter_match") || threat.score >= 25) {
                config.weightRedirectChain3Hop
            } else {
                config.weightRedirectChain2Hop
            }
            signals += "redirect_chain"
        }

        // Mitigator: explicit user-clicked matching link without ad/badware signals stays low risk
        if (explicitLinkTap && !matchedAdRule && threat.score == 0 && context.tapType == "link" && !context.isNewWindow) {
            score = (score - 15).coerceAtLeast(0)
        }

        // Strict mode heightens sensitivity for un-gestured / scripted / new-window external redirects
        if (redirectMode == RedirectProtectionMode.STRICT && isCrossDomain && !explicitLinkTap &&
            (!context.hasUserGesture || context.isNewWindow || context.initiationMethod == NavigationInitiation.JS_LOCATION)
        ) {
            score += 10
        }

        val confirmThreshold = if (redirectMode == RedirectProtectionMode.STRICT) {
            config.strictConfirmThreshold
        } else {
            config.standardConfirmThreshold
        }

        val reason = buildReadableReason(signals)

        // Confirmed high-risk malicious redirects auto-block unless explicitly overridden by user later
        val hasHardMaliciousEvidence = rep.isBadware || threat.score >= 45 || matchedAdRule || isRapidChain
        if (score >= config.highRiskBlockThreshold && hasHardMaliciousEvidence) {
            return RedirectDecision(
                category = RedirectCategory.HIGHLY_SUSPICIOUS,
                action = RedirectAction.BLOCK,
                riskScore = score,
                reason = reason,
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl,
                triggeredSignals = signals
            )
        }

        if (score >= confirmThreshold) {
            val action = when {
                context.isNewWindow && popupPolicy == PopupPolicy.ALWAYS_BLOCK &&
                    (matchedAdRule || !context.hasUserGesture || !matchesIntendedTarget) -> RedirectAction.BLOCK
                else -> RedirectAction.CONFIRM
            }
            return RedirectDecision(
                category = RedirectCategory.SUSPICIOUS_REDIRECT,
                action = action,
                riskScore = score,
                reason = reason,
                sourceDomain = srcDomainDisplay,
                destinationDomain = destDomainDisplay,
                resolvedUrl = cleanUrl,
                triggeredSignals = signals
            )
        }

        // Conservative UNKNOWN vs TRUSTED_NORMAL classification below threshold -> ALLOW silently
        val category = if (signals.isEmpty() || (signals.size == 1 && signals[0] == "cross_domain")) {
            RedirectCategory.TRUSTED_NORMAL
        } else {
            RedirectCategory.UNKNOWN
        }
        return RedirectDecision(
            category = category,
            action = RedirectAction.ALLOW,
            riskScore = score,
            reason = reason,
            sourceDomain = srcDomainDisplay,
            destinationDomain = destDomainDisplay,
            resolvedUrl = cleanUrl,
            triggeredSignals = signals
        )
    }

    private fun isAdFilterMatched(
        url: String,
        sourceUrl: String,
        isNewWindow: Boolean,
        adBlockingEnabled: Boolean,
        enabledLists: Set<String>
    ): Boolean {
        if (!adBlockingEnabled) return false
        val srcHost = adBlockEngine.extractHost(sourceUrl)
        return adBlockEngine.isPopupOrAdNavigation(url, enabledLists, srcHost) ||
            adBlockEngine.evaluateRequest(
                requestUrl = url,
                pageHost = srcHost,
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                enabledLists = enabledLists,
                isMainFrame = !isNewWindow,
                resourceType = ResourceType.DOCUMENT
            ) != BlockVerdict.ALLOW
    }

    private fun getOrComputeReputation(
        url: String,
        host: String,
        pageHost: String,
        enabledLists: Set<String>
    ): ReputationCacheEntry {
        val now = System.currentTimeMillis()
        val pathPart = runCatching {
            val idx = url.indexOf('/', startIndex = url.indexOf("://").takeIf { it >= 0 }?.plus(3) ?: 0)
            if (idx >= 0) url.substring(idx).substringBefore('?').substringBefore('#').lowercase() else ""
        }.getOrDefault("")
        val cacheKey = if (host.isNotBlank()) "$host|$pathPart" else ""
        if (cacheKey.isNotBlank()) {
            synchronized(reputationLock) {
                val cached = reputationCache[cacheKey]
                if (cached != null && now - cached.cachedAtMs < 60_000L) {
                    return cached
                }
            }
        }
        val badwareVerdict = if (enabledLists.contains(AdBlockEngine.LIST_UBLOCK_BADWARE)) {
            adBlockEngine.evaluateRequest(
                requestUrl = url,
                pageHost = pageHost.ifBlank { null },
                adBlockingEnabled = true,
                siteDisabled = false,
                allowedSites = emptyList(),
                enabledLists = setOf(AdBlockEngine.LIST_UBLOCK_BADWARE),
                isMainFrame = true,
                resourceType = ResourceType.DOCUMENT
            )
        } else BlockVerdict.ALLOW
        val entry = ReputationCacheEntry(
            isDownloadOrCdnHost = isCdnOrDownloadDestination(url, host),
            isBadware = badwareVerdict != BlockVerdict.ALLOW,
            cachedAtMs = now
        )
        if (cacheKey.isNotBlank()) {
            synchronized(reputationLock) {
                reputationCache[cacheKey] = entry
            }
        }
        return entry
    }

    private fun isSiteAllowlisted(
        sourceHost: String,
        siteDisabled: Boolean,
        allowedSites: List<String>
    ): Boolean {
        if (siteDisabled) return true
        val norm = sourceHost.lowercase().removePrefix("www.")
        if (norm.isBlank()) return false
        return allowedSites.any {
            val clean = it.lowercase().removePrefix("www.")
            norm == clean || norm.endsWith(".$clean")
        }
    }

    private fun buildReadableReason(signals: List<String>): String = when {
        signals.contains("download_button_hijack") -> "Download button redirected to an unrelated promotional site"
        signals.contains("redirect_chain") -> "Multi-hop automatic redirect chain detected"
        signals.contains("ad_filter_match") -> "Unexpected advertising redirect detected"
        signals.contains("intent_mismatch") -> "Clicked destination does not match redirected website"
        signals.contains("unexpected_new_window") -> "Unsolicited pop-up or new-tab redirect detected"
        signals.contains("js_navigation") && signals.contains("no_user_gesture") -> "Suspicious automatic JavaScript redirect detected"
        signals.contains("auto_meta_or_form") || signals.contains("auto_http_redirect") -> "Automatic off-site redirect without user action"
        signals.contains("promo_pattern") -> "Suspicious promotional redirect pattern detected"
        else -> "Suspicious external redirect detected"
    }

    private fun normalizeUrlForMatch(url: String): String =
        url.trim().trimEnd('/')

    private companion object {
        const val JS_HINT_TTL_MS = 2_500L
        const val ONE_TIME_TOKEN_TTL_MS = 15_000L
        const val MAX_ONE_TIME_TOKENS = 500
        const val MAX_JS_HINTS = 200
        const val MAX_COOLDOWN_TABS = 200

        val SAME_SITE_REDIRECTOR_REGEX = Regex(
            "(/go/|/out/|/visit/|/jump/|/clk/|/redir|[?&](url|to|target|dest)=)",
            RegexOption.IGNORE_CASE
        )
    }
}
