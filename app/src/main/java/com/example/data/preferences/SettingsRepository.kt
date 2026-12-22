package com.example.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import org.json.JSONArray
import org.json.JSONObject

private val Context.udmDataStore: DataStore<Preferences> by preferencesDataStore(name = "udm_settings")

enum class ThemeMode(val label: String) {
    OLED("OLED"),
    DIM("Dim"),
    LIGHT("Light"),
    SYSTEM("System")
}

enum class AccentPreset(val label: String) {
    ORANGE("Orange"),
    LIME("Lime"),
    CYAN("Cyan"),
    PINK("Pink"),
    VIOLET("Violet"),
    BLUE("Blue"),
    AMBER("Amber"),
    MINT("Mint")
}

enum class DownloadPageStyle(val label: String) {
    COMPACT("Compact"),
    DETAILED("Detailed")
}

enum class NameLinesOption(val label: String, val maxLines: Int) {
    ONE("1", 1),
    TWO("2", 2),
    THREE("3", 3),
    FULL("Full", Int.MAX_VALUE)
}

enum class PopupPolicy(val label: String) {
    ASK_ME("Ask me"),
    ALWAYS_BLOCK("Always block"),
    ALWAYS_ALLOW("Always allow")
}

enum class PostQueueAction(val label: String) {
    NONE("Nothing"),
    NOTIFY_ONLY("Notify only"),
    VIBRATE_AND_SOUND("Sound & vibrate"),
    CLOSE_APP_WHEN_DONE("Close app")
}

enum class ProtectionMode(val label: String, val description: String) {
    STANDARD("Standard", "Balanced advertising, tracking, pop-up, and redirect protection."),
    STRICT("Strict", "Aggressive ad/tracker blocking with stricter suspicious navigation rules."),
    DISABLED("Disabled", "Protection turned off globally; use per-site settings as needed.")
}

enum class RedirectProtectionMode(val label: String, val description: String) {
    STANDARD("Standard", "Intelligent detection with confirmation alert for suspicious redirects."),
    STRICT("Strict", "More aggressive confirmation for unexpected JavaScript and cross-site redirects."),
    DISABLED("Disabled", "Turn off redirect confirmation alerts; confirmed malware blocks remain active.")
}

data class CustomSearchEngine(
    val name: String,
    val urlTemplate: String
)

data class SearchSourceItem(
    val name: String,
    val enabled: Boolean
)

data class FilterListConfig(
    val id: String,
    val name: String,
    val description: String,
    val enabled: Boolean = true
)

val DEFAULT_FILTER_LISTS = listOf(
    FilterListConfig("easylist", "EasyList", "Ads on most websites.", true),
    FilterListConfig("ublock_filters", "uBlock Origin filters", "More ads and pop-ups that EasyList misses.", true),
    FilterListConfig("adguard_mobile", "AdGuard Mobile & Base Ads", "Blocks mobile ad networks, app-install banners, and pop-ups.", true),
    FilterListConfig("peter_lowe", "Peter Lowe's Ad & Tracking List", "Compact, high-precision host blocklist for ads and trackers.", true),
    FilterListConfig("easyprivacy", "EasyPrivacy", "Trackers that follow you from site to site.", true),
    FilterListConfig("ublock_privacy", "uBlock Origin privacy", "More trackers, and tracking added to links.", true),
    FilterListConfig("ublock_badware", "uBlock Origin badware", "Sites known for scams and malware.", true),
    FilterListConfig("ublock_annoyances", "uBlock Origin Annoyances", "Pop-up overlays, newsletter prompts, and floating boxes.", true),
    FilterListConfig("ublock_unbreak", "uBlock Origin unbreak", "Lets through what sites need to work.", true),
    FilterListConfig("ublock_quickfixes", "uBlock Origin quick fixes", "Fixes for sites the other lists break, often the same day.", true),
    FilterListConfig("hagezi_pro", "HaGeZi Pro: trackers and telemetry", "Tracking, telemetry and ad servers that DNS blockers catch.", true)
)

