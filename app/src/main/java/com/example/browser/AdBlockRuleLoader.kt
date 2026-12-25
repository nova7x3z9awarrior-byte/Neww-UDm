package com.example.browser

import android.content.Context
import java.io.File
import okhttp3.OkHttpClient
import okhttp3.Request

internal object AdBlockRuleLoader {
    const val CACHE_FORMAT_VERSION = 4
    const val MAX_REMOTE_RULES_PER_LIST = 45_000
    const val SYNC_INTERVAL_MS = 24L * 60L * 60L * 1000L

    private val BARE_TAG_SELECTOR_REGEX = Regex("^[a-zA-Z*]+$")
    private val UNSAFE_SUBSTRING_CLASS_AD_REGEX =
        Regex("""\[class\*="([a-zA-Z0-9_-]*(?:ad-|ad_|adunit|sticky-ad|bottom-ad|floating-ad|mobile-ad|overlay-ad|ad-overlay|popup-overlay|popunder|popup-ad|interstitial-ad|anchor-ad|exo-ad)[a-zA-Z0-9_-]*)"\]""", RegexOption.IGNORE_CASE)
    private val UNSAFE_SUBSTRING_ID_AD_REGEX =
        Regex("""\[id\*="([a-zA-Z0-9_-]*(?:ad-|ad_|sticky-ad|bottom-ad|floating-ad|mobile-ad|overlay-ad|ad-overlay|exo-)[a-zA-Z0-9_-]*)"\]""", RegexOption.IGNORE_CASE)
    private val UNSAFE_EXACT_GLOBAL_SELECTORS = setOf(
        "a[ping]",
        "[data-zone]",
        ".pum-overlay",
        ".popup-maker",
        "iframe[src*=\"pop\"]"
    )
    private val UNSAFE_SHORT_AD_TOKEN_REGEX = Regex("^(?:ad-|ad_|adunit|exo-)$", RegexOption.IGNORE_CASE)

    val ORDERED_LIST_IDS: List<String> = listOf(
        AdBlockEngine.LIST_EASYLIST,
        AdBlockEngine.LIST_UBLOCK_FILTERS,
        AdBlockEngine.LIST_ADGUARD_MOBILE,
        AdBlockEngine.LIST_PETER_LOWE,
        AdBlockEngine.LIST_EASYPRIVACY,
        AdBlockEngine.LIST_UBLOCK_PRIVACY,
        AdBlockEngine.LIST_UBLOCK_BADWARE,
        AdBlockEngine.LIST_UBLOCK_ANNOYANCES,
        AdBlockEngine.LIST_UBLOCK_UNBREAK,
        AdBlockEngine.LIST_UBLOCK_QUICKFIXES,
        AdBlockEngine.LIST_HAGEZI_PRO
    )

    val ALL_LIST_IDS: Set<String> = ORDERED_LIST_IDS.toHashSet()

    val REMOTE_LIST_SOURCES: Map<String, List<String>> = mapOf(
        AdBlockEngine.LIST_EASYLIST to listOf(
            "https://easylist.to/easylist/easylist.txt",
            "https://cdn.jsdelivr.net/gh/easylist/easylist@master/easylist/easylist_adservers.txt"
        ),
        AdBlockEngine.LIST_EASYPRIVACY to listOf(
            "https://easylist.to/easylist/easyprivacy.txt",
            "https://cdn.jsdelivr.net/gh/easylist/easylist@master/easyprivacy/easyprivacy_trackingservers.txt"
        ),
        AdBlockEngine.LIST_UBLOCK_FILTERS to listOf(
            "https://ublockorigin.github.io/uAssets/filters/filters.txt",
            "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/filters.min.txt",
            "https://ublockorigin.github.io/uAssets/filters/filters-general.txt"
        ),
        AdBlockEngine.LIST_UBLOCK_PRIVACY to listOf(
            "https://ublockorigin.github.io/uAssets/filters/privacy.txt",
            "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/privacy.min.txt"
        ),
        AdBlockEngine.LIST_UBLOCK_BADWARE to listOf(
            "https://ublockorigin.github.io/uAssets/filters/badware.txt",
            "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/badware.txt",
            "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/adblock/popup.txt"
        ),
        AdBlockEngine.LIST_UBLOCK_UNBREAK to listOf(
            "https://ublockorigin.github.io/uAssets/filters/unbreak.txt",
            "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/unbreak.txt"
        ),
        AdBlockEngine.LIST_UBLOCK_QUICKFIXES to listOf(
            "https://ublockorigin.github.io/uAssets/filters/quick-fixes.txt",
            "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/quick-fixes.txt"
        ),
        AdBlockEngine.LIST_HAGEZI_PRO to listOf(
            "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/adblock/pro.txt",
            "https://small.oisd.nl/"
        ),
        AdBlockEngine.LIST_ADGUARD_MOBILE to listOf(
            "https://filters.adtidy.org/android/filters/2.txt",
            "https://filters.adtidy.org/extension/ublock/filters/11.txt",
            "https://filters.adtidy.org/extension/ublock/filters/14.txt"
        ),
        AdBlockEngine.LIST_PETER_LOWE to listOf(
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=0"
        ),
        AdBlockEngine.LIST_UBLOCK_ANNOYANCES to listOf(
            "https://ublockorigin.github.io/uAssets/filters/annoyances.txt",
            "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssetsCDN@main/filters/annoyances.txt",
            "https://ublockorigin.github.io/uAssets/filters/annoyances-overlays.txt"
        )
    )

