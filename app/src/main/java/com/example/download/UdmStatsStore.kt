/*
 * Persisted stats store backed by Maglev's pure MaglevStats helpers (GPL-3.0).
 */
package com.example.download

import android.content.Context
import com.maglev.engine.stats.DailyBucket
import com.maglev.engine.stats.MaglevStats
import com.maglev.engine.stats.MilestoneHit
import org.json.JSONArray
import org.json.JSONObject

object UdmStatsStore {
    private const val PREFS = "udm_maglev_stats"
    private const val KEY_DAILY = "daily"
    private const val KEY_FINISHES = "finishes_sec"
    private const val KEY_MILESTONES = "milestones"
    private const val MAX_FINISH_TIMESTAMPS = 600
    private val lock = Any()

    data class Snapshot(
        val totalBytes: Long,
        val totalFinished: Int,
        val totalActiveSecs: Long,
        val avgSpeedBps: Double,
        val avgPerActiveDay: Long,
        val longestStreakDays: Int,
        val currentStreakDays: Int,
        val milestones: List<MilestoneHit>,
        val recentDays: List<DailyBucket>,
    )

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun recordFinished(c: Context, bytes: Long, activeSecs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (bytes < 0L) return
        synchronized(lock) {
            val p = prefs(c)
            val daily = readDaily(p.getString(KEY_DAILY, null)).toMutableMap()
            val today = MaglevStats.dayKey(nowMs)
            val cur = daily[today] ?: DailyBucket(today, 0L, 0, 0L)
            daily[today] = cur.copy(
                downloaded = cur.downloaded + bytes.coerceAtLeast(0L),
                finished = cur.finished + 1,
                activeSecs = cur.activeSecs + activeSecs.coerceAtLeast(0L),
            )
            // Keep at most 400 days to stay tiny on disk.
            val trimmed = daily.values.sortedBy { it.day }.takeLast(400)

            val finishes = readLongs(p.getString(KEY_FINISHES, null)).toMutableList()
            finishes.add(nowMs / 1000L)
            val trimmedFinishes = if (finishes.size > MAX_FINISH_TIMESTAMPS) {
                finishes.takeLast(MAX_FINISH_TIMESTAMPS)
            } else {
                finishes
            }

            val existingMilestones = readMilestones(p.getString(KEY_MILESTONES, null)).toMutableList()
            val stamped = existingMilestones.mapTo(mutableSetOf()) { it.key }
            val newHits = MaglevStats.checkMilestones(trimmed, trimmedFinishes, stamped)
            if (newHits.isNotEmpty()) {
                existingMilestones.addAll(newHits)
            }

            p.edit()
                .putString(KEY_DAILY, writeDaily(trimmed))
                .putString(KEY_FINISHES, writeLongs(trimmedFinishes))
                .putString(KEY_MILESTONES, writeMilestones(existingMilestones))
                .apply()
        }
    }

    fun snapshot(c: Context, nowMs: Long = System.currentTimeMillis()): Snapshot = synchronized(lock) {
        val p = prefs(c)
        val daily = readDaily(p.getString(KEY_DAILY, null)).values.sortedBy { it.day }
        val milestones = readMilestones(p.getString(KEY_MILESTONES, null))
        val totalBytes = daily.sumOf { it.downloaded }
        val totalFinished = daily.sumOf { it.finished }
        val totalActiveSecs = daily.sumOf { it.activeSecs }
        val today = MaglevStats.dayKey(nowMs)
        Snapshot(
            totalBytes = totalBytes,
            totalFinished = totalFinished,
            totalActiveSecs = totalActiveSecs,
            avgSpeedBps = MaglevStats.avgSpeedBps(totalBytes, totalActiveSecs),
            avgPerActiveDay = MaglevStats.avgPerActiveDay(daily),
            longestStreakDays = MaglevStats.longestStreak(daily),
            currentStreakDays = MaglevStats.currentStreak(daily, today),
            milestones = milestones,
            recentDays = daily.takeLast(7),
        )
    }

    private fun readDaily(raw: String?): Map<String, DailyBucket> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val arr = JSONArray(raw)
            val map = LinkedHashMap<String, DailyBucket>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val day = o.optString("day")
                if (day.isNotBlank()) {
                    map[day] = DailyBucket(
                        day = day,
                        downloaded = o.optLong("downloaded", 0L),
                        finished = o.optInt("finished", 0),
                        activeSecs = o.optLong("activeSecs", 0L),
                    )
                }
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun writeDaily(list: List<DailyBucket>): String {
        val arr = JSONArray()
        list.forEach { b ->
            arr.put(
                JSONObject()
                    .put("day", b.day)
                    .put("downloaded", b.downloaded)
                    .put("finished", b.finished)
                    .put("activeSecs", b.activeSecs),
            )
        }
        return arr.toString()
    }

    private fun readLongs(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.getLong(it) }
        }.getOrDefault(emptyList())
    }

    private fun writeLongs(list: List<Long>): String = JSONArray(list).toString()

    private fun readMilestones(raw: String?): List<MilestoneHit> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val key = o.optString("key")
                MilestoneHit(key, MaglevStats.milestoneLabel(key), o.optLong("atSec", 0L))
            }
        }.getOrDefault(emptyList())
    }

    private fun writeMilestones(list: List<MilestoneHit>): String {
        val arr = JSONArray()
        list.forEach { m ->
            arr.put(JSONObject().put("key", m.key).put("atSec", m.atSec))
        }
        return arr.toString()
    }
}
