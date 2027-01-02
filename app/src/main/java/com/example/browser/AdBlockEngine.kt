package com.example.browser

import android.content.Context
import android.os.Build
import com.example.data.preferences.FilterListConfig
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

class AdBlockEngine(
    private val context: Context? = null,
    private val cacheDirOverride: File? = null
) {

    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val snapshotRef = AtomicReference<CompiledSnapshot>()
    private val syncMutex = Mutex()
    private val _filterUpdateState = MutableStateFlow(FilterUpdateState())
    val filterUpdateState: StateFlow<FilterUpdateState> = _filterUpdateState.asStateFlow()

    private val verdictCache = object : LinkedHashMap<String, BlockVerdict>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BlockVerdict>?): Boolean {
            return size > MAX_VERDICT_CACHE_ENTRIES
        }
    }
    private val verdictCacheLock = Any()

    private val cosmeticCssCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_COSMETIC_CACHE_ENTRIES
        }
    }
    private val cosmeticCacheLock = Any()

    private data class HopRecord(val baseDomain: String, val tsMs: Long)
    private val tabHopHistory: MutableMap<String, ArrayDeque<HopRecord>> = hashMapOf()
    private val tabExplicitTapTs: MutableMap<String, Long> = hashMapOf()

    private val fullRulesLoaded = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        val cacheDir = resolveCacheDir()
        val isTestRuntime = context == null ||
            cacheDirOverride != null ||
            Build.FINGERPRINT.equals("robolectric", ignoreCase = true)

        if (isTestRuntime) {
            snapshotRef.set(CompiledSnapshot(AdBlockRuleLoader.buildFreshBuckets(context, cacheDir)))
            fullRulesLoaded.set(true)
        } else {
            // Seed lightweight core rules synchronously (~1ms) so cold start never blocks UI.
            snapshotRef.set(CompiledSnapshot(AdBlockRuleLoader.buildCoreBucketsOnly()))
            // On low-RAM phones (< 2.25 GB or isLowRamDevice), defer full rules until the browser opens.
            val isLowRam = com.maglev.engine.browser.WebViewSupport.lowMemory(context)
            if (!isLowRam) {
                ensureFullRulesLoaded()
            }
        }

        val lastMetaTs = AdBlockRuleLoader.readLastSyncTimestamp(cacheDir)
        if (lastMetaTs > 0L) {
            _filterUpdateState.value = FilterUpdateState(
                isUpdating = false,
                lastUpdatedMs = lastMetaTs,
                statusText = "Offline cache ready"
            )
        }
    }

    /** Loads the bundled 4,000+ rules & disk cache asynchronously if deferred at startup. Safe to call repeatedly. */
    fun ensureFullRulesLoaded() {
        val ctx = context ?: return
        if (!fullRulesLoaded.compareAndSet(false, true)) return
        val cacheDir = resolveCacheDir()
        initScope.launch {
            runCatching {
                val fullBuckets = AdBlockRuleLoader.buildFreshBuckets(ctx, cacheDir, includeDiskCache = true)
                snapshotRef.set(CompiledSnapshot(fullBuckets))
                clearVerdictCache()
                clearCosmeticCache()
            }.onFailure {
                fullRulesLoaded.set(false)
            }
        }
    }

    private fun resolveCacheDir(): File? {
        cacheDirOverride?.let { return it }
        val ctx = context ?: return null
        return File(ctx.filesDir, "udm_filter_cache")
    }

    fun clearVerdictCache() {
        synchronized(verdictCacheLock) {
            verdictCache.clear()
        }
    }

    fun clearCosmeticCache() {
        synchronized(cosmeticCacheLock) {
            cosmeticCssCache.clear()
        }
    }

    fun trimCaches() {
        clearVerdictCache()
        clearCosmeticCache()
    }

    fun verdictCacheSize(): Int = synchronized(verdictCacheLock) { verdictCache.size }

    suspend fun syncFilterLists(
        clientProvider: () -> OkHttpClient,
        force: Boolean = false,
        minIntervalMs: Long = AdBlockRuleLoader.SYNC_INTERVAL_MS
    ): Boolean = withContext(Dispatchers.IO) {
        val cacheDir = resolveCacheDir() ?: return@withContext false
        val lastSync = AdBlockRuleLoader.readLastSyncTimestamp(cacheDir)
        val now = System.currentTimeMillis()
        if (!force && lastSync > 0L && (now - lastSync) < minIntervalMs) {
            return@withContext false
        }

        syncMutex.withLock {
            val recheckSync = AdBlockRuleLoader.readLastSyncTimestamp(cacheDir)
            if (!force && recheckSync > 0L && (System.currentTimeMillis() - recheckSync) < minIntervalMs) {
                return@withLock false
            }
            _filterUpdateState.value = _filterUpdateState.value.copy(
                isUpdating = true,
                statusText = "Updating filter lists..."
            )

            var updatedAny = false
            var updatedListsCount = 0
            val client = runCatching { clientProvider() }.getOrNull()
            if (client != null) {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                for ((listId, urls) in AdBlockRuleLoader.REMOTE_LIST_SOURCES) {
                    val fetched = AdBlockRuleLoader.downloadListToCache(client, urls, cacheDir, listId)
                    if (fetched) {
                        updatedAny = true
                        updatedListsCount++
                    }
                }
            }

            if (updatedAny) {
                val refreshed = AdBlockRuleLoader.buildFreshBuckets(context, cacheDir, includeDiskCache = true)
                snapshotRef.set(CompiledSnapshot(refreshed))
                trimCaches()
                val doneTs = System.currentTimeMillis()
                AdBlockRuleLoader.writeLastSyncTimestamp(cacheDir, doneTs, updatedListsCount)
                _filterUpdateState.value = FilterUpdateState(
                    isUpdating = false,
                    lastUpdatedMs = doneTs,
                    statusText = "Updated $updatedListsCount lists (cached offline)"
                )
            } else {
                val existingTs = AdBlockRuleLoader.readLastSyncTimestamp(cacheDir)
                _filterUpdateState.value = FilterUpdateState(
                    isUpdating = false,
                    lastUpdatedMs = existingTs,
                    statusText = if (existingTs > 0L) "Using offline cache" else "Using bundled offline rules"
                )
            }
            updatedAny
        }
    }

    fun saveRulesToOfflineCache(listId: String, rawRules: String): Boolean {
        val cacheDir = resolveCacheDir() ?: return false
        if (!ALL_LIST_IDS.contains(listId)) return false
        return runCatching {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val targetFile = File(cacheDir, "$listId.txt")
            val tmpFile = File(cacheDir, "$listId.txt.tmp")
            var kept = 0
            tmpFile.bufferedWriter().use { writer ->
                rawRules.lineSequence().forEach { line ->
                    if (kept >= AdBlockRuleLoader.MAX_REMOTE_RULES_PER_LIST) return@forEach
                    val t = line.trim()
                    if (t.isNotEmpty() &&
                        t.length <= 320 &&
                        !AdBlockRuleLoader.isCommentLine(t) &&
                        AdBlockRuleLoader.isSupportedRemoteRuleLine(t)
                    ) {
                        writer.write(t)
                        writer.newLine()
                        kept++
                    }
                }
            }
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            val ts = System.currentTimeMillis()
            AdBlockRuleLoader.writeLastSyncTimestamp(cacheDir, ts, 1)
            snapshotRef.set(CompiledSnapshot(AdBlockRuleLoader.buildFreshBuckets(context, cacheDir, includeDiskCache = true)))
            trimCaches()
            _filterUpdateState.value = FilterUpdateState(
                isUpdating = false,
                lastUpdatedMs = ts,
                statusText = "Offline cache ready"
            )
            true
        }.getOrDefault(false)
    }

    fun ruleCountFor(listId: String): Int = snapshotRef.get().buckets[listId]?.totalRules() ?: 0

    fun activeRuleCount(filterLists: List<FilterListConfig>): Int =
        filterLists.filter { it.enabled }.sumOf { ruleCountFor(it.id) }

    val totalRuleCount: Int
        get() = ALL_LIST_IDS.sumOf { ruleCountFor(it) }

    @Volatile
    private var cachedEnabledListsKey: List<FilterListConfig>? = null

    @Volatile
    private var cachedEnabledListsSet: Set<String> = ALL_LIST_IDS

    fun enabledSet(filterLists: List<FilterListConfig>): Set<String> {
        if (filterLists.isEmpty()) return ALL_LIST_IDS
        val prevKey = cachedEnabledListsKey
        if (prevKey === filterLists || prevKey == filterLists) return cachedEnabledListsSet
        val computed = filterLists.filter { it.enabled }.mapTo(hashSetOf()) { it.id }
        cachedEnabledListsSet = computed
        cachedEnabledListsKey = filterLists
        return computed
    }

    fun isSearchEngineHost(url: String): Boolean = AdBlockThreatDetector.isSearchEngineHost(url)

    fun isSearchClickRedirect(url: String): Boolean = AdBlockThreatDetector.isSearchClickRedirect(url)

    fun isCompatProtectedUrl(url: String): Boolean = AdBlockThreatDetector.isCompatProtectedUrl(url)

    fun stripTrackingParams(url: String, enabledLists: Set<String> = ALL_LIST_IDS): String {
        if (!enabledLists.contains(LIST_UBLOCK_PRIVACY)) return url
        val qIdx = url.indexOf('?')
        if (qIdx == -1) return url
        if (isSearchEngineHost(url) || isSearchClickRedirect(url)) return url

        val fragIdx = url.indexOf('#', qIdx)
        val base = url.substring(0, qIdx)
        val query = if (fragIdx == -1) url.substring(qIdx + 1) else url.substring(qIdx + 1, fragIdx)
        val fragment = if (fragIdx == -1) "" else url.substring(fragIdx)
        if (query.isBlank()) return url

        val privacyBucket = snapshotRef.get().buckets.getValue(LIST_UBLOCK_PRIVACY)
        val host = extractHost(url).orEmpty()
        val domainRemoveSet = if (host.isNotBlank() && privacyBucket.domainRemoveParams.isNotEmpty()) {
            buildSet {
                privacyBucket.domainRemoveParams.forEach { (dom, params) ->
                    if (host == dom || host.endsWith(".$dom")) addAll(params)
                }
            }
        } else emptySet()
        val domainExceptionSet = if (host.isNotBlank() && privacyBucket.domainRemoveParamExceptions.isNotEmpty()) {
            buildSet {
                privacyBucket.domainRemoveParamExceptions.forEach { (dom, params) ->
                    if (host == dom || host.endsWith(".$dom")) addAll(params)
                }
            }
        } else emptySet()

        val globalRemoveSet = privacyBucket.removeParams
        val globalExceptionSet = privacyBucket.removeParamExceptions
        val parts = query.split('&')
        val kept = parts.filter { part ->
            val key = part.substringBefore('=').lowercase()
            if (key.isEmpty()) return@filter false
            if (globalExceptionSet.contains(key) || domainExceptionSet.contains(key)) return@filter true
            if (domainRemoveSet.contains(key)) return@filter false
            if (AdBlockThreatDetector.PROTECTED_FUNCTIONAL_QUERY_PARAMS.contains(key)) return@filter true
            !globalRemoveSet.contains(key) && !key.startsWith("utm_")
        }
        if (kept.size == parts.size) return url
        return if (kept.isEmpty()) base + fragment else "$base?${kept.joinToString("&")}$fragment"
    }

    fun evaluateRequest(
        requestUrl: String,
        pageHost: String?,
        adBlockingEnabled: Boolean,
        siteDisabled: Boolean,
        allowedSites: List<String>,
        enabledLists: Set<String> = ALL_LIST_IDS,
        isMainFrame: Boolean = false,
        resourceType: ResourceType = if (isMainFrame) ResourceType.DOCUMENT else ResourceType.OTHER,
        protectionMode: ProtectionMode = ProtectionMode.STANDARD
    ): BlockVerdict {
        if (protectionMode == ProtectionMode.DISABLED || !adBlockingEnabled || siteDisabled) {
            return BlockVerdict.ALLOW
        }
        if (isAllowedSite(pageHost, allowedSites)) return BlockVerdict.ALLOW

        val lower = requestUrl.lowercase()
        val pathOnly = lower.substringBefore('?')
        val hasExplicitAdEndpoint = lower.contains("/pagead/") || lower.contains("/aclk?") ||
            lower.contains("googlesyndication") || lower.contains("doubleclick") ||
            lower.contains("imasdk.googleapis.com") || lower.contains("adservice.google.") ||
            lower.contains("vast_tag=") || lower.contains("/vast") || lower.contains("/vmap")

        if (!hasExplicitAdEndpoint && AdBlockThreatDetector.hasExtension(pathOnly, AdBlockThreatDetector.MEDIA_SAFE_EXTENSIONS)) {
            return BlockVerdict.ALLOW
        }
        if (!hasExplicitAdEndpoint && resourceType == ResourceType.MEDIA) {
            return BlockVerdict.ALLOW
        }

        val host = extractHost(requestUrl) ?: return BlockVerdict.ALLOW
        if (!hasExplicitAdEndpoint && AdBlockThreatDetector.isLikelyVideoStreamOrPlayerEmbed(lower, pathOnly, resourceType)) {
            val streamHostUnsafe = isKnownExplicitAdHostInBuckets(host)
            if (!streamHostUnsafe) return BlockVerdict.ALLOW
        }

        if (!hasExplicitAdEndpoint && isCompatProtectedUrl(requestUrl)) {
            return BlockVerdict.ALLOW
        }

        val normalizedPageHost = pageHost?.lowercase()?.removePrefix("www.") ?: ""
        val pageBase = if (normalizedPageHost.isNotBlank()) extractBaseDomain(normalizedPageHost) else ""
        val listMask = computeListMask(enabledLists)

        val cacheKey = buildString(lower.length + 32) {
            append(protectionMode.ordinal).append('|')
            append(listMask).append('|')
            append(pageBase).append('|')
            append(resourceType.ordinal).append('|')
            append(isMainFrame).append('|')
            append(lower)
        }
        synchronized(verdictCacheLock) {
            verdictCache[cacheKey]?.let { return it }
        }

        val verdict = evaluateRequestUncached(
            requestUrl = requestUrl,
            lower = lower,
            host = host,
            normalizedPageHost = normalizedPageHost,
            enabledLists = enabledLists,
            isMainFrame = isMainFrame,
            resourceType = resourceType,
            hasExplicitAdEndpoint = hasExplicitAdEndpoint,
            protectionMode = protectionMode
        )

        synchronized(verdictCacheLock) {
            verdictCache[cacheKey] = verdict
        }
        return verdict
    }

    private fun computeListMask(enabledLists: Set<String>): Int {
        var mask = 0
        val ordered = AdBlockRuleLoader.ORDERED_LIST_IDS
        for (i in ordered.indices) {
            if (enabledLists.contains(ordered[i])) mask = mask or (1 shl i)
        }
        return mask
    }

    private fun isKnownExplicitAdHostInBuckets(host: String): Boolean {
        val buckets = snapshotRef.get().buckets
        for (listId in AD_EXPLICIT_HOST_CHECK_LISTS) {
            val b = buckets[listId] ?: continue
            if (AdBlockThreatDetector.matchesDomainSet(host, b.domains) ||
                AdBlockThreatDetector.matchesDomainSet(host, b.thirdPartyDomains)
            ) {
                return true
            }
        }
        return false
    }

    private fun evaluateRequestUncached(
        requestUrl: String,
        lower: String,
        host: String,
        normalizedPageHost: String,
        enabledLists: Set<String>,
        isMainFrame: Boolean,
        resourceType: ResourceType,
        hasExplicitAdEndpoint: Boolean,
        protectionMode: ProtectionMode
    ): BlockVerdict {
        val buckets = snapshotRef.get().buckets
        val isThirdParty = normalizedPageHost.isNotBlank() &&
            extractBaseDomain(host) != extractBaseDomain(normalizedPageHost)

        if (!hasExplicitAdEndpoint) {
            var maxExceptionDomainLen = -1
            var matchedExceptionUrlRule = false
            for (listId in enabledLists) {
                val b = buckets[listId] ?: continue
                val excLen = AdBlockThreatDetector.longestMatchingDomainLength(host, b.exceptionDomains)
                if (excLen > maxExceptionDomainLen) maxExceptionDomainLen = excLen
                if (!matchedExceptionUrlRule && b.exceptionUrlRules.any {
                        matchesUrlPatternRule(it, lower, host, normalizedPageHost, isThirdParty, isPopup = false, resourceType = resourceType)
                    }
                ) {
                    matchedExceptionUrlRule = true
                }
            }
            if (matchedExceptionUrlRule) return BlockVerdict.ALLOW
            if (maxExceptionDomainLen >= 0) {
                val maxBlockDomainLen = maxSpecificBlockDomainLength(
                    buckets = buckets,
                    enabledLists = enabledLists,
                    host = host,
                    isThirdParty = isThirdParty,
                    isPopup = isMainFrame,
                    resourceType = resourceType
                )
                // Only let exception win if it is at least as specific as the matching block rule.
                if (maxExceptionDomainLen >= maxBlockDomainLen) {
                    return BlockVerdict.ALLOW
                }
            }
        }

        if (enabledLists.contains(LIST_UBLOCK_BADWARE)) {
            val match = matchBucketVerdict(
                bucket = buckets.getValue(LIST_UBLOCK_BADWARE),
                lowerUrl = lower,
                host = host,
                pageHost = normalizedPageHost,
                isThirdParty = isThirdParty,
                isPopup = isMainFrame,
                resourceType = resourceType
            )
            if (match != null) return match
        }

        if (enabledLists.contains(LIST_UBLOCK_FILTERS)) {
            val match = matchBucketVerdict(
                bucket = buckets.getValue(LIST_UBLOCK_FILTERS),
                lowerUrl = lower,
                host = host,
                pageHost = normalizedPageHost,
                isThirdParty = isThirdParty,
                isPopup = isMainFrame,
                resourceType = resourceType
            )
            if (match != null) return match
        }

        if (enabledLists.contains(LIST_EASYLIST) &&
            matchesBucket(buckets.getValue(LIST_EASYLIST), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)
        ) return BlockVerdict.BLOCK_AD

        if (enabledLists.contains(LIST_ADGUARD_MOBILE) &&
            matchesBucket(buckets.getValue(LIST_ADGUARD_MOBILE), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)
        ) return BlockVerdict.BLOCK_AD

        if (enabledLists.contains(LIST_EASYPRIVACY) &&
            matchesBucket(buckets.getValue(LIST_EASYPRIVACY), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)
        ) return BlockVerdict.BLOCK_TRACKER

        if (enabledLists.contains(LIST_UBLOCK_PRIVACY) &&
            matchesBucket(buckets.getValue(LIST_UBLOCK_PRIVACY), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)
        ) return BlockVerdict.BLOCK_TRACKER

        if (enabledLists.contains(LIST_HAGEZI_PRO) &&
            matchesBucket(buckets.getValue(LIST_HAGEZI_PRO), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)
        ) return BlockVerdict.BLOCK_TRACKER

        if (enabledLists.contains(LIST_PETER_LOWE) &&
            matchesBucket(buckets.getValue(LIST_PETER_LOWE), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)
        ) return BlockVerdict.BLOCK_AD

        if (enabledLists.contains(LIST_UBLOCK_ANNOYANCES) &&
            matchesBucket(buckets.getValue(LIST_UBLOCK_ANNOYANCES), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)
        ) return BlockVerdict.BLOCK_AD

        val heuristicTypes = if (protectionMode == ProtectionMode.STRICT) {
            resourceType == ResourceType.SCRIPT || resourceType == ResourceType.SUBDOCUMENT ||
                resourceType == ResourceType.DOCUMENT || resourceType == ResourceType.XHR
        } else {
            resourceType == ResourceType.SCRIPT || resourceType == ResourceType.SUBDOCUMENT ||
                resourceType == ResourceType.DOCUMENT
        }

        val pathOnly = lower.substringBefore('?')
        val skipHeuristicForPlayerOrStream = AdBlockThreatDetector.isLikelyVideoStreamOrPlayerEmbed(lower, pathOnly, resourceType)
        if (isThirdParty && heuristicTypes && !skipHeuristicForPlayerOrStream &&
            (enabledLists.contains(LIST_UBLOCK_FILTERS) || enabledLists.contains(LIST_UBLOCK_BADWARE))
        ) {
            val threat = assessThreat(
                targetUrl = requestUrl,
                pageUrl = if (normalizedPageHost.isNotBlank()) "https://$normalizedPageHost/" else null,
                enabledLists = enabledLists
            )
            val hasAdAttribution = AdBlockThreatDetector.AD_ATTRIB_PARAMS.any { p -> lower.contains("$p=") }
            val threshold = when {
                resourceType == ResourceType.SUBDOCUMENT -> 85
                resourceType == ResourceType.XHR && !hasAdAttribution -> 75
                protectionMode == ProtectionMode.STRICT -> 45
                else -> 70
            }
            if (threat.score >= threshold) {
                return BlockVerdict.BLOCK_POPUP
            }
        }

        return BlockVerdict.ALLOW
    }

    fun evaluateNavigation(
        targetUrl: String,
        pageUrl: String?,
        isNewWindow: Boolean,
        hasGesture: Boolean,
        adBlockingEnabled: Boolean,
        siteDisabled: Boolean,
        allowedSites: List<String>,
        popupPolicy: PopupPolicy,
        enabledLists: Set<String> = ALL_LIST_IDS,
        protectionMode: ProtectionMode = ProtectionMode.STANDARD
    ): NavigationVerdict {
        if (targetUrl.isBlank()) return NavigationVerdict.ALLOW
        if (protectionMode == ProtectionMode.DISABLED || !adBlockingEnabled || siteDisabled) {
            return NavigationVerdict.ALLOW
        }

        val lower = targetUrl.lowercase()
        val pathOnly = lower.substringBefore('?')
        if (AdBlockThreatDetector.hasExtension(pathOnly, AdBlockThreatDetector.MEDIA_SAFE_EXTENSIONS)) {
            return NavigationVerdict.ALLOW
        }
        if (isSearchEngineHost(targetUrl) && !lower.contains("/aclk?")) return NavigationVerdict.ALLOW

        val pageHost = extractHost(pageUrl.orEmpty())
        if (isAllowedSite(pageHost, allowedSites)) return NavigationVerdict.ALLOW

        val hasExplicitAdEndpoint = lower.contains("/pagead/") || lower.contains("/aclk?") ||
            lower.contains("googlesyndication") || lower.contains("doubleclick") ||
            lower.contains("imasdk.googleapis.com") || lower.contains("adservice.google.")
        if (!hasExplicitAdEndpoint && isCompatProtectedUrl(targetUrl)) {
            return NavigationVerdict.ALLOW
        }

        val buckets = snapshotRef.get().buckets
        val host = extractHost(targetUrl) ?: ""
        val normalizedPageHost = pageHost?.lowercase()?.removePrefix("www.") ?: ""
        val isThirdParty = normalizedPageHost.isNotBlank() && host.isNotBlank() &&
            extractBaseDomain(host) != extractBaseDomain(normalizedPageHost)

        val exempted = !hasExplicitAdEndpoint && host.isNotBlank() && enabledLists.any { listId ->
            val b = buckets[listId] ?: return@any false
            matchesExceptions(b, lower, host, normalizedPageHost, isThirdParty, isPopup = isNewWindow, resourceType = ResourceType.DOCUMENT)
        }

        if (!exempted && host.isNotBlank()) {
            val matchedAdOrBadware = NAV_FILTER_LISTS.any { listId ->
                enabledLists.contains(listId) &&
                    matchesBucket(
                        bucket = buckets.getValue(listId),
                        lowerUrl = lower,
                        host = host,
                        pageHost = normalizedPageHost,
                        isThirdParty = isThirdParty,
                        isPopup = isNewWindow,
                        resourceType = ResourceType.DOCUMENT
                    )
            }
            val threatThreshold = if (protectionMode == ProtectionMode.STRICT) 45 else 70
            val suspiciousTds = isThirdParty &&
                (enabledLists.contains(LIST_UBLOCK_FILTERS) || enabledLists.contains(LIST_UBLOCK_BADWARE)) &&
                assessThreat(targetUrl, pageUrl, enabledLists).score >= threatThreshold

            if (matchedAdOrBadware || suspiciousTds) {
                return if (isNewWindow &&
                    protectionMode != ProtectionMode.STRICT &&
                    popupPolicy == PopupPolicy.ALWAYS_ALLOW &&
                    !enabledLists.contains(LIST_UBLOCK_BADWARE)
                ) {
                    NavigationVerdict.ALLOW
                } else {
                    NavigationVerdict.BLOCK
                }
            }
        }

        if (protectionMode == ProtectionMode.STRICT && !isNewWindow && !hasGesture && isThirdParty &&
            !AdBlockThreatDetector.hasExtension(pathOnly, AdBlockThreatDetector.DOWNLOAD_SAFE_EXTENSIONS) &&
            assessThreat(targetUrl, pageUrl, enabledLists).score >= 30
        ) {
            return NavigationVerdict.BLOCK
        }

        if (isNewWindow) {
            if (hasGesture) return NavigationVerdict.ALLOW
            if (protectionMode == ProtectionMode.STRICT && popupPolicy != PopupPolicy.ALWAYS_ALLOW) {
                return NavigationVerdict.BLOCK
            }
            return when (popupPolicy) {
                PopupPolicy.ALWAYS_ALLOW -> NavigationVerdict.ALLOW
                PopupPolicy.ALWAYS_BLOCK -> NavigationVerdict.BLOCK
                PopupPolicy.ASK_ME -> NavigationVerdict.ASK
            }
        }

        return NavigationVerdict.ALLOW
    }

    fun assessThreat(
        targetUrl: String,
        pageUrl: String?,
        enabledLists: Set<String> = ALL_LIST_IDS
    ): ThreatAssessment {
        if (targetUrl.isBlank()) return ThreatAssessment(0)
        val lower = targetUrl.lowercase()
        val pathOnly = lower.substringBefore('?')
        if (AdBlockThreatDetector.hasExtension(pathOnly, AdBlockThreatDetector.MEDIA_SAFE_EXTENSIONS)) {
            return ThreatAssessment(0)
        }
        if (isSearchEngineHost(targetUrl) || isSearchClickRedirect(targetUrl)) return ThreatAssessment(0)
        if (isCompatProtectedUrl(targetUrl)) return ThreatAssessment(0)

        val uri = runCatching { URI(targetUrl) }.getOrNull() ?: return ThreatAssessment(0)
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return ThreatAssessment(0)
        val pageHost = extractHost(pageUrl.orEmpty())
        val isThirdParty = pageHost.isNullOrBlank() || extractBaseDomain(host) != extractBaseDomain(pageHost)
        if (!isThirdParty) return ThreatAssessment(0)

        var score = 0
        val reasons = mutableListOf<String>()
        val labels = host.split('.').filter { it.isNotBlank() }
        val tld = labels.lastOrNull().orEmpty()
        val sld = if (labels.size >= 2) labels[labels.size - 2] else host

        val isDgaLikeLabel = AdBlockThreatDetector.isDgaLikeHostnameLabel(sld) ||
            labels.dropLast(1).any { AdBlockThreatDetector.isDgaLikeHostnameLabel(it) && host.endsWith(".cloudfront.net") }
        if (AdBlockThreatDetector.DISPOSABLE_AD_TLDS.contains(tld) && isDgaLikeLabel) {
            score += 45
            reasons += "rotating_dga_tld"
        } else if (host.endsWith(".cloudfront.net") && AdBlockThreatDetector.isDgaLikeHostnameLabel(labels.firstOrNull().orEmpty())) {
            score += 40
            reasons += "rotating_cdn_loader"
        }

        val rawQuery = uri.rawQuery.orEmpty()
        val queryPairs = if (rawQuery.isNotBlank()) rawQuery.split('&') else emptyList()
        var adParamCount = 0
        var candidateUnwrapped: String? = null

        for (pair in queryPairs) {
            val k = pair.substringBefore('=').lowercase()
            val v = pair.substringAfter('=', "")
            if (AdBlockThreatDetector.AD_ATTRIB_PARAMS.contains(k) || k.startsWith("subid")) {
                adParamCount++
            }
            if (candidateUnwrapped == null && AdBlockThreatDetector.REDIRECT_TARGET_PARAMS.contains(k) && v.isNotBlank()) {
                val decoded = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                    candidateUnwrapped = stripTrackingParams(decoded, enabledLists)
                }
            }
        }
        if (adParamCount >= 2) {
            score += 55
            reasons += "ad_param_cluster($adParamCount)"
        } else if (adParamCount == 1) {
            score += 30
            reasons += "ad_attrib_param"
        }

        val urlPath = uri.path.orEmpty()
        if (AdBlockThreatDetector.TDS_PATH_REGEX.matches(urlPath) &&
            (rawQuery.isNotBlank() || AdBlockThreatDetector.DISPOSABLE_AD_TLDS.contains(tld))
        ) {
            score += 40
            reasons += "tds_redirect_path"
        }

        if (AdBlockThreatDetector.DISPOSABLE_AD_TLDS.contains(tld) &&
            AdBlockThreatDetector.HEX_PAYLOAD_PATH_REGEX.containsMatchIn(urlPath)
        ) {
            score += 40
            reasons += "hex_payload_path"
        }

        val safeUnwrapped = candidateUnwrapped?.takeIf { inner ->
            val innerHost = extractHost(inner) ?: return@takeIf false
            extractBaseDomain(innerHost) != extractBaseDomain(host) &&
                evaluateRequest(
                    requestUrl = inner,
                    pageHost = pageHost,
                    adBlockingEnabled = true,
                    siteDisabled = false,
                    allowedSites = emptyList(),
                    enabledLists = enabledLists,
                    isMainFrame = true,
                    resourceType = ResourceType.DOCUMENT
                ) == BlockVerdict.ALLOW
        }

        return ThreatAssessment(score = score, reasons = reasons, unwrappedUrl = safeUnwrapped)
    }

    fun unwrapRedirectTarget(url: String, enabledLists: Set<String> = ALL_LIST_IDS): String? {
        if (url.isBlank()) return null
        if (isSearchEngineHost(url) || isSearchClickRedirect(url)) return null
        if (isCompatProtectedUrl(url)) return null
        val assessment = assessThreat(url, null, enabledLists)
        if (assessment.unwrappedUrl != null && (assessment.score >= 30 || isPopupOrAdNavigation(url, enabledLists))) {
            return assessment.unwrappedUrl
        }
        return null
    }

    fun unwrapSearchClickUrl(url: String): String? = AdBlockThreatDetector.unwrapSearchClickUrl(url)

    @Synchronized
    fun recordAndCheckRapidRedirectChain(
        tabId: String,
        fromUrl: String?,
        toUrl: String,
        hasExplicitLinkTap: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        isServerRedirect: Boolean = false,
        threatScore: Int = 0
    ): Boolean {
        if (toUrl.isBlank() || isSearchEngineHost(toUrl) || isSearchClickRedirect(toUrl)) return false
        if (isCompatProtectedUrl(toUrl)) return false
        val toHost = extractHost(toUrl) ?: return false
        val toBase = extractBaseDomain(toHost)
        val fromBase = extractHost(fromUrl.orEmpty())?.let(::extractBaseDomain)

        val history = tabHopHistory.getOrPut(tabId) { ArrayDeque() }
        while (history.isNotEmpty() && nowMs - history.first().tsMs > 2500L) {
            history.removeFirst()
        }

        if (hasExplicitLinkTap) {
            tabExplicitTapTs[tabId] = nowMs
            history.clear()
            history.addLast(HopRecord(toBase, nowMs))
            return false
        }

        if (fromBase != null && fromBase == toBase) {
            return false
        }

        val lastBase = history.lastOrNull()?.baseDomain
        if (lastBase != toBase) {
            history.addLast(HopRecord(toBase, nowMs))
        }
        val distinctDomainsInWindow = history.mapTo(hashSetOf()) { it.baseDomain }.size
        if (distinctDomainsInWindow >= 3) return true
        val recentExplicitTap = (nowMs - (tabExplicitTapTs[tabId] ?: Long.MIN_VALUE)) in 0L..2000L
        if (distinctDomainsInWindow >= 2 && (threatScore >= 25 || (isServerRedirect && !recentExplicitTap))) {
            val span = nowMs - history.first().tsMs
            if (span <= 1500L) return true
        }
        return false
    }

    @Synchronized
    fun clearTabState(tabId: String) {
        tabHopHistory.remove(tabId)
        tabExplicitTapTs.remove(tabId)
    }

    fun isPopupOrAdNavigation(
        url: String,
        enabledLists: Set<String> = ALL_LIST_IDS,
        pageHost: String? = null
    ): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase()
        val pathOnly = lower.substringBefore('?')
        if (AdBlockThreatDetector.hasExtension(pathOnly, AdBlockThreatDetector.MEDIA_SAFE_EXTENSIONS)) return false
        if (isSearchEngineHost(url) && !lower.contains("/aclk?")) return false
        if (isCompatProtectedUrl(url)) return false

        val buckets = snapshotRef.get().buckets
        val host = extractHost(url) ?: return false
        val normalizedPageHost = pageHost?.lowercase()?.removePrefix("www.") ?: ""
        val isThirdParty = normalizedPageHost.isNotBlank() &&
            extractBaseDomain(host) != extractBaseDomain(normalizedPageHost)

        val hasExplicitAdEndpoint = lower.contains("/aclk?") || lower.contains("/pagead/")
        if (!hasExplicitAdEndpoint) {
            for (listId in enabledLists) {
                val b = buckets[listId] ?: continue
                if (matchesExceptions(b, lower, host, normalizedPageHost, isThirdParty, isPopup = true, resourceType = ResourceType.DOCUMENT)) {
                    return false
                }
            }
        }

        return NAV_FILTER_LISTS.any { listId ->
            enabledLists.contains(listId) &&
                matchesBucket(
                    bucket = buckets.getValue(listId),
                    lowerUrl = lower,
                    host = host,
                    pageHost = normalizedPageHost,
                    isThirdParty = isThirdParty,
                    isPopup = true,
                    resourceType = ResourceType.DOCUMENT
                )
        }
    }

    fun cosmeticCssFor(
        pageHost: String?,
        enabledLists: Set<String>,
        protectionMode: ProtectionMode = ProtectionMode.STANDARD
    ): String {
        if (protectionMode == ProtectionMode.DISABLED) return ""
        val normalizedHost = pageHost?.lowercase()?.removePrefix("www.") ?: ""
        val listMask = computeListMask(enabledLists)
        val cacheKey = "$normalizedHost|$listMask|${protectionMode.ordinal}"
        synchronized(cosmeticCacheLock) {
            cosmeticCssCache[cacheKey]?.let { return it }
        }

        val buckets = snapshotRef.get().buckets
        val selectors = linkedSetOf<String>()
        val exceptions = hashSetOf<String>()
        var genericCosmeticsDisabled = false

        for (listId in enabledLists) {
            val b = buckets[listId] ?: continue
            exceptions.addAll(b.cosmeticExceptions)
            if (normalizedHost.isNotBlank() && b.cosmeticExceptionHosts.isNotEmpty() &&
                AdBlockThreatDetector.matchesDomainSet(normalizedHost, b.cosmeticExceptionHosts)
            ) {
                genericCosmeticsDisabled = true
            }
            if (normalizedHost.isNotBlank() && b.cosmeticDomainExceptions.isNotEmpty()) {
                b.cosmeticDomainExceptions.forEach { (dom, excSels) ->
                    if (normalizedHost == dom || normalizedHost.endsWith(".$dom")) {
                        exceptions.addAll(excSels)
                    }
                }
            }
        }

        val normalizedExceptions = exceptions.mapTo(hashSetOf()) { it.trim().lowercase() }

        fun isExcludedOnHost(bucket: FilterBucket, selector: String): Boolean {
            if (exceptions.contains(selector) || normalizedExceptions.contains(selector.trim().lowercase())) return true
            if (normalizedHost.isNotBlank()) {
                val negated = bucket.cosmeticNegatedSelectors[selector]
                if (negated != null && AdBlockThreatDetector.matchesDomainSet(normalizedHost, negated)) return true
            }
            return false
        }

        if (normalizedHost.isNotBlank()) {
            COSMETIC_LISTS.forEach { listId ->
                if (!enabledLists.contains(listId)) return@forEach
                val b = buckets.getValue(listId)
                b.domainCosmetics.forEach { (dom, domSels) ->
                    if (normalizedHost == dom || normalizedHost.endsWith(".$dom")) {
                        domSels.forEach { sel ->
                            if (!isExcludedOnHost(b, sel)) selectors.add(sel)
                        }
                    }
                }
            }
        }
        if (!genericCosmeticsDisabled) {
            COSMETIC_LISTS.forEach { listId ->
                if (!enabledLists.contains(listId)) return@forEach
                val b = buckets.getValue(listId)
                b.cosmeticSelectors.forEach { sel ->
                    if (!isExcludedOnHost(b, sel)) selectors.add(sel)
                }
            }
        }

        val safeSelectors = selectors
            .asSequence()
            .filter { sel ->
                val lowerSel = sel.lowercase()
                lowerSel != "a[ping]" &&
                    lowerSel != "[data-zone]" &&
                    lowerSel != ".pum-overlay" &&
                    lowerSel != ".popup-maker" &&
                    lowerSel != "iframe[src*=\"pop\"]" &&
                    !lowerSel.contains("[class*=\"ad-") &&
                    !lowerSel.contains("[class*=\"ad_") &&
                    !lowerSel.contains("[id*=\"ad-") &&
                    !lowerSel.contains("[id*=\"exo-\"]") &&
                    !lowerSel.contains("[onclick") &&
                    !lowerSel.contains("[data-href") &&
                    !lowerSel.contains("[data-link") &&
                    !lowerSel.contains("[data-url") &&
                    !lowerSel.contains("[role=\"button\"") &&
                    !lowerSel.contains("[role='button'") &&
                    !lowerSel.contains("[class*=\"download") &&
                    !lowerSel.contains("[class*=\"button") &&
                    !lowerSel.contains("[id*=\"download") &&
                    !lowerSel.contains("[id*=\"button") &&
                    !lowerSel.contains("wpsafe") &&
                    !lowerSel.contains("safelink") &&
                    !lowerSel.contains("countdown") &&
                    !lowerSel.contains("recaptcha") &&
                    !lowerSel.contains("hcaptcha") &&
                    !lowerSel.contains("turnstile")
            }
            .take(1500)
            .toList()

        val result = if (safeSelectors.isEmpty()) {
            ""
        } else {
            safeSelectors.joinToString(", ") +
                " { display: none !important; visibility: hidden !important; width: 0 !important; height: 0 !important; min-height: 0 !important; max-height: 0 !important; margin: 0 !important; padding: 0 !important; border: 0 !important; overflow: hidden !important; pointer-events: none !important; }"
        }

        synchronized(cosmeticCacheLock) {
            cosmeticCssCache[cacheKey] = result
        }
        return result
    }

    fun buildCosmeticScript(
        pageHost: String?,
        enabledLists: Set<String>,
        protectionMode: ProtectionMode = ProtectionMode.STANDARD
    ): String {
        val css = cosmeticCssFor(pageHost, enabledLists, protectionMode)
        if (css.isBlank()) return COSMETIC_ADBLOCK_JS
        val escapedCss = css
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", " ")
        return COSMETIC_ADBLOCK_JS.replace("__UDM_DYNAMIC_COSMETIC_CSS__", escapedCss)
    }

    private fun isAllowedSite(pageHost: String?, allowedSites: List<String>): Boolean {
        val normalizedPageHost = pageHost?.lowercase()?.removePrefix("www.") ?: ""
        if (normalizedPageHost.isBlank()) return false
        return allowedSites.any {
            val clean = it.lowercase().removePrefix("www.")
            normalizedPageHost == clean || normalizedPageHost.endsWith(".$clean")
        }
    }

    private fun matchesExceptions(
        bucket: FilterBucket,
        lowerUrl: String,
        host: String,
        pageHost: String,
        isThirdParty: Boolean,
        isPopup: Boolean,
        resourceType: ResourceType
    ): Boolean {
        if (AdBlockThreatDetector.matchesDomainSet(host, bucket.exceptionDomains)) return true
        return bucket.exceptionUrlRules.any {
            matchesUrlPatternRule(it, lowerUrl, host, pageHost, isThirdParty, isPopup, resourceType)
        }
    }

    private fun maxSpecificBlockDomainLength(
        buckets: Map<String, FilterBucket>,
        enabledLists: Set<String>,
        host: String,
        isThirdParty: Boolean,
        isPopup: Boolean,
        resourceType: ResourceType
    ): Int {
        var best = -1
        for (listId in BLOCKING_LIST_IDS) {
            if (!enabledLists.contains(listId)) continue
            val b = buckets[listId] ?: continue
            best = maxOf(best, AdBlockThreatDetector.longestMatchingDomainLength(host, b.domains))
            if (isThirdParty) {
                best = maxOf(best, AdBlockThreatDetector.longestMatchingDomainLength(host, b.thirdPartyDomains))
            }
            if (isPopup || resourceType == ResourceType.DOCUMENT) {
                best = maxOf(best, AdBlockThreatDetector.longestMatchingDomainLength(host, b.documentDomains))
            }
            if (isPopup) {
                best = maxOf(best, AdBlockThreatDetector.longestMatchingDomainLength(host, b.popupDomains))
                if (isThirdParty) {
                    best = maxOf(best, AdBlockThreatDetector.longestMatchingDomainLength(host, b.thirdPartyPopupDomains))
                }
            }
        }
        return best
    }

    private fun matchBucketVerdict(
        bucket: FilterBucket,
        lowerUrl: String,
        host: String,
        pageHost: String,
        isThirdParty: Boolean,
        isPopup: Boolean,
        resourceType: ResourceType
    ): BlockVerdict? {
        if (isPopup && AdBlockThreatDetector.matchesDomainSet(host, bucket.popupDomains)) {
            return BlockVerdict.BLOCK_POPUP
        }
        if (isPopup && isThirdParty && AdBlockThreatDetector.matchesDomainSet(host, bucket.thirdPartyPopupDomains)) {
            return BlockVerdict.BLOCK_POPUP
        }
        if ((isPopup || resourceType == ResourceType.DOCUMENT) &&
            AdBlockThreatDetector.matchesDomainSet(host, bucket.documentDomains)
        ) {
            return BlockVerdict.BLOCK_POPUP
        }
        if (AdBlockThreatDetector.matchesDomainSet(host, bucket.domains)) {
            return if (isPopup || resourceType == ResourceType.DOCUMENT) BlockVerdict.BLOCK_POPUP else BlockVerdict.BLOCK_AD
        }
        if (isThirdParty && AdBlockThreatDetector.matchesDomainSet(host, bucket.thirdPartyDomains)) {
            return if (isPopup || resourceType == ResourceType.DOCUMENT) BlockVerdict.BLOCK_POPUP else BlockVerdict.BLOCK_AD
        }
        val matchedRule = bucket.urlRules.firstOrNull {
            matchesUrlPatternRule(it, lowerUrl, host, pageHost, isThirdParty, isPopup, resourceType)
        } ?: return null
        return if (isPopup && matchedRule.popupAllowed) BlockVerdict.BLOCK_POPUP
        else if (isPopup || resourceType == ResourceType.DOCUMENT) BlockVerdict.BLOCK_POPUP
        else if (matchedRule.popupAllowed && !matchedRule.allowedTypes.any { it != ResourceType.DOCUMENT }) BlockVerdict.BLOCK_POPUP
        else BlockVerdict.BLOCK_AD
    }

    private fun matchesBucket(
        bucket: FilterBucket,
        lowerUrl: String,
        host: String,
        pageHost: String,
        isThirdParty: Boolean,
        isPopup: Boolean,
        resourceType: ResourceType
    ): Boolean {
        if (AdBlockThreatDetector.matchesDomainSet(host, bucket.domains)) return true
        if (isThirdParty && AdBlockThreatDetector.matchesDomainSet(host, bucket.thirdPartyDomains)) return true
        if ((isPopup || resourceType == ResourceType.DOCUMENT) &&
            AdBlockThreatDetector.matchesDomainSet(host, bucket.documentDomains)
        ) return true
        if (isPopup && AdBlockThreatDetector.matchesDomainSet(host, bucket.popupDomains)) return true
        if (isPopup && isThirdParty && AdBlockThreatDetector.matchesDomainSet(host, bucket.thirdPartyPopupDomains)) return true
        return bucket.urlRules.any {
            matchesUrlPatternRule(it, lowerUrl, host, pageHost, isThirdParty, isPopup, resourceType)
        }
    }

    private fun matchesUrlPatternRule(
        rule: UrlPatternRule,
        lowerUrl: String,
        host: String,
        pageHost: String,
        isThirdParty: Boolean,
        isPopup: Boolean,
        resourceType: ResourceType
    ): Boolean {
        if (rule.thirdPartyOnly && !isThirdParty) return false
        if (rule.firstPartyOnly && isThirdParty) return false
        if (rule.excludedTypes.contains(resourceType)) return false

        val hasTypeConstraint = rule.popupAllowed || rule.allowedTypes.isNotEmpty()
        if (hasTypeConstraint) {
            val typeMatched = (rule.popupAllowed && isPopup) ||
                rule.allowedTypes.contains(resourceType)
            if (!typeMatched) return false
        }

        if (rule.domainsInclude.isNotEmpty() && !AdBlockThreatDetector.matchesDomainSet(pageHost, rule.domainsInclude)) {
            return false
        }
        if (rule.domainsExclude.isNotEmpty() && AdBlockThreatDetector.matchesDomainSet(pageHost, rule.domainsExclude)) {
            return false
        }

        rule.hostRule?.let { h ->
            return host == h || host.endsWith(".$h")
        }
        rule.literalHint?.let { hint ->
            if (!lowerUrl.contains(hint)) return false
        }
        val regex = rule.regex
        if (regex != null) {
            return regex.containsMatchIn(lowerUrl)
        }
        return lowerUrl.contains(rule.pattern)
    }

    fun isCrossDomainRedirect(fromUrl: String?, toUrl: String): Boolean {
        if (fromUrl.isNullOrBlank()) return false
        val fromHost = extractBaseDomain(extractHost(fromUrl) ?: return false)
        val toHost = extractBaseDomain(extractHost(toUrl) ?: return false)
        return fromHost != toHost
    }

    fun extractHost(url: String): String? = AdBlockThreatDetector.extractHost(url)

    fun extractBaseDomain(host: String): String = AdBlockThreatDetector.extractBaseDomain(host)

    companion object {
        const val LIST_EASYLIST = "easylist"
        const val LIST_UBLOCK_FILTERS = "ublock_filters"
        const val LIST_EASYPRIVACY = "easyprivacy"
        const val LIST_UBLOCK_PRIVACY = "ublock_privacy"
        const val LIST_UBLOCK_BADWARE = "ublock_badware"
        const val LIST_UBLOCK_UNBREAK = "ublock_unbreak"
        const val LIST_UBLOCK_QUICKFIXES = "ublock_quickfixes"
        const val LIST_HAGEZI_PRO = "hagezi_pro"
        const val LIST_ADGUARD_MOBILE = "adguard_mobile"
        const val LIST_PETER_LOWE = "peter_lowe"
        const val LIST_UBLOCK_ANNOYANCES = "ublock_annoyances"

        private const val MAX_VERDICT_CACHE_ENTRIES = 4096
        private const val MAX_COSMETIC_CACHE_ENTRIES = 64

        private val AD_EXPLICIT_HOST_CHECK_LISTS = listOf(
            LIST_UBLOCK_BADWARE,
            LIST_UBLOCK_FILTERS,
            LIST_EASYLIST,
            LIST_ADGUARD_MOBILE
        )
        private val NAV_FILTER_LISTS = listOf(
            LIST_UBLOCK_BADWARE,
            LIST_UBLOCK_FILTERS,
            LIST_EASYLIST,
            LIST_ADGUARD_MOBILE,
            LIST_PETER_LOWE
        )
        private val BLOCKING_LIST_IDS = listOf(
            LIST_UBLOCK_BADWARE,
            LIST_UBLOCK_FILTERS,
            LIST_EASYLIST,
            LIST_ADGUARD_MOBILE,
            LIST_EASYPRIVACY,
            LIST_UBLOCK_PRIVACY,
            LIST_HAGEZI_PRO,
            LIST_PETER_LOWE,
            LIST_UBLOCK_ANNOYANCES
        )
        private val COSMETIC_LISTS = listOf(
            LIST_EASYLIST,
            LIST_UBLOCK_FILTERS,
            LIST_ADGUARD_MOBILE,
            LIST_UBLOCK_ANNOYANCES
        )

        val ALL_LIST_IDS: Set<String> = AdBlockRuleLoader.ALL_LIST_IDS

        fun inferResourceType(url: String, headers: Map<String, String>?, isMainFrame: Boolean): ResourceType =
            AdBlockThreatDetector.inferResourceType(url, headers, isMainFrame)

        const val EARLY_SHIELD_JS = AdBlockScripts.EARLY_SHIELD_JS
        const val PRIVACY_SHIELD_JS = AdBlockScripts.PRIVACY_SHIELD_JS
        const val QUICK_FIXES_JS = AdBlockScripts.QUICK_FIXES_JS
        const val COSMETIC_ADBLOCK_JS = AdBlockScripts.COSMETIC_ADBLOCK_JS
        const val ANTI_ADBLOCK_DETECT_JS = AdBlockScripts.ANTI_ADBLOCK_DETECT_JS
        const val ELEMENT_HIDE_PICKER_JS = AdBlockScripts.ELEMENT_HIDE_PICKER_JS
        const val DARK_PAGE_CSS_JS = AdBlockScripts.DARK_PAGE_CSS_JS
        const val FIND_IN_PAGE_START_JS = AdBlockScripts.FIND_IN_PAGE_START_JS
        const val FIND_IN_PAGE_STOP_JS = AdBlockScripts.FIND_IN_PAGE_STOP_JS

        fun buildLongPressInspectJs(cssX: Float, cssY: Float): String =
            AdBlockScripts.buildLongPressInspectJs(cssX, cssY)
    }
}