data class SiteProtectionConfig(
    val adBlocking: Boolean = true,
    val trackerBlocking: Boolean = true,
    val cosmeticFiltering: Boolean = true,
    val popupBlocking: Boolean = true,
    val redirectBlocking: Boolean = true,
    val thirdPartyCookies: Boolean = false
)

data class UdmSettings(
    // App
    val appVersion: String = BuildConfig.VERSION_NAME,
    val buildNumber: String = BuildConfig.VERSION_CODE.toString(),
    val updateFrequency: String = "Checks daily",
    val lastCheckedUpdates: String = "Today",
    val totalDownloadedBytes: Long = 0L,
    val completedCount: Int = 0,
    val showOnboardingTips: Boolean = true,

    // Appearance
    val themeMode: ThemeMode = ThemeMode.OLED,
    val accentPreset: AccentPreset = AccentPreset.ORANGE,
    val downloadPageStyle: DownloadPageStyle = DownloadPageStyle.COMPACT,
    val nameLines: NameLinesOption = NameLinesOption.TWO,
    val speedTotals: Boolean = true,
    val showFileIcons: Boolean = true,

    // Assistant
    val assistantEnabled: Boolean = true,
    val assistantMode: String = "Smart Local",

    // Browser -> General
    val searchEngine: String = "Google",
    val customSearchEngines: List<CustomSearchEngine> = emptyList(),
    val textSizePct: Int = 100,
    val darkPages: Boolean = true,
    val desktopSiteByDefault: Boolean = false,
    val perSiteDesktopMode: Map<String, Boolean> = emptyMap(),
    val startPageMode: String = "Often visited sites · Bookmarks",

    // Browser -> Privacy & Ads
    val privateBrowsingDefault: Boolean = false,
    val saveHistory: Boolean = true,
    val protectionMode: ProtectionMode = ProtectionMode.STANDARD,
    val redirectProtectionMode: RedirectProtectionMode = RedirectProtectionMode.STANDARD,
    val adBlocking: Boolean = true,
    val filterListsCount: Int = DEFAULT_FILTER_LISTS.size,
    val filterLists: List<FilterListConfig> = DEFAULT_FILTER_LISTS,
    val allowedSites: List<String> = emptyList(),
    val siteProtections: Map<String, SiteProtectionConfig> = emptyMap(),
    val allowedRedirectPairs: Map<String, Set<String>> = emptyMap(),
    val blockedRedirectPairs: Map<String, Set<String>> = emptyMap(),
    val allowedRedirectDomains: List<String> = emptyList(),
    val blockedRedirectDomains: List<String> = emptyList(),
    val popupPolicy: PopupPolicy = PopupPolicy.ASK_ME,
    val blockPopups: Boolean = true,

    // Browser -> More
    val hideSmallFilesInFindVideos: Boolean = true,
    val minVideoFileSizeLabel: String = "1 MB",
    val minVideoFileSizeBytes: Long = 1024L * 1024L,
    val defaultFilesCategory: String = "Video",
    val cloudflareDns: Boolean = true,
    val tryHttpsFirst: Boolean = true,
    val pullToRefresh: Boolean = true,
    val autoRotateFullscreen: Boolean = true,
    val smartVideoOrientation: Boolean = false,

    // Notifications & Backup
    val notificationsEnabled: Boolean = true,
    val notifyOnComplete: Boolean = true,
    val notifyOnError: Boolean = true,
    val backupIncludeDownloads: Boolean = true,
    val lastBackupLabel: String = "Never",

    // Finding things
    val searchSources: List<SearchSourceItem> = listOf(
        SearchSourceItem("HLS Stream Sniffer", true),
        SearchSourceItem("DASH Manifest Parser", true),
        SearchSourceItem("HTML5 Video DOM Hook", true),
        SearchSourceItem("Fetch & XHR Interceptor", true),
        SearchSourceItem("Direct Media Headers", true),
        SearchSourceItem("Audio & Document Filter", true)
    ),
    val autoDownloadEnabled: Boolean = false,
    val autoDownloadWifiOnly: Boolean = true,
    val subtitlesEnabled: Boolean = true,
    val subtitlesLanguage: String = "English (EN)",

    // Transfers
    val partsCount: Int = 6,
    val chunksPerPart: Int = 8,
    val autoRetry: Boolean = true,
    val videoSiteMode: String = "Video",
    val videoSiteQuality: String = "1080p",
    val speedLimitLabel: String = "Unlimited",
    val speedLimitBytesPerSec: Long = 0L,
    val maxConcurrentDownloads: Int = 2,
    val maxHttpRequests: Int = 16,
    val maxHttpRequestsPerHost: Int = 8,
    val storagePath: String = "Download/UDM",
    val askBeforeSave: Boolean = false,
    val schedulingEnabled: Boolean = false,
    val scheduleStartTime: String = "01:00",
    val scheduleEndTime: String = "06:00",
    val watchedUrls: List<String> = emptyList(),
    val clipboardWatch: Boolean = false,
    val postQueueAction: PostQueueAction = PostQueueAction.NOTIFY_ONLY,
    val ffmpegEngineEnabled: Boolean = true,
    val defaultRemuxContainer: String = "auto",

    // Network & Power
    val networkMode: String = "Any network",
    val meteredWarning: Boolean = true,
    val pauseBelowBatteryPct: Int = 20,
    val onlyWhenCharging: Boolean = false,

    // Password Manager lock PIN (empty = unlocked or unset)
    val vaultPin: String = ""
)