    fun buildCoreBucketsOnly(): Map<String, FilterBucket> {
        val map = ALL_LIST_IDS.associateWith { FilterBucket() }
        seedCoreDefaults(map)
        return map
    }

    fun buildFreshBuckets(
        context: Context?,
        cacheDir: File?,
        includeDiskCache: Boolean = true
    ): Map<String, FilterBucket> {
        val map = ALL_LIST_IDS.associateWith { FilterBucket() }
        seedCoreDefaults(map)
        if (context != null) {
            loadBundledRules(context, map)
        } else {
            loadJvmAssetFallback(map)
        }
        if (includeDiskCache && cacheDir != null) {
            loadCachedRulesFromDisk(cacheDir, map)
        }
        return map
    }

    fun readCacheVersion(cacheDir: File?): Int {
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

    fun readLastSyncTimestamp(cacheDir: File?): Long {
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

    fun writeLastSyncTimestamp(cacheDir: File, tsMs: Long, updatedLists: Int) {
        runCatching {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            File(cacheDir, "sync_meta.txt").writeText(
                "cacheVersion=$CACHE_FORMAT_VERSION\nlastUpdatedMs=$tsMs\nupdatedLists=$updatedLists\n"
            )
        }
    }

    fun loadCachedRulesFromDisk(cacheDir: File, target: Map<String, FilterBucket>) {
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

    fun downloadListToCache(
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

    fun isCommentLine(line: String): Boolean =
        line.isEmpty() || line.startsWith("!") || (line.startsWith("#") && !line.startsWith("##") && !line.startsWith("#@#"))

    fun isSupportedRemoteRuleLine(trimmed: String): Boolean {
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
        if (!hasDomainScope && UNSAFE_EXACT_GLOBAL_SELECTORS.contains(selector.lowercase())) {
            return true
        }
        return false
    }

    internal fun sanitizeCosmeticSelectors(selector: String, hasDomainScope: Boolean): List<String> {
        val trimmed = selector.trim()
        if (isInvalidCosmeticSelector(trimmed, hasDomainScope)) return emptyList()
        if (hasDomainScope) return listOf(trimmed)

        // Prevent bare substring attribute rules from hiding legitimate words like
        // "download-container", "upload-wrapper", "load-banner", "read-slot", "mobile-add-btn", "nexo-btn".
        val lower = trimmed.lowercase()
        if (lower.startsWith("[class*=\"") && lower.endsWith("\"]")) {
            val match = UNSAFE_SUBSTRING_CLASS_AD_REGEX.matchEntire(trimmed)
            if (match != null) {
                val token = match.groupValues[1]
                // Skip overly generic bare prefix rules like [class*="ad-"] / [class*="ad_"]
                if (UNSAFE_SHORT_AD_TOKEN_REGEX.matches(token) && !token.equals("adunit", ignoreCase = true)) {
                    return emptyList()
                }
                // Preserve exact IAB ad dimension selectors such as ad-300x250
                if (Regex("""\d{2,4}x\d{2,4}""").containsMatchIn(token)) {
                    return listOf(trimmed)
                }
                if (token.endsWith("-ad", ignoreCase = true)) {
                    return listOf(".$token", "[class^=\"$token-\"]", "[class*=\" $token-\"]")
                }
                return listOf("[class^=\"$token\"]", "[class*=\" $token\"]")
            }
        }
        if (lower.startsWith("[id*=\"") && lower.endsWith("\"]")) {
            val match = UNSAFE_SUBSTRING_ID_AD_REGEX.matchEntire(trimmed)
            if (match != null) {
                val token = match.groupValues[1]
                if (UNSAFE_SHORT_AD_TOKEN_REGEX.matches(token)) {
                    return if (token.equals("exo-", ignoreCase = true)) listOf(".exo-ad", "[id^=\"exo-ad-\"]", "#exo-ad") else emptyList()
                }
                if (Regex("""\d{2,4}x\d{2,4}""").containsMatchIn(token)) {
                    return listOf(trimmed)
                }
                if (token.endsWith("-ad", ignoreCase = true)) {
                    return listOf("#$token", "[id^=\"$token-\"]")
                }
                return listOf("[id^=\"$token\"]")
            }
        }
        return listOf(trimmed)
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

    private fun parseRulesSequence(lines: Sequence<String>, target: Map<String, FilterBucket>) {
        var sectionListId = ""
        lines.forEach { raw ->
            val line = raw.trim()
            if (isCommentLine(line)) return@forEach
            if (line.startsWith("[") && line.endsWith("]")) {
                sectionListId = when (line.uppercase()) {
                    "[EASYLIST]", "[AD]" -> AdBlockEngine.LIST_EASYLIST
                    "[UBLOCK_FILTERS]", "[POPUP]" -> AdBlockEngine.LIST_UBLOCK_FILTERS
                    "[EASYPRIVACY]", "[TRACKER]" -> AdBlockEngine.LIST_EASYPRIVACY
                    "[UBLOCK_PRIVACY]" -> AdBlockEngine.LIST_UBLOCK_PRIVACY
                    "[UBLOCK_BADWARE]" -> AdBlockEngine.LIST_UBLOCK_BADWARE
                    "[UBLOCK_UNBREAK]" -> AdBlockEngine.LIST_UBLOCK_UNBREAK
                    "[UBLOCK_QUICKFIXES]" -> AdBlockEngine.LIST_UBLOCK_QUICKFIXES
                    "[HAGEZI_PRO]" -> AdBlockEngine.LIST_HAGEZI_PRO
                    "[ADGUARD_MOBILE]", "[ADGUARD]" -> AdBlockEngine.LIST_ADGUARD_MOBILE
                    "[PETER_LOWE]" -> AdBlockEngine.LIST_PETER_LOWE
                    "[UBLOCK_ANNOYANCES]", "[ANNOYANCES]" -> AdBlockEngine.LIST_UBLOCK_ANNOYANCES
                    "[PATH]" -> AdBlockEngine.LIST_EASYLIST
                    else -> ""
                }
                return@forEach
            }
            val bucket = target[sectionListId] ?: return@forEach
            parseRuleLine(line, sectionListId, bucket)
        }
    }

    fun parseRuleLine(rawLine: String, listId: String, bucket: FilterBucket) {
        val line = rawLine.trim()
        if (isCommentLine(line)) return
        if (line.contains("#$#") || line.contains("#@$#") || line.contains("#%#") ||
            line.contains("#@%#") || line.contains("#?#") || line.contains("#@?#") || line.contains("$$")
        ) {
            return
        }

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
            val sanitized = sanitizeCosmeticSelectors(selector, hasDomainScope = positives.isNotEmpty())
            if (sanitized.isEmpty()) return
            for (safeSelector in sanitized) {
                if (domainsPart.isEmpty()) {
                    bucket.cosmeticSelectors.add(safeSelector)
                } else {
                    if (positives.isEmpty() && negatives.isNotEmpty()) {
                        bucket.cosmeticSelectors.add(safeSelector)
                    } else {
                        positives.forEach { dom ->
                            bucket.domainCosmetics.getOrPut(dom) { linkedSetOf() }.add(safeSelector)
                        }
                    }
                    if (negatives.isNotEmpty()) {
                        bucket.cosmeticNegatedSelectors.getOrPut(safeSelector) { hashSetOf() }.addAll(negatives)
                    }
                }
            }
            return
        }

        if (line.startsWith("\$removeparam=", ignoreCase = true)) {
            val param = line.substringAfter('=').trim().lowercase()
            if (param.isNotEmpty() && !param.startsWith("/") && !param.startsWith("~")) {
                bucket.removeParams.add(param)
            }
            return
        }

        val isException = line.startsWith("@@") ||
            listId == AdBlockEngine.LIST_UBLOCK_UNBREAK ||
            listId == AdBlockEngine.LIST_UBLOCK_QUICKFIXES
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
                    else -> unsupportedModifier = true
                }
            }
        }

        if (unsupportedModifier || hasRemoveParam || body.isEmpty()) return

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
                        '|' -> flushSeg()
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

    private fun seedCoreDefaults(target: Map<String, FilterBucket>) {
        val easy = target.getValue(AdBlockEngine.LIST_EASYLIST)
        listOf(
            "||doubleclick.net^", "||googlesyndication.com^", "||googleadservices.com^",
            "||adservice.google.com^", "||2mdn.net^", "||amazon-adsystem.com^",
            "||adnxs.com^", "||pubmatic.com^", "||rubiconproject.com^", "||openx.net^",
            "||criteo.com^", "||criteo.net^", "||taboola.com^", "||outbrain.com^",
            "||mgid.com^", "||revcontent.com^", "||teads.tv^", "||adsafeprotected.com^",
            "||doubleverify.com^", "||moatads.com^", "/pagead/", "/aclk?", "/adserver",
            "/vast.xml", "/vmap.xml", "/prebid", "##.adsbygoogle", "##[id^=\"div-gpt-ad\"]"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_EASYLIST, easy) }

        val ubo = target.getValue(AdBlockEngine.LIST_UBLOCK_FILTERS)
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
            "/pop.js\$third-party,script", "/popunder", "/popup.js\$third-party,script",
            "/inpage.js\$third-party,script", "/interstitial.js\$third-party,script",
            "/vignette.js\$third-party,script", "/underpop.js\$third-party,script",
            "/popads.js", "/popcash.js", "/adsterra.js",
            "/monetag.js", "/apu.php\$third-party", "/afu.php\$third-party", "/ntfc.php\$third-party",
            "/invoke.js\$third-party,script",
            "||deloton.com^", "||thaudray.com^", "||propu.sh^", "||in-page-push.com^",
            "/[a-f0-9]{12,}/invoke\\.js/", "/\\/(apu|afu|ntfc|pop|popunder|inpage|push|clk)\\.php/\$third-party",
            "/[?&](zoneid|adzone|bannerid|popunder|vast_tag|subid\\d*|click_?id|aff_?id|pub_?id|offer_?id|ymid)=/\$popup,third-party",
            "/^https?:\\/\\/[^/]*\\.(?:top|xyz|click|bid|loan|win|vip|icu|cfd|sbs|buzz)\\/(?:c|r|go|out|clk|pop|afu|apu|s|track|redirect|offer)\\b/\$popup,third-party",
            "/\\/400\\/\\d{5,}/\$third-party,script,popup,document",
            "##[class^=\"popup-overlay\"]", "##[class*=\" popup-overlay\"]",
            "##[class^=\"popunder\"]", "##[class*=\" popunder\"]"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_UBLOCK_FILTERS, ubo) }

