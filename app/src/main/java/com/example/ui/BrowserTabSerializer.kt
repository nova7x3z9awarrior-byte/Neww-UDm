package com.example.ui

import com.example.data.preferences.CustomSearchEngine
import com.example.data.preferences.UdmSettings
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

internal object BrowserTabSerializer {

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
            val restored = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
                        val url = o.optString("url", "")
                        val title = o.optString("title").ifBlank { if (url.isBlank()) "New Tab" else url }
                        val subtitle = o.optString("subtitle").ifBlank { if (url.isBlank()) "Start Page" else url }
                        val desktopSite = o.optBoolean("desktopSite", false)
                        add(
                            BrowserTab(
                                id = id,
                                title = title,
                                subtitle = subtitle,
                                url = url,
                                incognito = false,
                                desktopSite = desktopSite
                            )
                        )
                    }
                }
            }
            if (restored.isEmpty()) null else RestoredTabs(restored, savedActiveId)
        }.getOrNull()
    }

    fun encodeTabsJson(tabs: List<BrowserTab>, activeTabId: String): String? {
        return runCatching {
            val arr = JSONArray()
            for (t in tabs) {
                arr.put(
                    JSONObject().apply {
                        put("id", t.id)
                        put("title", t.title)
                        put("subtitle", t.subtitle)
                        put("url", t.url)
                        put("desktopSite", t.desktopSite)
                    }
                )
            }
            JSONObject().apply {
                put("activeTabId", activeTabId)
                put("tabs", arr)
            }.toString()
        }.getOrNull()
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
