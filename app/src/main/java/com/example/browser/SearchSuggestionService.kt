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
    fun endpointForEngine(query: String, searchEngine: String): String? {
        val trimmed = query.trim()
        if (trimmed.length < 2 || trimmed.contains("://")) return null
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        return when {
            searchEngine.equals("Google", ignoreCase = true) ->
                "https://suggestqueries.google.com/complete/search?client=firefox&q=$encoded"
            searchEngine.equals("DuckDuckGo", ignoreCase = true) ->
                "https://duckduckgo.com/ac/?q=$encoded&type=list"
            searchEngine.equals("Brave", ignoreCase = true) ->
                "https://search.brave.com/api/suggest?q=$encoded"
            searchEngine.equals("Bing", ignoreCase = true) ->
                "https://api.bing.com/osjson.aspx?query=$encoded"
            else -> null
        }
    }

    suspend fun fetchWebSuggestions(
        query: String,
        searchEngine: String
    ): List<String> = withContext(Dispatchers.IO) {
        val endpoint = endpointForEngine(query, searchEngine) ?: return@withContext emptyList()
        val isDuck = searchEngine.equals("DuckDuckGo", ignoreCase = true)

        return@withContext runCatching {
            val req = Request.Builder()
                .url(endpoint)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                .get()
                .build()

            clientProvider().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val source = resp.body?.source() ?: return@use emptyList()
                val maxBytes = 128L * 1024L
                source.request(maxBytes)
                val body = source.buffer.readByteString(minOf(source.buffer.size, maxBytes)).utf8()
                if (body.isBlank()) return@use emptyList()
                val root = JSONArray(body)
                if (isDuck && (root.length() <= 1 || root.optJSONArray(1) == null)) {
                    buildList {
                        for (i in 0 until minOf(root.length(), 8)) {
                            val obj = root.optJSONObject(i)
                            val s = obj?.optString("phrase").orEmpty()
                            if (s.isNotBlank()) add(s)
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