        val ep = target.getValue(AdBlockEngine.LIST_EASYPRIVACY)
        listOf(
            "||google-analytics.com^", "||analytics.google.com^", "||googletagmanager.com^",
            "||scorecardresearch.com^", "||quantserve.com^", "||hotjar.com^", "||clarity.ms^",
            "||mixpanel.com^", "||segment.io^", "||amplitude.com^", "||branch.io^",
            "||appsflyer.com^", "||adjust.com^", "||newrelic.com^", "||fullstory.com^",
            "/g/collect?", "/pixel.gif", "/beacon.gif"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_EASYPRIVACY, ep) }

        val up = target.getValue(AdBlockEngine.LIST_UBLOCK_PRIVACY)
        listOf(
            "||connect.facebook.net^", "||pixel.facebook.com^", "||analytics.twitter.com^",
            "||analytics.x.com^", "||analytics.tiktok.com^", "||fingerprintjs.com^",
            "||fpjs.io^", "||perimeterx.net^", "/tr?id=", "/fbevents.js", "/gtag/js"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_UBLOCK_PRIVACY, up) }
        up.removeParams.addAll(AdBlockThreatDetector.DEFAULT_TRACKING_PARAMS)

        val bad = target.getValue(AdBlockEngine.LIST_UBLOCK_BADWARE)
        listOf(
            "||coinhive.com^", "||coin-hive.com^", "||authedmine.com^", "||cryptoloot.pro^",
            "||adf.ly^\$document,popup", "||ouo.io^\$document,popup", "||shrinkme.io^\$document,popup",
            "||gplinks.in^\$document,popup", "||linkvertise.com^\$document,popup", "||fakeupdate.net^"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_UBLOCK_BADWARE, bad) }

        val unbreak = target.getValue(AdBlockEngine.LIST_UBLOCK_UNBREAK)
        listOf(
            "@@||google.com^", "@@||accounts.google.com^", "@@||apis.google.com^",
            "@@||gstatic.com^", "@@||googleapis.com^",
            "@@||ssl.gstatic.com^", "@@||fonts.googleapis.com^", "@@||fonts.gstatic.com^",
            "@@||youtube.com^", "@@||googlevideo.com^", "@@||github.com^",
            "@@||cloudflare.com^", "@@||cdn.jsdelivr.net^", "@@||unpkg.com^",
            "@@||recaptcha.net^", "@@||hcaptcha.com^", "@@||challenges.cloudflare.com^",
            "@@||js.stripe.com^", "@@||checkout.stripe.com^", "@@||paypal.com^",
            "@@||paypalobjects.com^", "@@||razorpay.com^", "@@||adyen.com^"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_UBLOCK_UNBREAK, unbreak) }

        val quick = target.getValue(AdBlockEngine.LIST_UBLOCK_QUICKFIXES)
        listOf(
            "@@||reddit.com^", "@@||x.com^", "@@||twitter.com^", "@@||instagram.com^",
            "@@||tiktok.com^", "@@||facebook.com^", "@@||discord.com^", "@@||telegram.org^",
            "@@||t.me^", "@@||mediafire.com^", "@@||pixeldrain.com^", "@@||gofile.io^"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_UBLOCK_QUICKFIXES, quick) }

        val hag = target.getValue(AdBlockEngine.LIST_HAGEZI_PRO)
        listOf(
            "||app-measurement.com^", "||crashlytics.com^", "||telemetry.microsoft.com^",
            "||events.data.microsoft.com^", "||metrics.icloud.com^", "||metrics.apple.com^",
            "||cloudflareinsights.com^", "||sentry.io^", "||samsungads.com^", "||onesignal.com^"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_HAGEZI_PRO, hag) }

        val adg = target.getValue(AdBlockEngine.LIST_ADGUARD_MOBILE)
        listOf(
            "||ads.mopub.com^", "||adcolony.com^", "||applovin.com^", "||unityads.unity3d.com^",
            "||ironsrc.com^", "||is.com^", "||vungle.com^", "||chartboost.com^",
            "||inmobi.com^", "||startappservice.com^", "||fyber.com^", "||tapjoy.com^",
            "##.smartbanner", "##.app-install-banner"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_ADGUARD_MOBILE, adg) }

        val plowe = target.getValue(AdBlockEngine.LIST_PETER_LOWE)
        listOf(
            "||adzerk.net^", "||buysellads.com^", "||carbonads.net^", "||revsci.net^",
            "||serving-sys.com^", "||tradedoubler.com^", "||webtrendslive.com^", "||yieldmanager.com^"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_PETER_LOWE, plowe) }

        val annoy = target.getValue(AdBlockEngine.LIST_UBLOCK_ANNOYANCES)
        listOf(
            "||sumome.com^", "||optinmonster.com^", "||privy.com^", "||hellobar.com^",
            "##.newsletter-popup", "##[class*=\"exit-intent\"]", "##[class*=\"app-upsell\"]",
            "##[class*=\"vpn-banner\"]", "##[class*=\"offer-banner\"]", "##[class*=\"promo-popup\"]"
        ).forEach { parseRuleLine(it, AdBlockEngine.LIST_UBLOCK_ANNOYANCES, annoy) }
    }
}
