package com.example.browser

import android.content.Context
import com.example.data.preferences.FilterListConfig
import com.example.data.preferences.PopupPolicy
import com.example.data.preferences.ProtectionMode
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

enum class BlockVerdict {
    ALLOW,
    BLOCK_AD,
    BLOCK_TRACKER,
    BLOCK_POPUP
}

enum class NavigationVerdict {
    ALLOW,
    BLOCK,
    ASK
}

enum class ResourceType {
    DOCUMENT,
    SCRIPT,
    SUBDOCUMENT,
    IMAGE,
    XHR,
    STYLESHEET,
    FONT,
    MEDIA,
    OTHER
}

data class ThreatAssessment(
    val score: Int,
    val reasons: List<String> = emptyList(),
    val unwrappedUrl: String? = null
) {
    val isHighRisk: Boolean get() = score >= 70
}

data class FilterUpdateState(
    val isUpdating: Boolean = false,
    val lastUpdatedMs: Long = 0L,
    val statusText: String = "Bundled offline rules"
)

private data class UrlPatternRule(
    val pattern: String,
    val regex: Regex? = null,
    val literalHint: String? = null,
    val hostRule: String? = null,
    val thirdPartyOnly: Boolean = false,
    val firstPartyOnly: Boolean = false,
    val popupAllowed: Boolean = false,
    val allowedTypes: Set<ResourceType> = emptySet(),
    val excludedTypes: Set<ResourceType> = emptySet(),
    val domainsInclude: Set<String> = emptySet(),
    val domainsExclude: Set<String> = emptySet()
)

private class FilterBucket {
    val domains: MutableSet<String> = hashSetOf()
    val thirdPartyDomains: MutableSet<String> = hashSetOf()
    val popupDomains: MutableSet<String> = hashSetOf()
    val thirdPartyPopupDomains: MutableSet<String> = hashSetOf()
    val documentDomains: MutableSet<String> = hashSetOf()
    val exceptionDomains: MutableSet<String> = hashSetOf()
    val cosmeticExceptionHosts: MutableSet<String> = hashSetOf()
    val urlRules: MutableList<UrlPatternRule> = mutableListOf()
    val exceptionUrlRules: MutableList<UrlPatternRule> = mutableListOf()
    val cosmeticSelectors: MutableSet<String> = linkedSetOf()
    val cosmeticExceptions: MutableSet<String> = linkedSetOf()
    val domainCosmetics: MutableMap<String, MutableSet<String>> = hashMapOf()
    val cosmeticDomainExceptions: MutableMap<String, MutableSet<String>> = hashMapOf()
    val cosmeticNegatedSelectors: MutableMap<String, MutableSet<String>> = hashMapOf()
    val removeParams: MutableSet<String> = hashSetOf()

    fun totalRules(): Int =
        domains.size +
            thirdPartyDomains.size +
            popupDomains.size +
            thirdPartyPopupDomains.size +
            documentDomains.size +
            exceptionDomains.size +
            cosmeticExceptionHosts.size +
            urlRules.size +
            exceptionUrlRules.size +
            cosmeticSelectors.size +
            cosmeticExceptions.size +
            domainCosmetics.values.sumOf { it.size } +
            cosmeticDomainExceptions.values.sumOf { it.size } +
            removeParams.size
}

private data class CompiledSnapshot(
    val buckets: Map<String, FilterBucket>,
    val compiledAtMs: Long = System.currentTimeMillis()
)