class SettingsRepository(private val context: Context) {
    private val settingsJsonKey = stringPreferencesKey("udm_settings_json")
    private val savedTabsJsonKey = stringPreferencesKey("saved_browser_tabs_json")

    @Volatile
    private var cachedSettings: UdmSettings? = null

    val settingsFlow: Flow<UdmSettings> = context.udmDataStore.data
        .map { prefs ->
            val raw = prefs[settingsJsonKey]
            if (raw.isNullOrBlank()) UdmSettings() else decodeSettings(raw)
        }
        .distinctUntilChanged()
        .onEach { cachedSettings = it }

    suspend fun getCurrent(): UdmSettings = cachedSettings ?: settingsFlow.first().also { cachedSettings = it }

    suspend fun update(transform: (UdmSettings) -> UdmSettings) {
        context.udmDataStore.edit { prefs ->
            val current = prefs[settingsJsonKey]?.let { decodeSettings(it) } ?: UdmSettings()
            val next = transform(current)
            prefs[settingsJsonKey] = encodeSettings(next)
            cachedSettings = next
        }
    }

    suspend fun exportJson(downloadsJson: JSONArray? = null): String {
        val current = getCurrent()
        val sanitized = current.copy(vaultPin = "")
        val root = JSONObject()
        root.put("settings", JSONObject(encodeSettings(sanitized)))
        if (downloadsJson != null && current.backupIncludeDownloads) {
            root.put("downloads", downloadsJson)
        }
        return root.toString(2)
    }

    suspend fun importJson(raw: String): Boolean {
        return runCatching {
            val root = JSONObject(raw)
            val settingsObj = if (root.has("settings")) root.getJSONObject("settings") else root
            val parsed = decodeSettings(settingsObj.toString())
            context.udmDataStore.edit { prefs ->
                val existingPin = prefs[settingsJsonKey]?.let { decodeSettings(it).vaultPin }.orEmpty()
                val merged = if (parsed.vaultPin.isBlank() && existingPin.isNotBlank()) {
                    parsed.copy(vaultPin = existingPin)
                } else {
                    parsed
                }
                prefs[settingsJsonKey] = encodeSettings(merged)
                cachedSettings = merged
            }
            true
        }.getOrDefault(false)
    }

    suspend fun saveBrowserTabsJson(json: String) {
        context.udmDataStore.edit { prefs ->
            prefs[savedTabsJsonKey] = json
        }
    }

    suspend fun loadBrowserTabsJson(): String? {
        return runCatching {
            context.udmDataStore.data.first()[savedTabsJsonKey]
        }.getOrNull()
    }

