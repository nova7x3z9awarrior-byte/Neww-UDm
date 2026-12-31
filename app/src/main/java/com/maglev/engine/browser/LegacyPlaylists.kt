package com.maglev.engine.browser

import java.net.URI
import java.util.UUID
import org.json.JSONObject

/** Page-world messages are untrusted. A grant only identifies the currently visible scan. */
internal class LegacyPlaylists<F : Any> {
    private val grants = mutableMapOf<F, String>()
    private val slots = mutableMapOf<Pair<F, String>, Int>()

    fun grant(frame: F): String = UUID.randomUUID().toString().also { grants[frame] = it }
    fun granted(frame: F) = frame in grants
    fun revoke(frame: F) = grants.remove(frame) != null

    /** Only document replacement returns slots. Hiding or removing a frame leaves its charges intact. */
    fun clear() {
        grants.clear()
        slots.clear()
    }

    /** Null ignores an invalid message. An empty snapshot withdraws all declarations for this frame. */
    fun read(frame: F, data: String): List<ScanEntry>? {
        val grant = grants[frame] ?: return null
        if (data.length > 24576) return null
        val report = runCatching { JSONObject(data) }.getOrNull() ?: return null
        if (report.opt("declarations") != grant) return null
        val items = report.optJSONArray("items") ?: return null
        if (items.length() > 8) return null
        val result = mutableListOf<ScanEntry>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val url = item.opt("url") as? String ?: continue
            if (url.length > 2048) continue
            val uri = runCatching { URI(url) }.getOrNull() ?: continue
            if (uri.host == null || uri.rawUserInfo != null ||
                uri.rawPath.orEmpty().substringAfterLast('.', "").lowercase() !in setOf("m3u8", "mpd")) continue
            val key = frame to (FoundClassifier.normalize(url) ?: continue)
            val slot = slots[key] ?: run {
                if (slots.size >= 32 || slots.keys.count { it.first == frame } >= 8) null
                else (slots.size + 1).also { slots[key] = it }
            } ?: continue
            val title = (item.opt("title") as? String)?.take(120)?.trim()?.takeIf { it.isNotEmpty() }
            result.add(ScanEntry(url, "video", 0, 0, slot = slot, playerTitle = title))
        }
        return result
    }
}
