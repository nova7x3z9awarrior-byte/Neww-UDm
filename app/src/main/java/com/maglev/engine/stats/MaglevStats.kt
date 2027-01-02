/*
 * Ported from Kaos599/Maglev utils/stats/time.ts, format.ts, and milestones.ts (GPL-3.0).
 */
package com.maglev.engine.stats

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToLong

data class DailyBucket(
    val day: String,
    val downloaded: Long,
    val finished: Int,
    val activeSecs: Long = 0L,
)

data class MilestoneHit(
    val key: String,
    val label: String,
    val atSec: Long,
)

object MaglevStats {
    const val GB = 1024L * 1024L * 1024L
    const val TB = 1024L * GB
    const val MILESTONE_GB100 = 100L * GB
    const val MILESTONE_TB1 = TB
    const val MILESTONE_DL1000 = 1000
    const val MILESTONE_DL5000 = 5000
    const val NIGHT_TARGET = 50
    const val NIGHT_LAST_HOUR = 4

    val MILESTONE_KEYS = listOf("gb100", "dl1000", "night50", "tb1", "dl5000")

    fun milestoneLabel(key: String): String = when (key) {
        "gb100" -> "100 GB downloaded"
        "tb1" -> "1 TB downloaded"
        "dl1000" -> "1,000 downloads"
        "dl5000" -> "5,000 downloads"
        "night50" -> "Night owl (50 after midnight)"
        else -> key
    }