    companion object {
        private val NON_NUMERIC_REGEX = Regex("[^0-9.]")

        fun parseSizeBytes(label: String): Long {
            val clean = label.trim().uppercase()
            val num = clean.replace(NON_NUMERIC_REGEX, "").toDoubleOrNull() ?: return 1024L * 1024L
            return when {
                clean.contains("GB") -> (num * 1024L * 1024L * 1024L).toLong()
                clean.contains("MB") -> (num * 1024L * 1024L).toLong()
                clean.contains("KB") -> (num * 1024L).toLong()
                else -> num.toLong()
            }
        }

        fun parseSpeedLimitBytes(label: String): Long {
            return when {
                label.equals("Unlimited", ignoreCase = true) -> 0L
                label.contains("MB/s", ignoreCase = true) -> {
                    val v = label.replace(NON_NUMERIC_REGEX, "").toDoubleOrNull() ?: 0.0
                    (v * 1024L * 1024L).toLong()
                }
                label.contains("KB/s", ignoreCase = true) -> {
                    val v = label.replace(NON_NUMERIC_REGEX, "").toDoubleOrNull() ?: 0.0
                    (v * 1024L).toLong()
                }
                else -> 0L
            }
        }
    }

    private fun encodeSettings(s: UdmSettings): String {
        val obj = JSONObject()
        obj.put("updateFrequency", s.updateFrequency)
        obj.put("lastCheckedUpdates", s.lastCheckedUpdates)
        obj.put("totalDownloadedBytes", s.totalDownloadedBytes)
        obj.put("completedCount", s.completedCount)
        obj.put("showOnboardingTips", s.showOnboardingTips)
        obj.put("themeMode", s.themeMode.name)
        obj.put("accentPreset", s.accentPreset.name)
        obj.put("downloadPageStyle", s.downloadPageStyle.name)
        obj.put("nameLines", s.nameLines.name)
        obj.put("speedTotals", s.speedTotals)
        obj.put("showFileIcons", s.showFileIcons)
        obj.put("assistantEnabled", s.assistantEnabled)
        obj.put("assistantMode", s.assistantMode)
        obj.put("searchEngine", s.searchEngine)
        obj.put("customSearchEngines", JSONArray().apply {
            s.customSearchEngines.forEach {
                put(JSONObject().put("name", it.name).put("url", it.urlTemplate))
            }
        })
        obj.put("textSizePct", s.textSizePct)
        obj.put("darkPages", s.darkPages)
        obj.put("desktopSiteByDefault", s.desktopSiteByDefault)
        obj.put("perSiteDesktopMode", JSONObject().apply {
            s.perSiteDesktopMode.forEach { (host, desktop) -> put(host, desktop) }
        })
        obj.put("startPageMode", s.startPageMode)
        obj.put("privateBrowsingDefault", s.privateBrowsingDefault)
        obj.put("saveHistory", s.saveHistory)
        obj.put("protectionMode", s.protectionMode.name)
        obj.put("redirectProtectionMode", s.redirectProtectionMode.name)
        obj.put("adBlocking", s.adBlocking)
        obj.put("filterListsCount", s.filterLists.count { it.enabled })
        obj.put("filterLists", JSONArray().apply {
            s.filterLists.forEach {
                put(JSONObject().put("id", it.id).put("enabled", it.enabled))
            }
        })
        obj.put("allowedSites", JSONArray(s.allowedSites))
        obj.put("siteProtections", JSONObject().apply {
            s.siteProtections.forEach { (host, cfg) ->
                put(
                    host,
                    JSONObject()
                        .put("adBlocking", cfg.adBlocking)
                        .put("trackerBlocking", cfg.trackerBlocking)
                        .put("cosmeticFiltering", cfg.cosmeticFiltering)
                        .put("popupBlocking", cfg.popupBlocking)
                        .put("redirectBlocking", cfg.redirectBlocking)
                        .put("thirdPartyCookies", cfg.thirdPartyCookies)
                )
            }
        })
        obj.put("allowedRedirectPairs", JSONObject().apply {
            s.allowedRedirectPairs.forEach { (src, targets) ->
                put(src, JSONArray(targets.toList()))
            }
        })
        obj.put("blockedRedirectPairs", JSONObject().apply {
            s.blockedRedirectPairs.forEach { (src, targets) ->
                put(src, JSONArray(targets.toList()))
            }
        })
        obj.put("allowedRedirectDomains", JSONArray(s.allowedRedirectDomains))
        obj.put("blockedRedirectDomains", JSONArray(s.blockedRedirectDomains))
        obj.put("popupPolicy", s.popupPolicy.name)
        obj.put("blockPopups", s.blockPopups)
        obj.put("hideSmallFilesInFindVideos", s.hideSmallFilesInFindVideos)
        obj.put("minVideoFileSizeLabel", s.minVideoFileSizeLabel)
        obj.put("minVideoFileSizeBytes", s.minVideoFileSizeBytes)
        obj.put("defaultFilesCategory", s.defaultFilesCategory)
        obj.put("cloudflareDns", s.cloudflareDns)
        obj.put("tryHttpsFirst", s.tryHttpsFirst)
        obj.put("pullToRefresh", s.pullToRefresh)
        obj.put("autoRotateFullscreen", s.autoRotateFullscreen)
        obj.put("smartVideoOrientation", s.smartVideoOrientation)
        obj.put("notificationsEnabled", s.notificationsEnabled)
        obj.put("notifyOnComplete", s.notifyOnComplete)
        obj.put("notifyOnError", s.notifyOnError)
        obj.put("backupIncludeDownloads", s.backupIncludeDownloads)
        obj.put("lastBackupLabel", s.lastBackupLabel)
        obj.put("searchSources", JSONArray().apply {
            s.searchSources.forEach {
                put(JSONObject().put("name", it.name).put("enabled", it.enabled))
            }
        })
        obj.put("autoDownloadEnabled", s.autoDownloadEnabled)
        obj.put("autoDownloadWifiOnly", s.autoDownloadWifiOnly)
        obj.put("subtitlesEnabled", s.subtitlesEnabled)
        obj.put("subtitlesLanguage", s.subtitlesLanguage)
        obj.put("partsCount", s.partsCount)
        obj.put("chunksPerPart", s.chunksPerPart)
        obj.put("autoRetry", s.autoRetry)
        obj.put("videoSiteMode", s.videoSiteMode)
        obj.put("videoSiteQuality", s.videoSiteQuality)
        obj.put("speedLimitLabel", s.speedLimitLabel)
        obj.put("speedLimitBytesPerSec", s.speedLimitBytesPerSec)
        obj.put("maxConcurrentDownloads", s.maxConcurrentDownloads)
        obj.put("maxHttpRequests", s.maxHttpRequests)
        obj.put("maxHttpRequestsPerHost", s.maxHttpRequestsPerHost)
        obj.put("storagePath", s.storagePath)
        obj.put("askBeforeSave", s.askBeforeSave)
        obj.put("schedulingEnabled", s.schedulingEnabled)
        obj.put("scheduleStartTime", s.scheduleStartTime)
        obj.put("scheduleEndTime", s.scheduleEndTime)
        obj.put("watchedUrls", JSONArray(s.watchedUrls))
        obj.put("clipboardWatch", s.clipboardWatch)
        obj.put("postQueueAction", s.postQueueAction.name)
        obj.put("ffmpegEngineEnabled", s.ffmpegEngineEnabled)
        obj.put("defaultRemuxContainer", s.defaultRemuxContainer)
        obj.put("networkMode", s.networkMode)
        obj.put("meteredWarning", s.meteredWarning)
        obj.put("pauseBelowBatteryPct", s.pauseBelowBatteryPct)
        obj.put("onlyWhenCharging", s.onlyWhenCharging)
        obj.put("vaultPin", s.vaultPin)
        return obj.toString()
    }