class AdBlockEngine(
    private val context: Context? = null,
    private val cacheDirOverride: File? = null
) {

    private val searchEngineHosts: Set<String> = hashSetOf(
        "google.com", "google.co.uk", "google.co.in", "google.com.pk", "google.ca",
        "google.com.au", "google.de", "google.fr", "google.es", "google.it", "google.nl",
        "google.com.br", "google.co.jp", "google.ru", "google.ae", "google.com.sa",
        "google.com.tr", "bing.com", "duckduckgo.com", "search.brave.com", "brave.com",
        "search.yahoo.com", "yahoo.com", "startpage.com", "ecosia.org", "qwant.com",
        "yandex.com", "yandex.ru", "baidu.com", "kagi.com", "mojeek.com", "searx.be"
    )

    private val snapshotRef = AtomicReference<CompiledSnapshot>()
    private val syncMutex = Mutex()
    private val _filterUpdateState = MutableStateFlow(FilterUpdateState())
    val filterUpdateState: StateFlow<FilterUpdateState> = _filterUpdateState.asStateFlow()

    // Bounded LRU cache for hot-path resource filtering on low-end devices
    private val verdictCache = object : LinkedHashMap<String, BlockVerdict>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BlockVerdict>?): Boolean {
            return size > MAX_VERDICT_CACHE_ENTRIES
        }
    }
    private val verdictCacheLock = Any()

    private val mediaSafeExtensions = listOf(
        ".mp4", ".m3u8", ".mpd", ".mkv", ".webm", ".ts", ".m4s", ".init", ".key",
        ".cmfv", ".cmfa", ".f4v", ".m2ts", ".mov", ".m4v", ".avi", ".flv", ".ogv", ".wmv",
        ".mp3", ".aac", ".m4a", ".ogg", ".opus", ".flac", ".wav", ".vtt", ".srt", ".ass", ".ttml"
    )

    private val downloadSafeExtensions = listOf(
        ".zip", ".rar", ".7z", ".tar", ".gz", ".pdf", ".apk", ".iso", ".epub", ".doc", ".docx"
    )

    private val defaultTrackingParams: Set<String> = hashSetOf(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id",
        "utm_name", "utm_reader", "utm_viz_id", "utm_pubreferrer", "utm_swu",
        "fbclid", "fb_action_ids", "fb_action_types", "fb_source",
        "gclid", "dclid", "gbraid", "wbraid", "gclsrc", "yclid", "ysclid", "msclkid",
        "mc_cid", "mc_eid", "igshid", "igsh", "_hsenc", "_hsmi", "hsctatracking",
        "twclid", "ttclid", "li_fat_id", "mkt_tok", "vero_id", "oly_anon_id",
        "oly_enc_id", "wickedid", "spm", "scm", "ref_src", "ref_url", "s_cid", "gs_lcp",
        "rb_clickid", "epik", "irclickid", "cjevent", "sscid", "zanpid", "_ga", "_gl"
    )

    private val disposableAdTlds: Set<String> = hashSetOf(
        "top", "xyz", "click", "bid", "loan", "win", "vip", "icu", "cfd", "sbs",
        "buzz", "gdn", "work", "monster", "cam", "rest", "quest", "pw", "tk",
        "ml", "ga", "cf", "fit", "pics", "surf", "beauty", "hair", "lol", "bond",
        "shop", "club", "online", "site", "live", "fun", "space", "world", "men"
    )

    private val adAttribParams: Set<String> = hashSetOf(
        "zoneid", "adzone", "bannerid", "popunder", "vast_tag", "subid", "subid1",
        "subid2", "sub_id", "clickid", "click_id", "aff_id", "pub_id", "offer_id",
        "ymid", "p_id", "b_id", "s_id", "z_id", "campaign_id", "landing_id"
    )

    private val redirectTargetParams: Set<String> = hashSetOf(
        "url", "u", "dest", "destination", "target", "redirect", "redir", "to", "link", "next", "goto", "out"
    )

    private val tdsPathRegex = Regex(
        "^/(?:[a-z0-9]{1,3}/)?(?:c|r|go|out|clk|s|p|v|pop|afu|apu|ntfc|track|redirect|offer|land|visit|jump)(?:\\.php)?$",
        RegexOption.IGNORE_CASE
    )

    private val compatSafeHosts: Set<String> = hashSetOf(
        "accounts.google.com", "appleid.apple.com", "login.microsoftonline.com", "login.live.com",
        "oauth.vk.com", "auth0.com", "okta.com", "duosecurity.com",
        "stripe.com", "js.stripe.com", "checkout.stripe.com", "paypal.com", "paypalobjects.com",
        "razorpay.com", "checkout.razorpay.com", "adyen.com", "braintreegateway.com",
        "klarna.com", "squareup.com", "pay.google.com", "paddle.com", "lemonsqueezy.com",
        "recaptcha.net", "hcaptcha.com", "challenges.cloudflare.com", "arkoselabs.com", "funcaptcha.com"
    )

    private val authOrCheckoutKeywords: Set<String> = hashSetOf(
        "oauth", "login", "signin", "sign-in", "sso", "auth", "authorize", "openid", "saml",
        "checkout", "payment", "pay=", "paypal", "stripe", "razorpay", "adyen", "klarna",
        "recaptcha", "hcaptcha", "turnstile", "challenges.cloudflare", "accounts.google",
        "appleid.apple", "login.microsoftonline", "github.com/login"
    )

    private data class HopRecord(val baseDomain: String, val tsMs: Long)
    private val tabHopHistory: MutableMap<String, ArrayDeque<HopRecord>> = hashMapOf()
    private val tabExplicitTapTs: MutableMap<String, Long> = hashMapOf()

    init {
        val initialBuckets = buildFreshBuckets()
        snapshotRef.set(CompiledSnapshot(initialBuckets))
        val cacheDir = resolveCacheDir()
        val lastMetaTs = readLastSyncTimestamp(cacheDir)
        if (lastMetaTs > 0L) {
            _filterUpdateState.value = FilterUpdateState(
                isUpdating = false,
                lastUpdatedMs = lastMetaTs,
                statusText = "Offline cache ready"
            )
        }
    }

    private fun resolveCacheDir(): File? {
        cacheDirOverride?.let { return it }
        val ctx = context ?: return null
        return File(ctx.filesDir, "udm_filter_cache")
    }

    private fun buildFreshBuckets(includeDiskCache: Boolean = true): Map<String, FilterBucket> {
        val map = ALL_LIST_IDS.associateWith { FilterBucket() }
        seedCoreDefaults(map)
        if (context != null) {
            loadBundledRules(context, map)
        } else {
            loadJvmAssetFallback(map)
        }
        if (includeDiskCache) {
            resolveCacheDir()?.let { loadCachedRulesFromDisk(it, map) }
        }
        return map
    }

    private fun readCacheVersion(cacheDir: File?): Int {
        if (cacheDir == null || !cacheDir.isDirectory) return 0
        val meta = File(cacheDir, "sync_meta.txt")
        if (!meta.isFile) return 0
        return runCatching {
            meta.readLines()
                .firstOrNull { it.startsWith("cacheVersion=") }
                ?.substringAfter('=')
                ?.trim()
                ?.toIntOrNull()
                ?: 0
        }.getOrDefault(0)
    }

    private fun readLastSyncTimestamp(cacheDir: File?): Long {
        if (cacheDir == null || !cacheDir.isDirectory) return 0L
        val meta = File(cacheDir, "sync_meta.txt")
        if (!meta.isFile) return 0L
        return runCatching {
            meta.readLines()
                .firstOrNull { it.startsWith("lastUpdatedMs=") }
                ?.substringAfter('=')
                ?.trim()
                ?.toLongOrNull()
                ?: 0L
        }.getOrDefault(0L)
    }

    private fun writeLastSyncTimestamp(cacheDir: File, tsMs: Long, updatedLists: Int) {
        runCatching {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            File(cacheDir, "sync_meta.txt").writeText(
                "cacheVersion=$CACHE_FORMAT_VERSION\nlastUpdatedMs=$tsMs\nupdatedLists=$updatedLists\n"
            )
        }
    }

    private fun loadCachedRulesFromDisk(cacheDir: File, target: Map<String, FilterBucket>) {
        if (!cacheDir.isDirectory) return
        val hasCachedLists = ALL_LIST_IDS.any { File(cacheDir, "$it.txt").isFile }
        if (hasCachedLists && readCacheVersion(cacheDir) < CACHE_FORMAT_VERSION) {
            ALL_LIST_IDS.forEach { listId ->
                runCatching { File(cacheDir, "$listId.txt").delete() }
                runCatching { File(cacheDir, "$listId.txt.tmp").delete() }
            }
            runCatching { File(cacheDir, "sync_meta.txt").delete() }
            return
        }
        for (listId in ALL_LIST_IDS) {
            val file = File(cacheDir, "$listId.txt")
            val bucket = target[listId] ?: continue
            if (!file.isFile || file.length() <= 0L) continue
            val beforeCount = bucket.totalRules()
            val ok = runCatching {
                var parsedCount = 0
                file.bufferedReader().useLines { lines ->
                    for (raw in lines) {
                        if (parsedCount >= MAX_REMOTE_RULES_PER_LIST) break
                        if (raw.contains("<<<") || raw.contains("\u0000")) {
                            throw IllegalArgumentException("Corrupt cache file")
                        }
                        parseRuleLine(raw, listId, bucket)
                        parsedCount++
                    }
                }
                true
            }.getOrDefault(false)
            if (!ok || bucket.totalRules() == beforeCount) {
                runCatching { file.delete() }
            }
        }
    }

    fun clearVerdictCache() {
        synchronized(verdictCacheLock) {
            verdictCache.clear()
        }
    }

    fun verdictCacheSize(): Int = synchronized(verdictCacheLock) { verdictCache.size }

    /**
     * Background filter-list updater using OkHttpClient on Dispatchers.IO.
     * Downloads compact compatible filter lists into local disk cache for offline use
     * and atomically swaps the compiled rule snapshot without blocking the UI thread.
     */
    suspend fun syncFilterLists(
        clientProvider: () -> OkHttpClient,
        force: Boolean = false,
        minIntervalMs: Long = SYNC_INTERVAL_MS
    ): Boolean = withContext(Dispatchers.IO) {
        val cacheDir = resolveCacheDir() ?: return@withContext false
        val lastSync = readLastSyncTimestamp(cacheDir)
        val now = System.currentTimeMillis()
        if (!force && lastSync > 0L && (now - lastSync) < minIntervalMs) {
            return@withContext false
        }

        syncMutex.withLock {
            val recheckSync = readLastSyncTimestamp(cacheDir)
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
                for ((listId, urls) in REMOTE_LIST_SOURCES) {
                    val fetched = downloadListToCache(client, urls, cacheDir, listId)
                    if (fetched) {
                        updatedAny = true
                        updatedListsCount++
                    }
                }
            }

            if (updatedAny) {
                val refreshed = buildFreshBuckets(includeDiskCache = true)
                snapshotRef.set(CompiledSnapshot(refreshed))
                clearVerdictCache()
                val doneTs = System.currentTimeMillis()
                writeLastSyncTimestamp(cacheDir, doneTs, updatedListsCount)
                _filterUpdateState.value = FilterUpdateState(
                    isUpdating = false,
                    lastUpdatedMs = doneTs,
                    statusText = "Updated $updatedListsCount lists (cached offline)"
                )
            } else {
                val existingTs = readLastSyncTimestamp(cacheDir)
                _filterUpdateState.value = FilterUpdateState(
                    isUpdating = false,
                    lastUpdatedMs = existingTs,
                    statusText = if (existingTs > 0L) "Using offline cache" else "Using bundled offline rules"
                )
            }
            updatedAny
        }
    }

    /**
     * Allows loading offline cached filter text directly (used by background sync and tests).
     */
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
                    if (kept >= MAX_REMOTE_RULES_PER_LIST) return@forEach
                    val t = line.trim()
                    if (t.isNotEmpty() && t.length <= 320 && !isCommentLine(t)) {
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
            writeLastSyncTimestamp(cacheDir, ts, 1)
            snapshotRef.set(CompiledSnapshot(buildFreshBuckets(includeDiskCache = true)))
            clearVerdictCache()
            _filterUpdateState.value = FilterUpdateState(
                isUpdating = false,
                lastUpdatedMs = ts,
                statusText = "Offline cache ready"
            )
            true
        }.getOrDefault(false)
    }

    private fun downloadListToCache(
        client: OkHttpClient,
        urls: List<String>,
        cacheDir: File,
        listId: String
    ): Boolean {
        for (url in urls) {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "text/plain")
                .build()
            val tmp = File(cacheDir, "$listId.txt.tmp")
            val dest = File(cacheDir, "$listId.txt")
            val success = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val body = resp.body ?: return@use false
                    var count = 0
                    tmp.bufferedWriter().use { out ->
                        body.charStream().buffered().useLines { lines ->
                            for (raw in lines) {
                                if (count >= MAX_REMOTE_RULES_PER_LIST) break
                                val trimmed = raw.trim()
                                if (trimmed.isEmpty() || trimmed.length > 320 || isCommentLine(trimmed)) continue
                                // Skip unsupported procedural/scriptlet/extended rules cleanly so disk cache stays valid & fast
                                if (!isSupportedRemoteRuleLine(trimmed)) continue
                                out.write(trimmed)
                                out.newLine()
                                count++
                            }
                        }
                    }
                    if (count > 25) {
                        if (!tmp.renameTo(dest)) {
                            tmp.copyTo(dest, overwrite = true)
                            tmp.delete()
                        }
                        true
                    } else {
                        tmp.delete()
                        false
                    }
                }
            }.getOrElse {
                runCatching { tmp.delete() }
                false
            }
            if (success) return true
        }
        return false
    }

    private fun loadJvmAssetFallback(target: Map<String, FilterBucket>) {
        val candidates = listOf(
            File("src/main/assets/adblock_rules.txt"),
            File("app/src/main/assets/adblock_rules.txt")
        )
        val file = candidates.firstOrNull { it.isFile } ?: return
        runCatching {
            file.bufferedReader().useLines { parseRulesSequence(it, target) }
        }
    }

    private fun seedCoreDefaults(target: Map<String, FilterBucket>) {
        // Core fallback rules when running in pure JVM unit tests without Android AssetManager
        val easy = target.getValue(LIST_EASYLIST)
        listOf(
            "||doubleclick.net^", "||googlesyndication.com^", "||googleadservices.com^",
            "||adservice.google.com^", "||2mdn.net^", "||amazon-adsystem.com^",
            "||adnxs.com^", "||pubmatic.com^", "||rubiconproject.com^", "||openx.net^",
            "||criteo.com^", "||criteo.net^", "||taboola.com^", "||outbrain.com^",
            "||mgid.com^", "||revcontent.com^", "||teads.tv^", "||adsafeprotected.com^",
            "||doubleverify.com^", "||moatads.com^", "/pagead/", "/aclk?", "/adserver",
            "/vast.xml", "/vmap.xml", "/prebid", "##.adsbygoogle", "##[id^=\"div-gpt-ad\"]"
        ).forEach { parseRuleLine(it, LIST_EASYLIST, easy) }

        val ubo = target.getValue(LIST_UBLOCK_FILTERS)
        listOf(
            "||popads.net^", "||popcash.net^", "||propellerads.com^", "||onclkds.com^",
            "||monetag.com^", "||alwingulla.com^", "||acscdn.com^", "||adsterra.com^",
            "||highperformanceformat.com^", "||profitabledisplaynetwork.com^",
            "||topcreativeformat.com^", "||effectivegatecpm.com^", "||exoclick.com^",
            "||exosrv.com^", "||realsrv.com^", "||magsrv.com^", "||pemsrv.com^",
            "||tsyndicate.com^", "||juicyads.com^", "||trafficjunky.net^", "||clickadu.com^",
            "||hilltopads.net^", "||admaven.com^", "||onclicka.com^", "||galaksion.com^",
            "||richads.com^", "||adcash.com^", "||evadav.com^", "||rollerads.com^",
            "||mondiad.com^", "||getadmiral.com^", "||blockadblock.com^",
            "||popmyads.com^", "||popundertotal.com^", "||onclickmax.com^", "||onclickalgo.com^",
            "||clksite.com^", "||usrpubtrk.com^", "||trafficstars.com^", "||adspyglass.com^",
            "||a-ads.com^", "||bidvertiser.com^", "||octoclick.com^", "||megapu.sh^",
            "||propush.me^", "||notix.io^", "||notifysrv.com^", "||zeropark.com^",
            "||voluumtrk.com^", "||los-pollos.com^", "||chaturbate.com^\$popup,third-party",
            "/pop.js", "/popunder", "/popup.js", "/inpage.js", "/interstitial.js",
            "/vignette.js", "/underpop.js", "/popads.js", "/popcash.js", "/adsterra.js",
            "/monetag.js", "/apu.php", "/afu.php", "/ntfc.php", "/invoke.js",
            "||deloton.com^", "||thaudray.com^", "||propu.sh^", "||in-page-push.com^",
            "/[a-f0-9]{12,}/invoke\\.js/", "/\\/(apu|afu|ntfc|pop|popunder|inpage|push|clk)\\.php/",
            "/[?&](zoneid|adzone|bannerid|popunder|vast_tag|subid\\d*|click_?id|aff_?id|pub_?id|offer_?id|ymid)=/\$popup,third-party",
            "/^https?:\\/\\/[^/]*\\.(?:top|xyz|click|bid|loan|win|vip|icu|cfd|sbs|buzz)\\/(?:c|r|go|out|clk|pop|afu|apu|s|track|redirect|offer)\\b/\$popup,third-party",
            "/\\/400\\/\\d{5,}/\$third-party,script,popup,document",
            "##[class*=\"popup-overlay\"]", "##[class*=\"popunder\"]"
        ).forEach { parseRuleLine(it, LIST_UBLOCK_FILTERS, ubo) }

        val ep = target.getValue(LIST_EASYPRIVACY)
        listOf(
            "||google-analytics.com^", "||analytics.google.com^", "||googletagmanager.com^",
            "||scorecardresearch.com^", "||quantserve.com^", "||hotjar.com^", "||clarity.ms^",
            "||mixpanel.com^", "||segment.io^", "||amplitude.com^", "||branch.io^",
            "||appsflyer.com^", "||adjust.com^", "||newrelic.com^", "||fullstory.com^",
            "/g/collect?", "/pixel.gif", "/beacon.gif"
        ).forEach { parseRuleLine(it, LIST_EASYPRIVACY, ep) }

        val up = target.getValue(LIST_UBLOCK_PRIVACY)
        listOf(
            "||connect.facebook.net^", "||pixel.facebook.com^", "||analytics.twitter.com^",
            "||analytics.x.com^", "||analytics.tiktok.com^", "||fingerprintjs.com^",
            "||fpjs.io^", "||perimeterx.net^", "/tr?id=", "/fbevents.js", "/gtag/js"
        ).forEach { parseRuleLine(it, LIST_UBLOCK_PRIVACY, up) }
        up.removeParams.addAll(defaultTrackingParams)

        val bad = target.getValue(LIST_UBLOCK_BADWARE)
        listOf(
            "||coinhive.com^", "||coin-hive.com^", "||authedmine.com^", "||cryptoloot.pro^",
            "||adf.ly^\$document,popup", "||ouo.io^\$document,popup", "||shrinkme.io^\$document,popup",
            "||gplinks.in^\$document,popup", "||linkvertise.com^\$document,popup", "||fakeupdate.net^"
        ).forEach { parseRuleLine(it, LIST_UBLOCK_BADWARE, bad) }

        val unbreak = target.getValue(LIST_UBLOCK_UNBREAK)
        listOf(
            "@@||google.com^", "@@||accounts.google.com^", "@@||apis.google.com^",
            "@@||gstatic.com^", "@@||googleapis.com^",
            "@@||ssl.gstatic.com^", "@@||fonts.googleapis.com^", "@@||fonts.gstatic.com^",
            "@@||youtube.com^", "@@||googlevideo.com^", "@@||github.com^",
            "@@||cloudflare.com^", "@@||cdn.jsdelivr.net^", "@@||unpkg.com^",
            "@@||recaptcha.net^", "@@||hcaptcha.com^", "@@||challenges.cloudflare.com^",
            "@@||js.stripe.com^", "@@||checkout.stripe.com^", "@@||paypal.com^",
            "@@||paypalobjects.com^", "@@||razorpay.com^", "@@||adyen.com^"
        ).forEach { parseRuleLine(it, LIST_UBLOCK_UNBREAK, unbreak) }

        val quick = target.getValue(LIST_UBLOCK_QUICKFIXES)
        listOf(
            "@@||reddit.com^", "@@||x.com^", "@@||twitter.com^", "@@||instagram.com^",
            "@@||tiktok.com^", "@@||facebook.com^", "@@||discord.com^", "@@||telegram.org^",
            "@@||t.me^", "@@||mediafire.com^", "@@||pixeldrain.com^", "@@||gofile.io^"
        ).forEach { parseRuleLine(it, LIST_UBLOCK_QUICKFIXES, quick) }

        val hag = target.getValue(LIST_HAGEZI_PRO)
        listOf(
            "||app-measurement.com^", "||crashlytics.com^", "||telemetry.microsoft.com^",
            "||events.data.microsoft.com^", "||metrics.icloud.com^", "||metrics.apple.com^",
            "||cloudflareinsights.com^", "||sentry.io^", "||samsungads.com^", "||onesignal.com^"
        ).forEach { parseRuleLine(it, LIST_HAGEZI_PRO, hag) }

        val adg = target.getValue(LIST_ADGUARD_MOBILE)
        listOf(
            "||ads.mopub.com^", "||adcolony.com^", "||applovin.com^", "||unityads.unity3d.com^",
            "||ironsrc.com^", "||is.com^", "||vungle.com^", "||chartboost.com^",
            "||inmobi.com^", "||startappservice.com^", "||fyber.com^", "||tapjoy.com^",
            "##.smartbanner", "##.app-install-banner"
        ).forEach { parseRuleLine(it, LIST_ADGUARD_MOBILE, adg) }

        val plowe = target.getValue(LIST_PETER_LOWE)
        listOf(
            "||adzerk.net^", "||buysellads.com^", "||carbonads.net^", "||revsci.net^",
            "||serving-sys.com^", "||tradedoubler.com^", "||webtrendslive.com^", "||yieldmanager.com^"
        ).forEach { parseRuleLine(it, LIST_PETER_LOWE, plowe) }

        val annoy = target.getValue(LIST_UBLOCK_ANNOYANCES)
        listOf(
            "||sumome.com^", "||optinmonster.com^", "||privy.com^", "||hellobar.com^",
            "##.newsletter-popup", "##[class*=\"exit-intent\"]", "##[class*=\"app-upsell\"]",
            "##[class*=\"vpn-banner\"]", "##[class*=\"offer-banner\"]", "##[class*=\"promo-popup\"]"
        ).forEach { parseRuleLine(it, LIST_UBLOCK_ANNOYANCES, annoy) }
    }

    private fun isCommentLine(line: String): Boolean =
        line.isEmpty() || line.startsWith("!") || (line.startsWith("#") && !line.startsWith("##") && !line.startsWith("#@#"))

    private fun isSupportedRemoteRuleLine(trimmed: String): Boolean {
        if (trimmed.contains("##+js(") ||
            trimmed.contains("#@#+js(") ||
            trimmed.contains("##^") ||
            trimmed.contains("#$#") ||
            trimmed.contains("#@$#") ||
            trimmed.contains("#%#") ||
            trimmed.contains("#@%#") ||
            trimmed.contains("#?#") ||
            trimmed.contains("#@?#") ||
            trimmed.contains("$$") ||
            trimmed.contains(":has-text(") ||
            trimmed.contains(":xpath(") ||
            trimmed.contains(":style(") ||
            trimmed.contains(":remove(") ||
            trimmed.contains(":matches-path(") ||
            trimmed.contains(":matches-css(") ||
            trimmed.contains(":upward(") ||
            trimmed.contains("[-ext-")
        ) {
            return false
        }
        val lower = trimmed.lowercase()
        if (lower.contains("\$badfilter") ||
            lower.contains(",badfilter") ||
            lower.contains("csp=") ||
            lower.contains("redirect=") ||
            lower.contains("redirect-rule=") ||
            lower.contains("replace=") ||
            lower.contains("uritransform=")
        ) {
            return false
        }
        return true
    }

    private fun isInvalidCosmeticSelector(selector: String, hasDomainScope: Boolean): Boolean {
        if (selector.isEmpty() || selector.contains("##") || selector.contains('{') || selector.contains('}')) {
            return true
        }
        if (selector.startsWith("+js(") ||
            selector.contains(":has-text(") ||
            selector.contains(":xpath(") ||
            selector.contains(":style(") ||
            selector.contains(":remove(") ||
            selector.contains(":matches-path(") ||
            selector.contains(":matches-css(") ||
            selector.contains(":upward(") ||
            selector.contains("[-ext-")
        ) {
            return true
        }
        if (!hasDomainScope && BARE_TAG_SELECTOR_REGEX.matches(selector)) {
            return true
        }
        return false
    }

    private fun computeLiteralHint(pattern: String): String? {
        val longest = pattern.split('*', '^', '|')
            .filter { it.length >= 4 && !it.all { ch -> ch == '/' || ch == '.' || ch == ':' || ch == '-' || ch == '_' } }
            .maxByOrNull { it.length }
        return longest?.lowercase()
    }

    private fun loadBundledRules(context: Context, target: Map<String, FilterBucket>) {
        runCatching {
            context.assets.open("adblock_rules.txt").bufferedReader().useLines { lines ->
                parseRulesSequence(lines, target)
            }
        }
    }

    private fun parseRulesSequence(lines: Sequence<String>, target: Map<String, FilterBucket>) {
        var sectionListId = ""
        lines.forEach { raw ->
            val line = raw.trim()
            if (isCommentLine(line)) return@forEach
            if (line.startsWith("[") && line.endsWith("]")) {
                sectionListId = when (line.uppercase()) {
                    "[EASYLIST]", "[AD]" -> LIST_EASYLIST
                    "[UBLOCK_FILTERS]", "[POPUP]" -> LIST_UBLOCK_FILTERS
                    "[EASYPRIVACY]", "[TRACKER]" -> LIST_EASYPRIVACY
                    "[UBLOCK_PRIVACY]" -> LIST_UBLOCK_PRIVACY
                    "[UBLOCK_BADWARE]" -> LIST_UBLOCK_BADWARE
                    "[UBLOCK_UNBREAK]" -> LIST_UBLOCK_UNBREAK
                    "[UBLOCK_QUICKFIXES]" -> LIST_UBLOCK_QUICKFIXES
                    "[HAGEZI_PRO]" -> LIST_HAGEZI_PRO
                    "[ADGUARD_MOBILE]", "[ADGUARD]" -> LIST_ADGUARD_MOBILE
                    "[PETER_LOWE]" -> LIST_PETER_LOWE
                    "[UBLOCK_ANNOYANCES]", "[ANNOYANCES]" -> LIST_UBLOCK_ANNOYANCES
                    "[PATH]" -> LIST_EASYLIST
                    else -> ""
                }
                return@forEach
            }
            val bucket = target[sectionListId] ?: return@forEach
            parseRuleLine(line, sectionListId, bucket)
        }
    }

    private fun parseRuleLine(rawLine: String, listId: String, bucket: FilterBucket) {
        val line = rawLine.trim()
        if (isCommentLine(line)) return
        if (line.contains("#$#") || line.contains("#@$#") || line.contains("#%#") ||
            line.contains("#@%#") || line.contains("#?#") || line.contains("#@?#") || line.contains("$$")
        ) {
            return
        }

        // Cosmetic exception rule: domain#@#selector or #@#selector
        val cosmeticExcIdx = line.indexOf("#@#")
        if (cosmeticExcIdx != -1) {
            val domainsPart = line.substring(0, cosmeticExcIdx).trim()
            val selector = line.substring(cosmeticExcIdx + 3).trim()
            if (!isInvalidCosmeticSelector(selector, hasDomainScope = domainsPart.isNotEmpty())) {
                if (domainsPart.isEmpty()) {
                    bucket.cosmeticExceptions.add(selector)
                } else {
                    domainsPart.split(',').forEach { d ->
                        val clean = d.trim().lowercase().removePrefix("www.")
                        if (clean.isNotEmpty() && !clean.startsWith("~")) {
                            bucket.cosmeticDomainExceptions.getOrPut(clean) { hashSetOf() }.add(selector)
                        }
                    }
                }
            }
            return
        }

        // Cosmetic hiding rule: ##selector, domain1,domain2##selector, or ~domain##selector
        val cosmeticIdx = line.indexOf("##")
        if (cosmeticIdx != -1 && !line.contains("##+js(") && !line.contains("##^")) {
            val domainsPart = line.substring(0, cosmeticIdx).trim()
            val selector = line.substring(cosmeticIdx + 2).trim()
            val tokens = if (domainsPart.isEmpty()) {
                emptyList()
            } else {
                domainsPart.split(',')
                    .map { it.trim().lowercase().removePrefix("www.") }
                    .filter { it.isNotEmpty() }
            }
            val positives = tokens.filter { !it.startsWith("~") }
            val negatives = tokens.filter { it.startsWith("~") && it.length > 1 }.map { it.substring(1) }
            if (isInvalidCosmeticSelector(selector, hasDomainScope = positives.isNotEmpty())) return
            if (domainsPart.isEmpty()) {
                bucket.cosmeticSelectors.add(selector)
            } else {
                if (positives.isEmpty() && negatives.isNotEmpty()) {
                    bucket.cosmeticSelectors.add(selector)
                } else {
                    positives.forEach { dom ->
                        bucket.domainCosmetics.getOrPut(dom) { linkedSetOf() }.add(selector)
                    }
                }
                if (negatives.isNotEmpty()) {
                    bucket.cosmeticNegatedSelectors.getOrPut(selector) { hashSetOf() }.addAll(negatives)
                }
            }
            return
        }

        // Standalone $removeparam=... rule
        if (line.startsWith("\$removeparam=", ignoreCase = true)) {
            val param = line.substringAfter('=').trim().lowercase()
            if (param.isNotEmpty() && !param.startsWith("/") && !param.startsWith("~")) {
                bucket.removeParams.add(param)
            }
            return
        }

        val isException = line.startsWith("@@") || listId == LIST_UBLOCK_UNBREAK || listId == LIST_UBLOCK_QUICKFIXES
        var body = if (line.startsWith("@@")) line.substring(2) else line

        var thirdParty = false
        var firstParty = false
        var popupAllowed = false
        val allowedTypes = hashSetOf<ResourceType>()
        val excludedTypes = hashSetOf<ResourceType>()
        val domainsInc = hashSetOf<String>()
        val domainsExc = hashSetOf<String>()
        var hasRemoveParam = false
        var isCosmeticHideMod = false
        var unsupportedModifier = false

        val (splitBody, modStr) = splitPatternAndModifiers(body)
        body = splitBody
        if (modStr != null) {
            modStr.split(',').forEach { rawMod ->
                val mod = rawMod.trim().lowercase()
                if (mod.isEmpty()) return@forEach
                when {
                    mod == "third-party" || mod == "3p" -> thirdParty = true
                    mod == "~third-party" || mod == "~3p" -> firstParty = true
                    mod == "first-party" || mod == "1p" -> firstParty = true
                    mod == "~first-party" || mod == "~1p" -> thirdParty = true
                    mod == "popup" -> popupAllowed = true
                    mod == "~popup" -> Unit
                    mod == "document" || mod == "doc" -> allowedTypes.add(ResourceType.DOCUMENT)
                    mod == "~document" || mod == "~doc" -> excludedTypes.add(ResourceType.DOCUMENT)
                    mod == "script" -> allowedTypes.add(ResourceType.SCRIPT)
                    mod == "~script" -> excludedTypes.add(ResourceType.SCRIPT)
                    mod == "subdocument" || mod == "frame" -> allowedTypes.add(ResourceType.SUBDOCUMENT)
                    mod == "~subdocument" || mod == "~frame" -> excludedTypes.add(ResourceType.SUBDOCUMENT)
                    mod == "image" -> allowedTypes.add(ResourceType.IMAGE)
                    mod == "~image" -> excludedTypes.add(ResourceType.IMAGE)
                    mod == "xmlhttprequest" || mod == "xhr" -> allowedTypes.add(ResourceType.XHR)
                    mod == "~xmlhttprequest" || mod == "~xhr" -> excludedTypes.add(ResourceType.XHR)
                    mod == "stylesheet" || mod == "css" -> allowedTypes.add(ResourceType.STYLESHEET)
                    mod == "~stylesheet" || mod == "~css" -> excludedTypes.add(ResourceType.STYLESHEET)
                    mod == "font" -> allowedTypes.add(ResourceType.FONT)
                    mod == "~font" -> excludedTypes.add(ResourceType.FONT)
                    mod == "media" -> allowedTypes.add(ResourceType.MEDIA)
                    mod == "~media" -> excludedTypes.add(ResourceType.MEDIA)
                    mod == "other" || mod == "ping" || mod == "beacon" || mod == "websocket" || mod == "object" ->
                        allowedTypes.add(ResourceType.OTHER)
                    mod == "~other" || mod == "~ping" || mod == "~beacon" || mod == "~websocket" || mod == "~object" ->
                        excludedTypes.add(ResourceType.OTHER)
                    mod == "all" -> {
                        allowedTypes.addAll(ResourceType.entries)
                        popupAllowed = true
                    }
                    mod == "important" || mod == "match-case" -> Unit
                    mod == "generichide" || mod == "ghide" || mod == "elemhide" || mod == "ehide" ||
                        mod == "specifichide" || mod == "shide" -> isCosmeticHideMod = true
                    mod == "badfilter" ||
                        mod.startsWith("csp=") ||
                        mod.startsWith("redirect=") ||
                        mod.startsWith("redirect-rule=") ||
                        mod.startsWith("rewrite=") ||
                        mod.startsWith("replace=") ||
                        mod.startsWith("uritransform=") ||
                        mod.startsWith("permissions=") ||
                        mod.startsWith("header=") ||
                        mod.startsWith("denyallow=") -> {
                        unsupportedModifier = true
                    }
                    mod.startsWith("removeparam=") || mod == "removeparam" -> {
                        hasRemoveParam = true
                        val p = mod.substringAfter('=', "").trim()
                        if (p.isNotEmpty() && !p.startsWith("/") && !p.startsWith("~")) {
                            bucket.removeParams.add(p)
                        }
                    }
                    mod.startsWith("domain=") || mod.startsWith("from=") -> {
                        mod.substringAfter('=').split('|').forEach { dom ->
                            val cleanDom = dom.trim().removePrefix("www.")
                            if (cleanDom.startsWith("~")) {
                                if (cleanDom.length > 1) domainsExc.add(cleanDom.substring(1))
                            } else if (cleanDom.isNotEmpty()) {
                                domainsInc.add(cleanDom)
                            }
                        }
                    }
                    else -> {
                        unsupportedModifier = true
                    }
                }
            }
        }

        // Prevent rules with $badfilter, $csp=, $redirect=, $removeparam=, or unknown modifiers
        // from falling through into domain/wildcard blocklists (e.g. `*$removeparam=fbclid` compiling `.*`).
        if (unsupportedModifier || hasRemoveParam || body.isEmpty()) return

        // Regex rule: /regex/ (optionally followed by trailing regex 'i' flag)
        val regexCandidate = if (body.endsWith("/i") && body.startsWith("/")) body.dropLast(1) else body
        if (regexCandidate.length >= 3 && regexCandidate.startsWith("/") && regexCandidate.endsWith("/")) {
            if (isCosmeticHideMod) return
            val regexBody = regexCandidate.substring(1, regexCandidate.length - 1)
            val compiled = runCatching { Regex(regexBody, RegexOption.IGNORE_CASE) }.getOrNull() ?: return
            val rule = UrlPatternRule(
                pattern = regexCandidate,
                regex = compiled,
                thirdPartyOnly = thirdParty,
                firstPartyOnly = firstParty,
                popupAllowed = popupAllowed,
                allowedTypes = allowedTypes,
                excludedTypes = excludedTypes,
                domainsInclude = domainsInc,
                domainsExclude = domainsExc
            )
            if (isException) bucket.exceptionUrlRules.add(rule) else bucket.urlRules.add(rule)
            return
        }

        // Pure domain anchor: ||example.com^ or bare example.com
        val isHostAnchor = body.startsWith("||")
        val strippedHostCandidate = body
            .removePrefix("||")
            .removeSuffix("^")
            .lowercase()
            .removePrefix("www.")

        val isSimpleHost = !strippedHostCandidate.contains('/') &&
            !strippedHostCandidate.contains('*') &&
            !strippedHostCandidate.contains('^') &&
            !strippedHostCandidate.contains('?') &&
            !strippedHostCandidate.contains('=') &&
            strippedHostCandidate.contains('.') &&
            !strippedHostCandidate.startsWith(".")

        if (isCosmeticHideMod) {
            if (isException && isSimpleHost) {
                bucket.cosmeticExceptionHosts.add(strippedHostCandidate)
            }
            return
        }

        val nonDocTypes = allowedTypes.any { it != ResourceType.DOCUMENT }
        if (isSimpleHost) {
            val useFastHashBucket = !firstParty &&
                !nonDocTypes &&
                excludedTypes.isEmpty() &&
                domainsInc.isEmpty() &&
                domainsExc.isEmpty() &&
                (!isException || (allowedTypes.isEmpty() && !popupAllowed && !thirdParty))
            if (useFastHashBucket) {
                when {
                    isException -> bucket.exceptionDomains.add(strippedHostCandidate)
                    allowedTypes.contains(ResourceType.DOCUMENT) -> bucket.documentDomains.add(strippedHostCandidate)
                    popupAllowed && thirdParty -> bucket.thirdPartyPopupDomains.add(strippedHostCandidate)
                    popupAllowed -> bucket.popupDomains.add(strippedHostCandidate)
                    thirdParty -> bucket.thirdPartyDomains.add(strippedHostCandidate)
                    else -> bucket.domains.add(strippedHostCandidate)
                }
            } else {
                val scopedHostRule = UrlPatternRule(
                    pattern = strippedHostCandidate,
                    hostRule = strippedHostCandidate,
                    thirdPartyOnly = thirdParty,
                    firstPartyOnly = firstParty,
                    popupAllowed = popupAllowed,
                    allowedTypes = allowedTypes,
                    excludedTypes = excludedTypes,
                    domainsInclude = domainsInc,
                    domainsExclude = domainsExc
                )
                if (isException) bucket.exceptionUrlRules.add(scopedHostRule) else bucket.urlRules.add(scopedHostRule)
            }
            return
        }

        // Wildcard or path URL rule (e.g., /pagead/, ||*/popup*, ||domain.com/path)
        val cleanPattern = if (isHostAnchor) body.removePrefix("||") else body
        val trimmedPattern = cleanPattern.removeSuffix("^").lowercase()
        val meaningfulLen = trimmedPattern.count { it != '*' && it != '^' && it != '|' }
        if (meaningfulLen < 4 || trimmedPattern == "*") return

        val literalHint = computeLiteralHint(trimmedPattern)
        val hasWildcardSyntax = trimmedPattern.contains('*') || trimmedPattern.contains('^')
        if (hasWildcardSyntax && literalHint == null) return

        val compiledWildcard = if (hasWildcardSyntax) {
            val regexStr = buildString {
                var i = 0
                val segStart = StringBuilder()
                fun flushSeg() {
                    if (segStart.isNotEmpty()) {
                        append(Regex.escape(segStart.toString()))
                        segStart.clear()
                    }
                }
                while (i < trimmedPattern.length) {
                    when (val ch = trimmedPattern[i]) {
                        '*' -> {
                            flushSeg()
                            append(".*")
                        }
                        '^' -> {
                            flushSeg()
                            append("(?:[^a-zA-Z0-9_.%-]|$)")
                        }
                        '|' -> {
                            flushSeg()
                        }
                        else -> segStart.append(ch)
                    }
                    i++
                }
                flushSeg()
            }
            runCatching { Regex(regexStr, RegexOption.IGNORE_CASE) }.getOrNull()
        } else null

        val rule = UrlPatternRule(
            pattern = trimmedPattern,
            regex = compiledWildcard,
            literalHint = literalHint,
            thirdPartyOnly = thirdParty,
            firstPartyOnly = firstParty,
            popupAllowed = popupAllowed,
            allowedTypes = allowedTypes,
            excludedTypes = excludedTypes,
            domainsInclude = domainsInc,
            domainsExclude = domainsExc
        )
        if (isException) bucket.exceptionUrlRules.add(rule) else bucket.urlRules.add(rule)
    }

    private fun splitPatternAndModifiers(body: String): Pair<String, String?> {
        if (body.startsWith("/")) {
            var idx = 1
            var backslashes = 0
            while (idx < body.length) {
                val ch = body[idx]
                if (ch == '\\') {
                    backslashes++
                } else {
                    if (ch == '/' && backslashes % 2 == 0) {
                        var after = idx + 1
                        while (after < body.length && (body[after] == 'i' || body[after] == 'g' || body[after] == 'm')) {
                            after++
                        }
                        if (after < body.length && body[after] == '$') {
                            return body.substring(0, after) to body.substring(after + 1)
                        }
                        return body to null
                    }
                    backslashes = 0
                }
                idx++
            }
            return body to null
        }
        val dollarIdx = body.lastIndexOf('$')
        return if (dollarIdx > 0) {
            body.substring(0, dollarIdx) to body.substring(dollarIdx + 1)
        } else {
            body to null
        }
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
        if (cachedEnabledListsKey == filterLists) return cachedEnabledListsSet
        val computed = filterLists.filter { it.enabled }.mapTo(hashSetOf()) { it.id }
        cachedEnabledListsSet = computed
        cachedEnabledListsKey = filterLists
        return computed
    }

    fun isSearchEngineHost(url: String): Boolean {
        val host = extractHost(url) ?: return false
        if (matchesDomainSet(host, searchEngineHosts)) return true
        return host.startsWith("google.") || host.contains(".google.")
    }

    fun isSearchClickRedirect(url: String): Boolean {
        val lower = url.lowercase()
        val host = extractHost(url) ?: return false
        if ((host.startsWith("google.") || host.contains(".google.")) &&
            (lower.contains("/url?") || lower.contains("/goto?") || lower.contains("/aclk?"))
        ) {
            return !lower.contains("/aclk?")
        }
        return (host.endsWith("bing.com") && lower.contains("/ck/a")) ||
            (host.endsWith("duckduckgo.com") && lower.contains("/l/?")) ||
            (host.endsWith("yahoo.com") && lower.contains("/r.search.yahoo.com")) ||
            (host.contains("yandex.") && lower.contains("/clck/"))
    }

    fun isCompatProtectedUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase()
        val host = extractHost(url)
        if (host != null && matchesDomainSet(host, compatSafeHosts)) return true
        if (lower.contains("google.com/recaptcha") || lower.contains("gstatic.com/recaptcha")) return true
        return authOrCheckoutKeywords.any { lower.contains(it) }
    }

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

        val removeSet = snapshotRef.get().buckets.getValue(LIST_UBLOCK_PRIVACY).removeParams
        val parts = query.split('&')
        val kept = parts.filter { part ->
            val key = part.substringBefore('=').lowercase()
            key.isNotEmpty() && !removeSet.contains(key) && !key.startsWith("utm_")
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

        if (!hasExplicitAdEndpoint && mediaSafeExtensions.any { pathOnly.endsWith(it) }) {
            return BlockVerdict.ALLOW
        }
        if (!hasExplicitAdEndpoint && resourceType == ResourceType.MEDIA) {
            return BlockVerdict.ALLOW
        }

        val host = extractHost(requestUrl) ?: return BlockVerdict.ALLOW
        if (!hasExplicitAdEndpoint && isLikelyVideoStreamOrPlayerEmbed(lower, pathOnly, resourceType)) {
            val streamHostUnsafe = isKnownExplicitAdHostInBuckets(host)
            if (!streamHostUnsafe) return BlockVerdict.ALLOW
        }

        if (!hasExplicitAdEndpoint && isCompatProtectedUrl(requestUrl)) {
            return BlockVerdict.ALLOW
        }

        val normalizedPageHost = pageHost?.lowercase()?.removePrefix("www.") ?: ""
        val pageBase = if (normalizedPageHost.isNotBlank()) extractBaseDomain(normalizedPageHost) else ""

        var listMask = 0
        ORDERED_LIST_IDS.forEachIndexed { idx, id ->
            if (enabledLists.contains(id)) listMask = listMask or (1 shl idx)
        }

        // Collision-free LRU verdict cache lookup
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

    private fun isLikelyVideoStreamOrPlayerEmbed(lowerUrl: String, pathOnly: String, resourceType: ResourceType): Boolean {
        if (adAttribParams.any { p -> lowerUrl.contains("$p=") }) return false
        if (resourceType == ResourceType.MEDIA) return true
        if (lowerUrl.contains("videoplayback") || lowerUrl.contains("mime=video") || lowerUrl.contains("mime=audio") ||
            pathOnly.contains("/hls/") || pathOnly.contains("/dash/") || pathOnly.contains("/hls") || pathOnly.contains("/dash") ||
            pathOnly.contains("/manifest") || pathOnly.contains("/playlist") ||
            pathOnly.endsWith("/master.txt") || pathOnly.endsWith("/index.txt") ||
            pathOnly.endsWith("/playlist.txt") || pathOnly.endsWith("/stream.txt") ||
            pathOnly.contains("/chunk") || pathOnly.contains("/seg-") ||
            pathOnly.contains("jwplayer") || pathOnly.contains("videojs") || pathOnly.contains("video-js") ||
            pathOnly.contains("hls.min.js") || pathOnly.contains("hls.js") || pathOnly.contains("dash.all") ||
            pathOnly.contains("shaka-player") || pathOnly.contains("clappr") || pathOnly.contains("artplayer") ||
            pathOnly.contains("fluidplayer") || pathOnly.contains("dplayer") || pathOnly.contains("vidstack") ||
            pathOnly.contains("/plyr")
        ) {
            return true
        }
        if ((resourceType == ResourceType.SUBDOCUMENT || resourceType == ResourceType.XHR || resourceType == ResourceType.SCRIPT || resourceType == ResourceType.OTHER) &&
            (pathOnly.contains("/embed") || pathOnly.contains("/player") || pathOnly.contains("/sources") ||
                pathOnly.contains("/get_video") || pathOnly.contains("/get_file") || pathOnly.contains("/get_link") ||
                pathOnly.contains("/api/") || pathOnly.contains("/ajax/") || pathOnly.contains("/token") ||
                pathOnly.contains("/config") || pathOnly.contains("/master") || pathOnly.contains("/m3u8") ||
                pathOnly.contains("/mpd") || pathOnly.contains("/media/") || pathOnly.contains("/dl/") ||
                pathOnly.contains("/cdn/") || pathOnly.startsWith("/e/") || pathOnly.contains("/e/") || pathOnly.contains("/v/"))
        ) {
            return true
        }
        if (resourceType == ResourceType.SUBDOCUMENT &&
            (pathOnly.contains("/video") || pathOnly.contains("/watch") || pathOnly.contains("/stream") || pathOnly.contains("/play"))
        ) {
            return true
        }
        return false
    }

    private fun isKnownExplicitAdHostInBuckets(host: String): Boolean {
        val buckets = snapshotRef.get().buckets
        for (listId in listOf(LIST_UBLOCK_BADWARE, LIST_UBLOCK_FILTERS, LIST_EASYLIST, LIST_ADGUARD_MOBILE)) {
            val b = buckets[listId] ?: continue
            if (matchesDomainSet(host, b.domains) || matchesDomainSet(host, b.thirdPartyDomains)) return true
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

        // Exception rules (@@) from uBlock Unbreak, uBlock Quick Fixes, or any active list
        if (!hasExplicitAdEndpoint) {
            for (listId in enabledLists) {
                val b = buckets[listId] ?: continue
                if (matchesExceptions(b, lower, host, normalizedPageHost, isThirdParty, isPopup = false, resourceType = resourceType)) {
                    return BlockVerdict.ALLOW
                }
            }
        }

        if (enabledLists.contains(LIST_UBLOCK_BADWARE)) {
            if (matchesBucket(buckets.getValue(LIST_UBLOCK_BADWARE), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)) {
                return BlockVerdict.BLOCK_POPUP
            }
        }
        if (enabledLists.contains(LIST_UBLOCK_FILTERS)) {
            if (matchesBucket(buckets.getValue(LIST_UBLOCK_FILTERS), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)) {
                return BlockVerdict.BLOCK_POPUP
            }
        }
        if (enabledLists.contains(LIST_EASYLIST)) {
            if (matchesBucket(buckets.getValue(LIST_EASYLIST), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)) {
                return BlockVerdict.BLOCK_AD
            }
        }
        if (enabledLists.contains(LIST_ADGUARD_MOBILE)) {
            if (matchesBucket(buckets.getValue(LIST_ADGUARD_MOBILE), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)) {
                return BlockVerdict.BLOCK_AD
            }
        }
        if (enabledLists.contains(LIST_EASYPRIVACY)) {
            if (matchesBucket(buckets.getValue(LIST_EASYPRIVACY), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)) {
                return BlockVerdict.BLOCK_TRACKER
            }
        }
        if (enabledLists.contains(LIST_UBLOCK_PRIVACY)) {
            if (matchesBucket(buckets.getValue(LIST_UBLOCK_PRIVACY), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)) {
                return BlockVerdict.BLOCK_TRACKER
            }
        }
        if (enabledLists.contains(LIST_HAGEZI_PRO)) {
            if (matchesBucket(buckets.getValue(LIST_HAGEZI_PRO), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)) {
                return BlockVerdict.BLOCK_TRACKER
            }
        }
        if (enabledLists.contains(LIST_PETER_LOWE)) {
            if (matchesBucket(buckets.getValue(LIST_PETER_LOWE), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)) {
                return BlockVerdict.BLOCK_AD
            }
        }
        if (enabledLists.contains(LIST_UBLOCK_ANNOYANCES)) {
            if (matchesBucket(buckets.getValue(LIST_UBLOCK_ANNOYANCES), lower, host, normalizedPageHost, isThirdParty, isPopup = isMainFrame, resourceType = resourceType)) {
                return BlockVerdict.BLOCK_AD
            }
        }

        val heuristicTypes = if (protectionMode == ProtectionMode.STRICT) {
            resourceType == ResourceType.SCRIPT || resourceType == ResourceType.SUBDOCUMENT ||
                resourceType == ResourceType.DOCUMENT || resourceType == ResourceType.XHR
        } else {
            resourceType == ResourceType.SCRIPT || resourceType == ResourceType.SUBDOCUMENT ||
                resourceType == ResourceType.DOCUMENT
        }

        val pathOnly = lower.substringBefore('?')
        val skipHeuristicForPlayerOrStream = isLikelyVideoStreamOrPlayerEmbed(lower, pathOnly, resourceType)
        if (isThirdParty && heuristicTypes && !skipHeuristicForPlayerOrStream &&
            (enabledLists.contains(LIST_UBLOCK_FILTERS) || enabledLists.contains(LIST_UBLOCK_BADWARE))
        ) {
            val threat = assessThreat(
                targetUrl = requestUrl,
                pageUrl = if (normalizedPageHost.isNotBlank()) "https://$normalizedPageHost/" else null,
                enabledLists = enabledLists
            )
            // Keep SUBDOCUMENT and clean XHR thresholds higher so mirror video iframe embeds & APIs don't falsely fail
            val hasAdAttribution = adAttribParams.any { p -> lower.contains("$p=") }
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

    /**
     * Pure filter-driven navigation & popup evaluation (used by shouldOverrideUrlLoading, onCreateWindow, onPopupAttempt),
     * augmented with intelligent TDS/DGA/ad-param threat scoring when active ad/badware lists are enabled.
     * Supports ProtectionMode (STANDARD, STRICT, DISABLED) while preserving OAuth, payments, CAPTCHAs, media, and downloads.
     */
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
        if (mediaSafeExtensions.any { pathOnly.endsWith(it) }) return NavigationVerdict.ALLOW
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
            val navLists = listOf(
                LIST_UBLOCK_BADWARE,
                LIST_UBLOCK_FILTERS,
                LIST_EASYLIST,
                LIST_ADGUARD_MOBILE,
                LIST_PETER_LOWE
            )
            val matchedAdOrBadware = navLists.any { listId ->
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

        // Strict mode also stops unsolicited third-party automatic redirects on main frame when no user gesture occurred
        if (protectionMode == ProtectionMode.STRICT && !isNewWindow && !hasGesture && isThirdParty &&
            !downloadSafeExtensions.any { pathOnly.endsWith(it) } &&
            assessThreat(targetUrl, pageUrl, enabledLists).score >= 30
        ) {
            return NavigationVerdict.BLOCK
        }

        // Popup policy governs unsolicited script popups (new windows without gesture)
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

    /**
     * Multi-signal intelligent URL threat classifier:
     * Combines rotating DGA/entropy domain detection, ad-attribution query density,
     * TDS short-hop redirect path telemetry, and nested tracker redirect unwrapping.
     */
    fun assessThreat(
        targetUrl: String,
        pageUrl: String?,
        enabledLists: Set<String> = ALL_LIST_IDS
    ): ThreatAssessment {
        if (targetUrl.isBlank()) return ThreatAssessment(0)
        val lower = targetUrl.lowercase()
        val pathOnly = lower.substringBefore('?')
        if (mediaSafeExtensions.any { pathOnly.endsWith(it) }) return ThreatAssessment(0)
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

        // 1. High-entropy / rotating DGA-like domain label on disposable ad TLDs or CloudFront hash subdomains
        val isDgaLikeLabel = isDgaLikeHostnameLabel(sld) || labels.dropLast(1).any { isDgaLikeHostnameLabel(it) && host.endsWith(".cloudfront.net") }
        if (disposableAdTlds.contains(tld) && isDgaLikeLabel) {
            score += 45
            reasons += "rotating_dga_tld"
        } else if (host.endsWith(".cloudfront.net") && isDgaLikeHostnameLabel(labels.firstOrNull().orEmpty())) {
            score += 40
            reasons += "rotating_cdn_loader"
        }

        // 2. Ad attribution parameter density (zoneid + subid + ymid + clickid etc.)
        val rawQuery = uri.rawQuery.orEmpty()
        val queryPairs = if (rawQuery.isNotBlank()) rawQuery.split('&') else emptyList()
        var adParamCount = 0
        var candidateUnwrapped: String? = null

        for (pair in queryPairs) {
            val k = pair.substringBefore('=').lowercase()
            val v = pair.substringAfter('=', "")
            if (adAttribParams.contains(k) || k.startsWith("subid")) {
                adParamCount++
            }
            if (candidateUnwrapped == null && redirectTargetParams.contains(k) && v.isNotBlank()) {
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

        // 3. Classic TDS redirect endpoint signature
        val urlPath = uri.path.orEmpty()
        if (tdsPathRegex.matches(urlPath) && (rawQuery.isNotBlank() || disposableAdTlds.contains(tld))) {
            score += 40
            reasons += "tds_redirect_path"
        }

        // 4. Long random hex / token payload path with query params on disposable TLD
        if (disposableAdTlds.contains(tld) && Regex("/[a-f0-9]{16,}").containsMatchIn(urlPath)) {
            score += 40
            reasons += "hex_payload_path"
        }

        // Validate candidate unwrapped destination so we never unwrap into another ad domain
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

    private fun isDgaLikeHostnameLabel(label: String): Boolean {
        if (label.length < 10) return false
        var digits = 0
        var vowels = 0
        var consonants = 0
        var transitions = 0
        var prevIsDigit = false
        for (i in label.indices) {
            val c = label[i]
            val isDigit = c in '0'..'9'
            if (i > 0 && isDigit != prevIsDigit) transitions++
            prevIsDigit = isDigit
            when {
                isDigit -> digits++
                c in "aeiou" -> vowels++
                c in 'a'..'z' -> consonants++
            }
        }
        val isMixedRandom = digits >= 3 && (digits + consonants + vowels) >= 10 && transitions >= 3
        val isHexLike = label.length >= 12 && label.all { it in '0'..'9' || it in 'a'..'f' }
        val isLowVowelConsonantSoup = label.length >= 12 && vowels <= 1 && consonants >= 9
        return isMixedRandom || isHexLike || isLowVowelConsonantSoup
    }

    /**
     * Extracts clean destination URL when an intercepted/tracker jump URL wraps the real target in query params.
     */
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

    fun unwrapSearchClickUrl(url: String): String? {
        if (url.isBlank()) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val path = uri.path.orEmpty().lowercase()
        val query = uri.rawQuery.orEmpty()
        val lower = url.lowercase()

        if ((host.startsWith("google.") || host.contains(".google.")) && (path == "/url" || path == "/goto")) {
            for (pair in query.split('&')) {
                val k = pair.substringBefore('=').lowercase()
                val v = pair.substringAfter('=', "")
                if ((k == "q" || k == "url") && v.isNotBlank()) {
                    val decoded = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                    if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                        return decoded
                    }
                }
            }
        } else if (host.endsWith("duckduckgo.com") && (path == "/l/" || path == "/l")) {
            for (pair in query.split('&')) {
                val k = pair.substringBefore('=').lowercase()
                val v = pair.substringAfter('=', "")
                if (k == "uddg" && v.isNotBlank()) {
                    val decoded = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                    if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                        return decoded
                    }
                }
            }
        } else if (host.endsWith("bing.com") && path.startsWith("/ck/a")) {
            for (pair in query.split('&')) {
                val k = pair.substringBefore('=').lowercase()
                val v = pair.substringAfter('=', "")
                if (k == "u" && v.isNotBlank()) {
                    val rawU = if (v.startsWith("a1", ignoreCase = true) && v.length > 2) v.substring(2) else v
                    val decodedBytes = decodeBase64Flexible(rawU)
                    if (decodedBytes != null) {
                        val target = String(decodedBytes, Charsets.UTF_8)
                        if (target.startsWith("http://", true) || target.startsWith("https://", true)) {
                            return target
                        }
                    }
                }
            }
        } else if (host.endsWith("yahoo.com") && lower.contains("/r.search.yahoo.com")) {
            val ruIdx = lower.indexOf("ru=")
            if (ruIdx != -1) {
                val part = url.substring(ruIdx + 3).substringBefore('&')
                val decoded = runCatching { URLDecoder.decode(part, "UTF-8") }.getOrDefault(part)
                if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                    return decoded
                }
            }
        }
        return null
    }

    private fun decodeBase64Flexible(input: String): ByteArray? {
        runCatching {
            return android.util.Base64.decode(
                input,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
            )
        }
        runCatching {
            return android.util.Base64.decode(input, android.util.Base64.DEFAULT)
        }
        val clean = input.replace('-', '+').replace('_', '/').trimEnd('=')
        if (clean.isEmpty()) return null
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = ByteArray((clean.length * 3) / 4)
        var buffer = 0
        var bitsLeft = 0
        var outIdx = 0
        for (ch in clean) {
            val value = alphabet.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 6) or value
            bitsLeft += 6
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                if (outIdx < out.size) {
                    out[outIdx++] = ((buffer shr bitsLeft) and 0xFF).toByte()
                }
            }
        }
        return out.copyOf(outIdx)
    }

    /**
     * Detects rapid cross-domain redirect bounce chains (e.g., tracker1 -> tds2 -> pop3 within 2.5s)
     * when the user didn't initiate an explicit link tap to the new host.
     */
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
        if (mediaSafeExtensions.any { pathOnly.endsWith(it) }) return false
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

        return listOf(LIST_UBLOCK_BADWARE, LIST_UBLOCK_FILTERS, LIST_EASYLIST, LIST_ADGUARD_MOBILE, LIST_PETER_LOWE).any { listId ->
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

    /**
     * Generates CSS hiding selectors strictly from currently active filter lists
     * minus any cosmetic exceptions from active unbreak/quick-fix lists.
     */
    fun cosmeticCssFor(
        pageHost: String?,
        enabledLists: Set<String>,
        protectionMode: ProtectionMode = ProtectionMode.STANDARD
    ): String {
        if (protectionMode == ProtectionMode.DISABLED) return ""
        val buckets = snapshotRef.get().buckets
        val normalizedHost = pageHost?.lowercase()?.removePrefix("www.") ?: ""
        val selectors = linkedSetOf<String>()
        val exceptions = hashSetOf<String>()

        var genericCosmeticsDisabled = false

        // Collect global, host-wide ($generichide), and domain-scoped cosmetic exceptions across all enabled lists
        for (listId in enabledLists) {
            val b = buckets[listId] ?: continue
            exceptions.addAll(b.cosmeticExceptions)
            if (normalizedHost.isNotBlank() && b.cosmeticExceptionHosts.isNotEmpty() &&
                matchesDomainSet(normalizedHost, b.cosmeticExceptionHosts)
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

        fun isExcludedOnHost(bucket: FilterBucket, selector: String): Boolean {
            if (exceptions.contains(selector)) return true
            if (normalizedHost.isNotBlank()) {
                val negated = bucket.cosmeticNegatedSelectors[selector]
                if (negated != null && matchesDomainSet(normalizedHost, negated)) return true
            }
            return false
        }

        val cosmeticLists = listOf(LIST_EASYLIST, LIST_UBLOCK_FILTERS, LIST_ADGUARD_MOBILE, LIST_UBLOCK_ANNOYANCES)

        // Prioritize matched site-specific rules first, then generic cosmetic rules (unless $generichide active)
        if (normalizedHost.isNotBlank()) {
            cosmeticLists.forEach { listId ->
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
            cosmeticLists.forEach { listId ->
                if (!enabledLists.contains(listId)) return@forEach
                val b = buckets.getValue(listId)
                b.cosmeticSelectors.forEach { sel ->
                    if (!isExcludedOnHost(b, sel)) selectors.add(sel)
                }
            }
        }

        if (selectors.isEmpty()) return ""
        return selectors.take(1500).joinToString(", ") +
            " { display: none !important; visibility: hidden !important; width: 0 !important; height: 0 !important; min-height: 0 !important; max-height: 0 !important; margin: 0 !important; padding: 0 !important; border: 0 !important; overflow: hidden !important; pointer-events: none !important; }"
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
        if (matchesDomainSet(host, bucket.exceptionDomains)) return true
        return bucket.exceptionUrlRules.any {
            matchesUrlPatternRule(it, lowerUrl, host, pageHost, isThirdParty, isPopup, resourceType)
        }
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
        if (matchesDomainSet(host, bucket.domains)) return true
        if (isThirdParty && matchesDomainSet(host, bucket.thirdPartyDomains)) return true
        if ((isPopup || resourceType == ResourceType.DOCUMENT) && matchesDomainSet(host, bucket.documentDomains)) return true
        if (isPopup && matchesDomainSet(host, bucket.popupDomains)) return true
        if (isPopup && isThirdParty && matchesDomainSet(host, bucket.thirdPartyPopupDomains)) return true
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

        if (rule.domainsInclude.isNotEmpty() && !matchesDomainSet(pageHost, rule.domainsInclude)) return false
        if (rule.domainsExclude.isNotEmpty() && matchesDomainSet(pageHost, rule.domainsExclude)) return false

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

    fun extractHost(url: String): String? = runCatching {
        URI(url).host?.lowercase()?.removePrefix("www.")
    }.getOrNull()

    fun extractBaseDomain(host: String): String {
        val clean = host.trim().lowercase().removePrefix("www.")
        val parts = clean.split('.').filter { it.isNotBlank() }
        if (parts.size >= 3) {
            val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
            if (MULTI_PART_PUBLIC_SUFFIXES.contains(lastTwo)) {
                return "${parts[parts.size - 3]}.$lastTwo"
            }
        }
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else clean
    }

    private fun matchesDomainSet(host: String, set: Set<String>): Boolean {
        if (host.isBlank() || set.isEmpty()) return false
        if (set.contains(host)) return true
        var idx = host.indexOf('.')
        while (idx != -1) {
            val parent = host.substring(idx + 1)
            if (set.contains(parent)) return true
            idx = host.indexOf('.', idx + 1)
        }
        return false
    }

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

        private const val CACHE_FORMAT_VERSION = 3
        private const val MAX_VERDICT_CACHE_ENTRIES = 4096
        private const val MAX_REMOTE_RULES_PER_LIST = 45_000
        private const val SYNC_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private val BARE_TAG_SELECTOR_REGEX = Regex("^[a-zA-Z*]+$")

        private val REMOTE_LIST_SOURCES: Map<String, List<String>> = mapOf(
            LIST_EASYLIST to listOf(
                "https://easylist.to/easylist/easylist.txt",
                "https://cdn.jsdelivr.net/gh/easylist/easylist@master/easylist/easylist_adservers.txt"
            ),
            LIST_EASYPRIVACY to listOf(
                "https://easylist.to/easylist/easyprivacy.txt",
                "https://cdn.jsdelivr.net/gh/easylist/easylist@master/easyprivacy/easyprivacy_trackingservers.txt"
            ),
            LIST_UBLOCK_FILTERS to listOf(
                "https://ublockorigin.github.io/uAssets/filters/filters.txt",
                "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/filters.min.txt",
                "https://ublockorigin.github.io/uAssets/filters/filters-general.txt"
            ),
            LIST_UBLOCK_PRIVACY to listOf(
                "https://ublockorigin.github.io/uAssets/filters/privacy.txt",
                "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/privacy.min.txt"
            ),
            LIST_UBLOCK_BADWARE to listOf(
                "https://ublockorigin.github.io/uAssets/filters/badware.txt",
                "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/badware.txt",
                "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/adblock/popup.txt"
            ),
            LIST_UBLOCK_UNBREAK to listOf(
                "https://ublockorigin.github.io/uAssets/filters/unbreak.txt",
                "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/unbreak.txt"
            ),
            LIST_UBLOCK_QUICKFIXES to listOf(
                "https://ublockorigin.github.io/uAssets/filters/quick-fixes.txt",
                "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/quick-fixes.txt"
            ),
            LIST_HAGEZI_PRO to listOf(
                "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/adblock/pro.txt",
                "https://small.oisd.nl/"
            ),
            LIST_ADGUARD_MOBILE to listOf(
                "https://filters.adtidy.org/android/filters/2.txt",
                "https://filters.adtidy.org/extension/ublock/filters/11.txt",
                "https://filters.adtidy.org/extension/ublock/filters/14.txt"
            ),
            LIST_PETER_LOWE to listOf(
                "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=0"
            ),
            LIST_UBLOCK_ANNOYANCES to listOf(
                "https://ublockorigin.github.io/uAssets/filters/annoyances.txt",
                "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/annoyances.txt",
                "https://ublockorigin.github.io/uAssets/filters/annoyances-overlays.txt"
            )
        )

        private val MULTI_PART_PUBLIC_SUFFIXES: Set<String> = hashSetOf(
            "co.uk", "org.uk", "gov.uk", "ac.uk", "net.uk", "me.uk",
            "com.au", "net.au", "org.au", "edu.au",
            "com.br", "net.br", "org.br",
            "co.jp", "ne.jp", "or.jp", "ac.jp",
            "co.in", "net.in", "org.in", "firm.in", "gen.in", "ind.in",
            "com.pk", "net.pk", "org.pk", "edu.pk",
            "com.cn", "net.cn", "org.cn", "gov.cn",
            "com.tw", "org.tw", "com.hk",
            "co.kr", "or.kr", "com.mx", "org.mx",
            "com.za", "co.za", "co.nz", "net.nz", "org.nz",
            "com.sg", "edu.sg", "com.tr", "com.ar", "com.sa", "com.eg",
            "co.id", "co.th", "com.my", "com.ph", "com.vn", "com.ua", "com.ng"
        )

        private val ORDERED_LIST_IDS: List<String> = listOf(
            LIST_EASYLIST,
            LIST_UBLOCK_FILTERS,
            LIST_ADGUARD_MOBILE,
            LIST_PETER_LOWE,
            LIST_EASYPRIVACY,
            LIST_UBLOCK_PRIVACY,
            LIST_UBLOCK_BADWARE,
            LIST_UBLOCK_ANNOYANCES,
            LIST_UBLOCK_UNBREAK,
            LIST_UBLOCK_QUICKFIXES,
            LIST_HAGEZI_PRO
        )

        val ALL_LIST_IDS: Set<String> = ORDERED_LIST_IDS.toHashSet()

        fun inferResourceType(url: String, headers: Map<String, String>?, isMainFrame: Boolean): ResourceType {
            if (isMainFrame) return ResourceType.DOCUMENT
            val dest = headers?.entries?.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value?.lowercase()
            when (dest) {
                "script" -> return ResourceType.SCRIPT
                "iframe", "frame", "fencedframe" -> return ResourceType.SUBDOCUMENT
                "image" -> return ResourceType.IMAGE
                "style" -> return ResourceType.STYLESHEET
                "font" -> return ResourceType.FONT
                "video", "audio" -> return ResourceType.MEDIA
                "document" -> return ResourceType.DOCUMENT
                "empty" -> return ResourceType.XHR
            }
            val accept = headers?.entries?.firstOrNull { it.key.equals("Accept", true) }?.value?.lowercase().orEmpty()
            val path = url.lowercase().substringBefore('?')
            return when {
                path.endsWith(".js") || path.endsWith(".mjs") || accept.contains("javascript") -> ResourceType.SCRIPT
                path.endsWith(".css") || accept.contains("text/css") -> ResourceType.STYLESHEET
                path.endsWith(".woff2") || path.endsWith(".woff") || path.endsWith(".ttf") ||
                    path.endsWith(".otf") || path.endsWith(".eot") || accept.contains("font/") -> ResourceType.FONT
                path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                    path.endsWith(".gif") || path.endsWith(".webp") || path.endsWith(".svg") ||
                    accept.startsWith("image/") -> ResourceType.IMAGE
                path.endsWith(".mp4") || path.endsWith(".m3u8") || path.endsWith(".mpd") ||
                    path.endsWith(".webm") || path.endsWith(".mp3") || path.endsWith(".aac") ||
                    path.endsWith(".m4a") || accept.startsWith("video/") || accept.startsWith("audio/") -> ResourceType.MEDIA
                else -> ResourceType.OTHER
            }
        }

        /**
         * Advanced uBlock Origin / AdGuard style runtime scriptlet shield:
         * 1. nowoif: intercepts unsolicited window.open() and click-hijack popups opening off-target URLs.
         * 2. aeld + inline property trap: defuses addEventListener AND .onclick/.onmousedown/.ontouchstart popunder traps.
         * 3. elementsFromPoint multi-layer purifier: collapses stacked transparent overlays so clicks hit underlying media/links.
         * 4. Passive vs Link tap classification via UDMBridge.onTapClassified(tapType, absHref) & onRealLinkTapped().
         * 5. Synthetic click & dispatchEvent shield + meta-refresh / dynamic ad script / push service-worker blocker.
         */
        const val EARLY_SHIELD_JS = AdBlockScripts.EARLY_SHIELD_JS
        const val PRIVACY_SHIELD_JS = AdBlockScripts.PRIVACY_SHIELD_JS
        const val QUICK_FIXES_JS = AdBlockScripts.QUICK_FIXES_JS
        const val COSMETIC_ADBLOCK_JS = AdBlockScripts.COSMETIC_ADBLOCK_JS
        const val ELEMENT_HIDE_PICKER_JS = AdBlockScripts.ELEMENT_HIDE_PICKER_JS
        const val DARK_PAGE_CSS_JS = AdBlockScripts.DARK_PAGE_CSS_JS
    }
}