    /** Local calendar day YYYY-MM-DD. `tzOffsetMins` east of UTC; null uses device timezone. */
    fun dayKey(ms: Long, tzOffsetMins: Int? = null): String {
        val tz = if (tzOffsetMins != null) {
            TimeZone.getTimeZone("GMT")
        } else {
            TimeZone.getDefault()
        }
        val cal = Calendar.getInstance(tz)
        cal.timeInMillis = if (tzOffsetMins != null) ms + tzOffsetMins * 60_000L else ms
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH) + 1
        val d = cal.get(Calendar.DAY_OF_MONTH)
        return String.format(Locale.US, "%04d-%02d-%02d", y, m, d)
    }

    /** Days since Unix epoch for YYYY-MM-DD. */
    fun dayNumber(day: String): Long {
        val parts = day.split('-')
        if (parts.size != 3) return 0L
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(parts[0].toInt(), parts[1].toInt() - 1, parts[2].toInt())
        return (cal.timeInMillis / 86_400_000L)
    }

    fun localHour(ms: Long, tzOffsetMins: Int? = null): Int {
        val tz = if (tzOffsetMins != null) TimeZone.getTimeZone("GMT") else TimeZone.getDefault()
        val cal = Calendar.getInstance(tz)
        cal.timeInMillis = if (tzOffsetMins != null) ms + tzOffsetMins * 60_000L else ms
        return cal.get(Calendar.HOUR_OF_DAY)
    }

    /** Longest consecutive active-day streak across [daily] rows with finished > 0 or downloaded > 0. */
    fun longestStreak(daily: List<DailyBucket>): Int {
        val days = daily.filter { it.finished > 0 || it.downloaded > 0L }
            .map { dayNumber(it.day) }
            .distinct()
            .sorted()
        if (days.isEmpty()) return 0
        var best = 1
        var run = 1
        for (i in 1 until days.size) {
            if (days[i] == days[i - 1] + 1L) {
                run++
                if (run > best) best = run
            } else {
                run = 1
            }
        }
        return best
    }

    /** Current streak ending on [todayDayKey] (or yesterday). */
    fun currentStreak(daily: List<DailyBucket>, todayDayKey: String): Int {
        val active = daily.filter { it.finished > 0 || it.downloaded > 0L }
            .map { dayNumber(it.day) }
            .toSet()
        if (active.isEmpty()) return 0
        var cursor = dayNumber(todayDayKey)
        if (!active.contains(cursor)) cursor -= 1L
        var run = 0
        while (active.contains(cursor)) {
            run++
            cursor -= 1L
        }
        return run
    }

    /** One download's time: "9 s", "2 min 41 s", "3 h 7 min". */
    fun fmtTook(secs: Long): String {
        val s = max(0L, secs)
        if (s < 60L) return "$s s"
        if (s < 3600L) {
            val m = s / 60L
            val r = s % 60L
            return if (r > 0L) "$m min $r s" else "$m min"
        }
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        return if (m > 0L) "$h h $m min" else "$h h"
    }

    /** "13.9 MB/s"; under 1 MB/s, "412 KB/s". */
    fun fmtSpeed(bps: Double): String {
        val b = if (bps.isFinite() && bps > 0.0) bps else 0.0
        val mb = 1024.0 * 1024.0
        val kb = 1024.0
        return if (b >= mb) {
            String.format(Locale.US, "%.1f MB/s", b / mb)
        } else {
            "${(b / kb).roundToLong()} KB/s"
        }
    }

    /** Binary size formatting matching Maglev stats. */
    fun fmtSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        val tb = gb / 1024.0
        return when {
            tb >= 1.0 -> String.format(Locale.US, "%.2f TB", tb)
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    fun dayStamp(day: String, tzOffsetMins: Int? = null): Long {
        val dn = dayNumber(day)
        val offMins = tzOffsetMins ?: (TimeZone.getDefault().getOffset(dn * 86_400_000L + 43_200_000L) / 60_000)
        return dn * 86_400L + 43_200L - offMins * 60L
    }

    /** Checks which milestones are reached across [daily] and [finishTimesSec] that are not yet in [stamped]. */
    fun checkMilestones(
        daily: List<DailyBucket>,
        finishTimesSec: List<Long>,
        stamped: Set<String>,
        tzOffsetMins: Int? = null,
    ): List<MilestoneHit> {
        val out = ArrayList<MilestoneHit>()
        val ordered = daily.sortedBy { it.day }

        fun reachedDay(pick: (DailyBucket) -> Long, target: Long): String? {
            var sum = 0L
            for (d in ordered) {
                sum += pick(d)
                if (sum >= target) return d.day
            }
            return null
        }

        fun checkTotal(key: String, pick: (DailyBucket) -> Long, target: Long) {
            if (key in stamped) return
            val day = reachedDay(pick, target) ?: return
            out.add(MilestoneHit(key, milestoneLabel(key), dayStamp(day, tzOffsetMins)))
        }

        checkTotal("gb100", { it.downloaded }, MILESTONE_GB100)
        checkTotal("dl1000", { it.finished.toLong() }, MILESTONE_DL1000.toLong())
        checkTotal("tb1", { it.downloaded }, MILESTONE_TB1)
        checkTotal("dl5000", { it.finished.toLong() }, MILESTONE_DL5000.toLong())

        if ("night50" !in stamped) {
            var nightCount = 0
            for (atSec in finishTimesSec.sorted()) {
                if (localHour(atSec * 1000L, tzOffsetMins) <= NIGHT_LAST_HOUR) {
                    nightCount++
                    if (nightCount >= NIGHT_TARGET) {
                        out.add(MilestoneHit("night50", milestoneLabel("night50"), atSec))
                        break
                    }
                }
            }
        }
        return out
    }

    /** Average speed in bytes/sec given total downloaded bytes and active seconds. */
    fun avgSpeedBps(totalBytes: Long, activeSecs: Long): Double =
        if (activeSecs > 0L && totalBytes > 0L) totalBytes.toDouble() / activeSecs.toDouble() else 0.0

    /** Used by tests / UI to compute "N days" label. */
    fun fmtDays(n: Int): String = "$n ${if (n == 1) "day" else "days"}"

    /** Average bytes per day across active days. */
    fun avgPerActiveDay(daily: List<DailyBucket>): Long {
        val active = daily.filter { it.downloaded > 0L }
        if (active.isEmpty()) return 0L
        return floor(active.sumOf { it.downloaded }.toDouble() / active.size.toDouble()).toLong()
    }
}