    private fun decodeSettings(raw: String): UdmSettings {
        val d = UdmSettings()
        return runCatching {
            val o = JSONObject(raw)
            val customEngines = buildList {
                val arr = o.optJSONArray("customSearchEngines")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        add(CustomSearchEngine(item.optString("name"), item.optString("url")))
                    }
                }
            }
            val allowed = buildList {
                val arr = o.optJSONArray("allowedSites")
                if (arr != null) {
                    for (i in 0 until arr.length()) add(arr.optString(i))
                }
            }
            val sources = if (o.has("searchSources")) {
                buildList {
                    val arr = o.optJSONArray("searchSources")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            add(SearchSourceItem(item.optString("name"), item.optBoolean("enabled", true)))
                        }
                    }
                }.ifEmpty { d.searchSources }
            } else d.searchSources

            val watches = buildList {
                val arr = o.optJSONArray("watchedUrls")
                if (arr != null) {
                    for (i in 0 until arr.length()) add(arr.optString(i))
                }
            }

            val decodedFilterLists = if (o.has("filterLists")) {
                val enabledById = mutableMapOf<String, Boolean>()
                val arr = o.optJSONArray("filterLists")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        enabledById[item.optString("id")] = item.optBoolean("enabled", true)
                    }
                }
                DEFAULT_FILTER_LISTS.map { def ->
                    def.copy(enabled = enabledById[def.id] ?: def.enabled)
                }
            } else d.filterLists

            fun decodeRedirectPairsMap(key: String): Map<String, Set<String>> = buildMap {
                val pairsObj = o.optJSONObject(key)
                if (pairsObj != null) {
                    val keys = pairsObj.keys()
                    while (keys.hasNext()) {
                        val src = keys.next()
                        val arr = pairsObj.optJSONArray(src) ?: continue
                        val targets = linkedSetOf<String>()
                        for (i in 0 until arr.length()) {
                            val t = arr.optString(i).trim().lowercase()
                            if (t.isNotEmpty()) targets.add(t)
                        }
                        if (src.isNotBlank() && targets.isNotEmpty()) {
                            put(src, targets)
                        }
                    }
                }
            }

            fun decodeStringList(key: String): List<String> = buildList {
                val arr = o.optJSONArray(key)
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val v = arr.optString(i).trim().lowercase()
                        if (v.isNotEmpty()) add(v)
                    }
                }
            }

            val decodedRedirectPairs = decodeRedirectPairsMap("allowedRedirectPairs")
            val decodedBlockedRedirectPairs = decodeRedirectPairsMap("blockedRedirectPairs")
            val decodedAllowedRedirectDomains = decodeStringList("allowedRedirectDomains")
            val decodedBlockedRedirectDomains = decodeStringList("blockedRedirectDomains")
            val decodedPerSiteDesktop = buildMap<String, Boolean> {
                val mapObj = o.optJSONObject("perSiteDesktopMode")
                if (mapObj != null) {
                    val keys = mapObj.keys()
                    while (keys.hasNext()) {
                        val h = keys.next().trim().lowercase()
                        if (h.isNotEmpty()) put(h, mapObj.optBoolean(h, false))
                    }
                }
            }
            val decodedSiteProtections = buildMap<String, SiteProtectionConfig> {
                val mapObj = o.optJSONObject("siteProtections")
                if (mapObj != null) {
                    val keys = mapObj.keys()
                    while (keys.hasNext()) {
                        val h = keys.next().trim().lowercase()
                        val cfgObj = mapObj.optJSONObject(h) ?: continue
                        if (h.isNotEmpty()) {
                            put(
                                h,
                                SiteProtectionConfig(
                                    adBlocking = cfgObj.optBoolean("adBlocking", true),
                                    trackerBlocking = cfgObj.optBoolean("trackerBlocking", true),
                                    cosmeticFiltering = cfgObj.optBoolean("cosmeticFiltering", true),
                                    popupBlocking = cfgObj.optBoolean("popupBlocking", true),
                                    redirectBlocking = cfgObj.optBoolean("redirectBlocking", true),
                                    thirdPartyCookies = cfgObj.optBoolean("thirdPartyCookies", false)
                                )
                            )
                        }
                    }
                }
            }

            d.copy(
                updateFrequency = o.optString("updateFrequency", d.updateFrequency),
                lastCheckedUpdates = o.optString("lastCheckedUpdates", d.lastCheckedUpdates),
                totalDownloadedBytes = o.optLong("totalDownloadedBytes", d.totalDownloadedBytes),
                completedCount = o.optInt("completedCount", d.completedCount),
                showOnboardingTips = o.optBoolean("showOnboardingTips", d.showOnboardingTips),
                themeMode = runCatching { ThemeMode.valueOf(o.optString("themeMode")) }.getOrDefault(d.themeMode),
                accentPreset = runCatching { AccentPreset.valueOf(o.optString("accentPreset")) }.getOrDefault(d.accentPreset),
                downloadPageStyle = runCatching { DownloadPageStyle.valueOf(o.optString("downloadPageStyle")) }.getOrDefault(d.downloadPageStyle),
                nameLines = runCatching { NameLinesOption.valueOf(o.optString("nameLines")) }.getOrDefault(d.nameLines),
                speedTotals = o.optBoolean("speedTotals", d.speedTotals),
                showFileIcons = o.optBoolean("showFileIcons", d.showFileIcons),
                assistantEnabled = o.optBoolean("assistantEnabled", d.assistantEnabled),
                assistantMode = o.optString("assistantMode", d.assistantMode),
                searchEngine = o.optString("searchEngine", d.searchEngine),
                customSearchEngines = customEngines,
                textSizePct = o.optInt("textSizePct", d.textSizePct).coerceIn(80, 200),
                darkPages = o.optBoolean("darkPages", d.darkPages),
                desktopSiteByDefault = o.optBoolean("desktopSiteByDefault", d.desktopSiteByDefault),
                perSiteDesktopMode = decodedPerSiteDesktop,
                startPageMode = o.optString("startPageMode", d.startPageMode),
                privateBrowsingDefault = o.optBoolean("privateBrowsingDefault", d.privateBrowsingDefault),
                saveHistory = o.optBoolean("saveHistory", d.saveHistory),
                protectionMode = runCatching { ProtectionMode.valueOf(o.optString("protectionMode")) }
                    .getOrElse {
                        if (o.has("adBlocking") && !o.optBoolean("adBlocking", true)) ProtectionMode.DISABLED else d.protectionMode
                    },
                redirectProtectionMode = runCatching { RedirectProtectionMode.valueOf(o.optString("redirectProtectionMode")) }
                    .getOrDefault(d.redirectProtectionMode),
                adBlocking = o.optBoolean("adBlocking", d.adBlocking),
                filterListsCount = decodedFilterLists.count { it.enabled },
                filterLists = decodedFilterLists,
                allowedSites = allowed,
                siteProtections = decodedSiteProtections,
                allowedRedirectPairs = decodedRedirectPairs,
                blockedRedirectPairs = decodedBlockedRedirectPairs,
                allowedRedirectDomains = decodedAllowedRedirectDomains,
                blockedRedirectDomains = decodedBlockedRedirectDomains,
                popupPolicy = runCatching { PopupPolicy.valueOf(o.optString("popupPolicy")) }.getOrDefault(d.popupPolicy),
                blockPopups = o.optBoolean("blockPopups", d.blockPopups),
                hideSmallFilesInFindVideos = o.optBoolean("hideSmallFilesInFindVideos", d.hideSmallFilesInFindVideos),
                minVideoFileSizeLabel = o.optString("minVideoFileSizeLabel", d.minVideoFileSizeLabel),
                minVideoFileSizeBytes = o.optLong("minVideoFileSizeBytes", d.minVideoFileSizeBytes),
                defaultFilesCategory = o.optString("defaultFilesCategory", d.defaultFilesCategory),
                cloudflareDns = o.optBoolean("cloudflareDns", d.cloudflareDns),
                tryHttpsFirst = o.optBoolean("tryHttpsFirst", d.tryHttpsFirst),
                pullToRefresh = o.optBoolean("pullToRefresh", d.pullToRefresh),
                autoRotateFullscreen = o.optBoolean("autoRotateFullscreen", d.autoRotateFullscreen),
                smartVideoOrientation = o.optBoolean("smartVideoOrientation", d.smartVideoOrientation),
                notificationsEnabled = o.optBoolean("notificationsEnabled", d.notificationsEnabled),
                notifyOnComplete = o.optBoolean("notifyOnComplete", d.notifyOnComplete),
                notifyOnError = o.optBoolean("notifyOnError", d.notifyOnError),
                backupIncludeDownloads = o.optBoolean("backupIncludeDownloads", d.backupIncludeDownloads),
                lastBackupLabel = o.optString("lastBackupLabel", d.lastBackupLabel),
                searchSources = sources,
                autoDownloadEnabled = o.optBoolean("autoDownloadEnabled", d.autoDownloadEnabled),
                autoDownloadWifiOnly = o.optBoolean("autoDownloadWifiOnly", d.autoDownloadWifiOnly),
                subtitlesEnabled = o.optBoolean("subtitlesEnabled", d.subtitlesEnabled),
                subtitlesLanguage = o.optString("subtitlesLanguage", d.subtitlesLanguage),
                partsCount = o.optInt("partsCount", d.partsCount).coerceIn(1, 32),
                chunksPerPart = o.optInt("chunksPerPart", d.chunksPerPart).coerceIn(1, 16),
                autoRetry = o.optBoolean("autoRetry", d.autoRetry),
                videoSiteMode = o.optString("videoSiteMode", d.videoSiteMode),
                videoSiteQuality = o.optString("videoSiteQuality", d.videoSiteQuality),
                speedLimitLabel = o.optString("speedLimitLabel", d.speedLimitLabel),
                speedLimitBytesPerSec = o.optLong("speedLimitBytesPerSec", d.speedLimitBytesPerSec),
                maxConcurrentDownloads = o.optInt("maxConcurrentDownloads", d.maxConcurrentDownloads).coerceIn(1, 8),
                maxHttpRequests = o.optInt("maxHttpRequests", d.maxHttpRequests).coerceIn(4, 32),
                maxHttpRequestsPerHost = o.optInt("maxHttpRequestsPerHost", d.maxHttpRequestsPerHost).coerceIn(2, 16),
                storagePath = o.optString("storagePath", d.storagePath),
                askBeforeSave = o.optBoolean("askBeforeSave", d.askBeforeSave),
                schedulingEnabled = o.optBoolean("schedulingEnabled", d.schedulingEnabled),
                scheduleStartTime = o.optString("scheduleStartTime", d.scheduleStartTime),
                scheduleEndTime = o.optString("scheduleEndTime", d.scheduleEndTime),
                watchedUrls = watches,
                clipboardWatch = o.optBoolean("clipboardWatch", d.clipboardWatch),
                postQueueAction = runCatching { PostQueueAction.valueOf(o.optString("postQueueAction")) }
                    .getOrDefault(d.postQueueAction),
                ffmpegEngineEnabled = o.optBoolean("ffmpegEngineEnabled", d.ffmpegEngineEnabled),
                defaultRemuxContainer = o.optString("defaultRemuxContainer", d.defaultRemuxContainer).ifBlank { "auto" },
                networkMode = o.optString("networkMode", d.networkMode),
                meteredWarning = o.optBoolean("meteredWarning", d.meteredWarning),
                pauseBelowBatteryPct = o.optInt("pauseBelowBatteryPct", d.pauseBelowBatteryPct).coerceIn(5, 50),
                onlyWhenCharging = o.optBoolean("onlyWhenCharging", d.onlyWhenCharging),
                vaultPin = o.optString("vaultPin", d.vaultPin)
            )
        }.getOrElse { err ->
            runCatching { android.util.Log.w("SettingsRepository", "Failed to decode settings JSON, using defaults", err) }
            d
        }
    }
}
