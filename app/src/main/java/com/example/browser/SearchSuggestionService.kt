package com.example.browser

import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray

data class AddressSuggestion(
    val text: String,
    val subtitle: String = "",
    val isHistoryOrBookmark: Boolean = false,
    val url: String? = null
)

class SearchSuggestionService(
    private val clientProvider: () -> OkHttpClient
) {
    suspend fun fetchWebSuggestions(
        query: String,
        searchEngine: String
    ): List<String> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 2 || trimmed.contains("://")) return@withContext emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")

        return@withContext runCatching {
            val isDuck = searchEngine.equals("DuckDuckGo", ignoreCase = true)
            val endpoint = if (isDuck) {
                "https://duckduckgo.com/ac/?q=$encoded&type=list"
            } else {
                "https://suggestqueries.google.com/complete/search?client=firefox&q=$encoded"
            }

            val req = Request.Builder()
                .url(endpoint)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                .get()
                .build()

            clientProvider().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return@use emptyList()
                val root = JSONArray(body)
                if (isDuck) {
                    // DuckDuckGo ac?type=list returns [query, [suggestions]] or array of objects without type=list
                    if (root.length() > 1 && root.optJSONArray(1) != null) {
                        val arr = root.getJSONArray(1)
                        buildList {
                            for (i in 0 until minOf(arr.length(), 8)) {
                                val s = arr.optString(i)
                                if (s.isNotBlank()) add(s)
                            }
                        }
                    } else {
                        buildList {
                            for (i in 0 until minOf(root.length(), 8)) {
                                val obj = root.optJSONObject(i)
                                val s = obj?.optString("phrase").orEmpty()
                                if (s.isNotBlank()) add(s)
                            }
                        }
                    }
                } else {
                    val arr = root.optJSONArray(1) ?: return@use emptyList()
                    buildList {
                        for (i in 0 until minOf(arr.length(), 8)) {
                            val s = arr.optString(i)
                            if (s.isNotBlank()) add(s)
                        }
                    }
                }
            }
        }.getOrDefault(emptyList())
    }
}
