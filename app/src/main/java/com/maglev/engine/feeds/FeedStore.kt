/*
 * Ported verbatim from Kaos599/Maglev feeds/FeedStore.kt (GPL-3.0).
 */
package com.maglev.engine.feeds

import android.content.Context
import com.maglev.engine.util.Json
import org.json.JSONArray
import org.json.JSONObject

/** A match waiting to be added through the engine. */
data class PendingAdd(
    val feedId: String,
    val ruleId: String,
    val ruleName: String,
    val title: String,
    val source: String,
    val startPaused: Boolean,
)

/** SharedPreferences `maglev_feeds`: config, seen sets, pending-add queue and run status. */
object FeedStore {
    const val PREFS = "maglev_feeds"
    private const val KEY_CONFIG = "config"
    private const val KEY_PENDING = "pending"
    private const val KEY_LAST_RUN = "lastRunAt"
    private const val KEY_LAST_ERROR = "lastError"
    private const val KEY_ADDED = "addedTotal"
    const val SEEN_CAP = 1000
    private val lock = Any()

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun config(c: Context): FeedConfig = try {
        val t = prefs(c).getString(KEY_CONFIG, null)
        if (t == null) FeedConfig.DISABLED else FeedConfig.fromMap(Json.parseObject(t))
    } catch (_: Exception) {
        FeedConfig.DISABLED
    }

    fun saveConfig(c: Context, cfg: FeedConfig) {
        val raw = linkedMapOf<String, Any?>(
            "enabled" to cfg.enabled,
            "intervalMins" to cfg.intervalMins,
            "feeds" to cfg.feeds.map { linkedMapOf("id" to it.id, "url" to it.url, "name" to it.name) },
            "rules" to cfg.rules.map {
                linkedMapOf(
                    "id" to it.id,
                    "name" to it.name,
                    "feedIds" to it.feedIds.toList(),
                    "include" to it.include,
                    "exclude" to it.exclude,
                    "episodes" to it.episodes,
                    "startPaused" to it.startPaused,
                    "enabled" to it.enabled,
                )
            },
        )
        prefs(c).edit().putString(KEY_CONFIG, Json.toJson(raw)).apply()
    }

    /** Null means the feed was never fetched (first fetch marks everything as seen). */
    fun seen(c: Context, feedId: String): MutableList<String>? {
        val t = prefs(c).getString("seen_$feedId", null) ?: return null
        return try {
            val a = JSONArray(t)
            MutableList(a.length()) { a.getString(it) }
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveSeen(c: Context, feedId: String, keys: List<String>) {
        val capped = if (keys.size > SEEN_CAP) keys.subList(keys.size - SEEN_CAP, keys.size) else keys
        prefs(c).edit().putString("seen_$feedId", JSONArray(capped).toString()).apply()
    }

    fun seenKey(feedId: String, item: FeedItem) = feedId + "|" + item.guid

    fun seenEpisodes(c: Context, ruleId: String): MutableSet<String> =
        HashSet(prefs(c).getStringSet("eps_$ruleId", emptySet()) ?: emptySet())

    fun saveSeenEpisodes(c: Context, ruleId: String, eps: Set<String>) {
        prefs(c).edit().putStringSet("eps_$ruleId", HashSet(eps)).apply()
    }

    fun pending(c: Context): List<PendingAdd> = synchronized(lock) { readPending(c) }

    private fun readPending(c: Context): List<PendingAdd> = try {
        val a = JSONArray(prefs(c).getString(KEY_PENDING, "[]"))
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            PendingAdd(
                o.optString("feedId"), o.optString("ruleId"), o.optString("ruleName"),
                o.optString("title"), o.getString("source"), o.optBoolean("startPaused"),
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun writePending(c: Context, list: List<PendingAdd>) {
        val a = JSONArray()
        for (p in list) {
            a.put(
                JSONObject()
                    .put("feedId", p.feedId)
                    .put("ruleId", p.ruleId)
                    .put("ruleName", p.ruleName)
                    .put("title", p.title)
                    .put("source", p.source)
                    .put("startPaused", p.startPaused),
            )
        }
        prefs(c).edit().putString(KEY_PENDING, a.toString()).apply()
    }

    fun enqueue(c: Context, items: List<PendingAdd>) {
        if (items.isEmpty()) return
        synchronized(lock) { writePending(c, readPending(c) + items) }
    }

    fun remove(c: Context, done: Collection<PendingAdd>) {
        if (done.isEmpty()) return
        synchronized(lock) {
            val sources = done.map { it.ruleId + "|" + it.source }.toSet()
            writePending(c, readPending(c).filterNot { sources.contains(it.ruleId + "|" + it.source) })
            for ((ruleId, eps) in FeedEpisodes.byRule(done)) {
                saveSeenEpisodes(c, ruleId, seenEpisodes(c, ruleId) + eps)
            }
        }
    }

    fun recordRun(c: Context, error: String?, added: Int) {
        val p = prefs(c)
        p.edit()
            .putLong(KEY_LAST_RUN, System.currentTimeMillis())
            .putString(KEY_LAST_ERROR, error)
            .putInt(KEY_ADDED, p.getInt(KEY_ADDED, 0) + added)
            .apply()
    }

    fun status(c: Context): FeedStatus {
        val p = prefs(c)
        return FeedStatus(
            lastRunAtMs = p.getLong(KEY_LAST_RUN, 0L),
            lastError = p.getString(KEY_LAST_ERROR, null),
            addedTotal = p.getInt(KEY_ADDED, 0),
            pendingCount = pending(c).size,
        )
    }

    data class FeedStatus(
        val lastRunAtMs: Long,
        val lastError: String?,
        val addedTotal: Int,
        val pendingCount: Int,
    )
}
