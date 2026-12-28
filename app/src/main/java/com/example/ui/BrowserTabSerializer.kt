package com.example.ui

import android.os.Bundle
import android.os.Parcel
import com.example.data.preferences.CustomSearchEngine
import com.example.data.preferences.UdmSettings
import java.io.File
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

internal object BrowserTabSerializer {

    private const val TAB_STATE_DIR = "tab_states"
    private const val MAX_BUNDLE_BYTES = 1_572_864 // 1.5 MB cap per tab for low-RAM devices
    private const val MAX_RESTORED_TABS = 30

    data class RestoredTabs(
        val tabs: List<BrowserTab>,
        val activeTabId: String
    )

    fun decodeTabsJson(raw: String?): RestoredTabs? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("tabs")
            val savedActiveId = root.optString("activeTabId", "")
            val seenIds = hashSetOf<String>()
            val restored = buildList {
                if (arr != null) {
                    val cap = minOf(arr.length(), MAX_RESTORED_TABS)
                    for (i in 0 until cap) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id").trim().takeIf { it.isNotBlank() && seenIds.add(it) } ?: continue
                        val rawUrl = o.optString("url", "").trim()
                        val url = if (rawUrl.isBlank() ||
                            rawUrl.startsWith("http://", true) ||
                            rawUrl.startsWith("https://", true)
                        ) rawUrl else ""
                        val title = o.optString("title").ifBlank { if (url.isBlank()) "New Tab" else url }
                        val subtitle = o.optString("subtitle").ifBlank { if (url.isBlank()) "Start Page" else url }
                        val desktopSite = o.optBoolean("desktopSite", false)
                        val scrollY = o.optInt("scrollY", 0).coerceAtLeast(0)
                        add(
                            BrowserTab(
                                id = id,
                                title = title.take(200),
                                subtitle = subtitle.take(300),
                                url = url.take(2048),
                                incognito = false,
                                desktopSite = desktopSite,
                                scrollY = scrollY
                            )
                        )
                    }
                }
            }
            if (restored.isEmpty()) {
                null
            } else {
                val safeActiveId = restored.firstOrNull { it.id == savedActiveId }?.id ?: restored.first().id
                RestoredTabs(restored, safeActiveId)
            }
        }.getOrNull()
    }

    fun encodeTabsJson(tabs: List<BrowserTab>, activeTabId: String): String? {
        return runCatching {
            val regularTabs = tabs.filterNot { it.incognito }.take(MAX_RESTORED_TABS)
            val arr = JSONArray()
            for (t in regularTabs) {
                arr.put(
                    JSONObject().apply {
                        put("id", t.id)
                        put("title", t.title)
                        put("subtitle", t.subtitle)
                        put("url", t.url)
                        put("desktopSite", t.desktopSite)
                        put("scrollY", t.scrollY.coerceAtLeast(0))
                    }
                )
            }
            val safeActiveId = regularTabs.firstOrNull { it.id == activeTabId }?.id
                ?: regularTabs.firstOrNull()?.id.orEmpty()
            JSONObject().apply {
                put("activeTabId", safeActiveId)
                put("tabs", arr)
            }.toString()
        }.getOrNull()
    }

    private fun tabStateFile(filesDir: File, tabId: String): File {
        val safeId = tabId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return File(File(filesDir, TAB_STATE_DIR), "$safeId.bin")
    }

    fun saveWebViewStateToFile(filesDir: File, tabId: String, state: Bundle): Boolean {
        if (state.isEmpty) return false
        return runCatching {
            val parcel = Parcel.obtain()
            val bytes = try {
                state.writeToParcel(parcel, 0)
                parcel.marshall()
            } finally {
                parcel.recycle()
            }
            if (bytes.isEmpty() || bytes.size > MAX_BUNDLE_BYTES) return@runCatching false
            val target = tabStateFile(filesDir, tabId)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    fun loadWebViewStateFromFile(filesDir: File, tabId: String): Bundle? {
        val file = tabStateFile(filesDir, tabId)
        if (!file.exists() || !file.isFile || file.length() <= 0L || file.length() > MAX_BUNDLE_BYTES) {
            return null
        }
        return runCatching {
            val bytes = file.readBytes()
            val parcel = Parcel.obtain()
            try {
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                val restored = Bundle.CREATOR.createFromParcel(parcel)
                if (restored != null) {
                    // Force eager unparceling of internal ArrayMap to detect corrupt bytes immediately
                    val count = restored.size()
                    if (count > 0) restored else null
                } else null
            } finally {
                parcel.recycle()
            }
        }.onFailure {
            runCatching { file.delete() }
        }.getOrNull()
    }

    fun deleteWebViewStateFile(filesDir: File, tabId: String) {
        runCatching { tabStateFile(filesDir, tabId).delete() }
    }

    fun pruneOrphanTabStateFiles(filesDir: File, activeTabIds: Set<String>) {
        runCatching {
            val dir = File(filesDir, TAB_STATE_DIR)
            if (!dir.exists() || !dir.isDirectory) return
            val validNames = activeTabIds.mapTo(hashSetOf()) {
                it.replace(Regex("[^a-zA-Z0-9_-]"), "_") + ".bin"
            }
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name !in validNames) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    fun buildAddressOrSearchUrl(input: String, currentSettings: UdmSettings): String {
        val trimmed = input.trim()
        if (trimmed.isBlank()) return ""
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            return trimmed
        }
        val looksLikeDomain = !trimmed.contains(' ') && trimmed.contains('.') && !trimmed.endsWith('.')
        if (looksLikeDomain) {
            val scheme = if (currentSettings.tryHttpsFirst) "https://" else "http://"
            return "$scheme$trimmed"
        }
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        return when (currentSettings.searchEngine) {
            "Google" -> "https://www.google.com/search?q=$encoded"
            "Brave" -> "https://search.brave.com/search?q=$encoded"
            "Bing" -> "https://www.bing.com/search?q=$encoded"
            "DuckDuckGo" -> "https://html.duckduckgo.com/html/?q=$encoded"
            else -> {
                val custom: CustomSearchEngine? = currentSettings.customSearchEngines.firstOrNull {
                    it.name.equals(currentSettings.searchEngine, true)
                }
                if (custom != null) {
                    val tpl = if (custom.urlTemplate.startsWith("http")) custom.urlTemplate else "https://${custom.urlTemplate}"
                    if (tpl.contains("%s")) tpl.replace("%s", encoded) else "$tpl$encoded"
                } else {
                    "https://www.google.com/search?q=$encoded"
                }
            }
        }
    }
}
