package com.example.download

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * Persists continuous per-download elapsed-time state across pause, resume, stage transitions,
 * and application restarts without requiring a Room database schema migration.
 *
 * Queued waiting time and paused duration are never counted.
 */
class DownloadTimerStore(
    private val prefs: SharedPreferences? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    constructor(
        context: Context,
        clockMs: () -> Long = { System.currentTimeMillis() }
    ) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        clockMs = clockMs
    )

    data class TimerSnapshot(
        val downloadId: String,
        val accumulatedActiveMs: Long = 0L,
        val activeSegmentStartMs: Long? = null,
        val accumulatedAssemblyMs: Long = 0L,
        val assemblySegmentStartMs: Long? = null,
        val completedTotalElapsedMs: Long? = null,
        val completedAssemblyElapsedMs: Long? = null
    ) {
        fun totalElapsedAt(nowMs: Long): Long {
            completedTotalElapsedMs?.let { return it.coerceAtLeast(0L) }
            val live = if (activeSegmentStartMs != null) (nowMs - activeSegmentStartMs).coerceAtLeast(0L) else 0L
            return (accumulatedActiveMs + live).coerceAtLeast(0L)
        }

        fun assemblyElapsedAt(nowMs: Long): Long {
            completedAssemblyElapsedMs?.let { return it.coerceAtLeast(0L) }
            val live = if (assemblySegmentStartMs != null) (nowMs - assemblySegmentStartMs).coerceAtLeast(0L) else 0L
            return (accumulatedAssemblyMs + live).coerceAtLeast(0L)
        }

        val isRunning: Boolean
            get() = activeSegmentStartMs != null && completedTotalElapsedMs == null

        val isAssembling: Boolean
            get() = assemblySegmentStartMs != null && completedTotalElapsedMs == null
    }

    private val entries = ConcurrentHashMap<String, TimerSnapshot>()

    init {
        loadFromPrefs()
    }

    fun startOrResumeActive(downloadId: String) {
        val now = clockMs()
        entries.compute(downloadId) { _, existing ->
            val cur = existing ?: TimerSnapshot(downloadId = downloadId)
            if (cur.completedTotalElapsedMs != null) {
                cur
            } else if (cur.activeSegmentStartMs != null) {
                cur
            } else {
                cur.copy(activeSegmentStartMs = now)
            }
        }
        persistEntry(downloadId)
    }

    fun startOrResumeAssembly(downloadId: String) {
        val now = clockMs()
        entries.compute(downloadId) { _, existing ->
            val cur = existing ?: TimerSnapshot(downloadId = downloadId)
            if (cur.completedTotalElapsedMs != null) {
                cur
            } else {
                cur.copy(
                    activeSegmentStartMs = cur.activeSegmentStartMs ?: now,
                    assemblySegmentStartMs = cur.assemblySegmentStartMs ?: now
                )
            }
        }
        persistEntry(downloadId)
    }

    fun pause(downloadId: String) {
        val now = clockMs()
        entries.computeIfPresent(downloadId) { _, cur ->
            if (cur.completedTotalElapsedMs != null) return@computeIfPresent cur
            val nextTotal = cur.totalElapsedAt(now)
            val nextAssembly = cur.assemblyElapsedAt(now)
            cur.copy(
                accumulatedActiveMs = nextTotal,
                activeSegmentStartMs = null,
                accumulatedAssemblyMs = nextAssembly,
                assemblySegmentStartMs = null
            )
        }
        persistEntry(downloadId)
    }

    fun markCompleted(downloadId: String) {
        val now = clockMs()
        entries.compute(downloadId) { _, existing ->
            val cur = existing ?: TimerSnapshot(downloadId = downloadId)
            val finalTotal = cur.completedTotalElapsedMs ?: cur.totalElapsedAt(now)
            val finalAssembly = cur.completedAssemblyElapsedMs ?: cur.assemblyElapsedAt(now)
            cur.copy(
                accumulatedActiveMs = finalTotal,
                activeSegmentStartMs = null,
                accumulatedAssemblyMs = finalAssembly,
                assemblySegmentStartMs = null,
                completedTotalElapsedMs = finalTotal,
                completedAssemblyElapsedMs = finalAssembly
            )
        }
        persistEntry(downloadId)
    }

    fun snapshot(downloadId: String): TimerSnapshot? = entries[downloadId]

    fun totalElapsedMs(downloadId: String): Long =
        entries[downloadId]?.totalElapsedAt(clockMs()) ?: 0L

    fun assemblyElapsedMs(downloadId: String): Long =
        entries[downloadId]?.assemblyElapsedAt(clockMs()) ?: 0L

    /**
     * Flushes any in-flight active timer duration to storage without stopping the timer.
     * Useful for periodic checkpoints during long downloads/assemblies.
     */
    fun checkpointActive(downloadId: String) {
        val now = clockMs()
        entries.computeIfPresent(downloadId) { _, cur ->
            if (cur.completedTotalElapsedMs != null) return@computeIfPresent cur
            val total = cur.totalElapsedAt(now)
            val asm = cur.assemblyElapsedAt(now)
            cur.copy(
                accumulatedActiveMs = total,
                activeSegmentStartMs = if (cur.activeSegmentStartMs != null) now else null,
                accumulatedAssemblyMs = asm,
                assemblySegmentStartMs = if (cur.assemblySegmentStartMs != null) now else null
            )
        }
        persistEntry(downloadId)
    }

    /**
     * Called on process restart: freezes any previously running segments as paused so offline
     * app-closed time is never falsely counted, while preserving all accumulated active time.
     */
    fun freezeOpenSegmentsOnStartup() {
        var changed = false
        for ((id, cur) in entries) {
            if (cur.completedTotalElapsedMs == null &&
                (cur.activeSegmentStartMs != null || cur.assemblySegmentStartMs != null)
            ) {
                entries[id] = cur.copy(
                    activeSegmentStartMs = null,
                    assemblySegmentStartMs = null
                )
                changed = true
            }
        }
        if (changed) {
            persistAll()
        }
    }

    fun clear(downloadId: String) {
        entries.remove(downloadId)
        prefs?.edit()?.remove(downloadId)?.apply()
    }

    private fun loadFromPrefs() {
        val p = prefs ?: return
        runCatching {
            val all = p.all
            for ((key, value) in all) {
                val raw = value as? String ?: continue
                val obj = JSONObject(raw)
                entries[key] = TimerSnapshot(
                    downloadId = key,
                    accumulatedActiveMs = obj.optLong("accActive", 0L).coerceAtLeast(0L),
                    activeSegmentStartMs = if (obj.has("segStart") && !obj.isNull("segStart")) obj.optLong("segStart") else null,
                    accumulatedAssemblyMs = obj.optLong("accAsm", 0L).coerceAtLeast(0L),
                    assemblySegmentStartMs = if (obj.has("asmStart") && !obj.isNull("asmStart")) obj.optLong("asmStart") else null,
                    completedTotalElapsedMs = if (obj.has("doneTotal") && !obj.isNull("doneTotal")) obj.optLong("doneTotal") else null,
                    completedAssemblyElapsedMs = if (obj.has("doneAsm") && !obj.isNull("doneAsm")) obj.optLong("doneAsm") else null
                )
            }
        }
    }

    private fun persistEntry(downloadId: String) {
        val p = prefs ?: return
        val snap = entries[downloadId] ?: return
        runCatching {
            p.edit().putString(downloadId, serialize(snap)).apply()
        }
    }

    private fun persistAll() {
        val p = prefs ?: return
        runCatching {
            val editor = p.edit()
            for ((id, snap) in entries) {
                editor.putString(id, serialize(snap))
            }
            editor.apply()
        }
    }

    private fun serialize(snap: TimerSnapshot): String = JSONObject().apply {
        put("accActive", snap.accumulatedActiveMs)
        if (snap.activeSegmentStartMs != null) put("segStart", snap.activeSegmentStartMs)
        put("accAsm", snap.accumulatedAssemblyMs)
        if (snap.assemblySegmentStartMs != null) put("asmStart", snap.assemblySegmentStartMs)
        if (snap.completedTotalElapsedMs != null) put("doneTotal", snap.completedTotalElapsedMs)
        if (snap.completedAssemblyElapsedMs != null) put("doneAsm", snap.completedAssemblyElapsedMs)
    }.toString()

    companion object {
        private const val PREFS_NAME = "udm_download_timers"

        fun formatCompactDuration(ms: Long): String {
            val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return when {
                hours > 0L -> if (minutes > 0L) "${hours}h ${minutes}m" else "${hours}h"
                minutes > 0L -> if (seconds > 0L) "${minutes}m ${seconds}s" else "${minutes}m"
                else -> "${seconds}s"
            }
        }

        fun formatLocalEta(remainingBytes: Long, localSpeedBps: Long): String {
            val etaMs = computeLocalEtaMs(remainingBytes, localSpeedBps) ?: return "Estimating remaining time..."
            return "${formatCompactDuration(etaMs)} left"
        }

        fun computeLocalEtaMs(remainingBytes: Long, localSpeedBps: Long): Long? {
            if (remainingBytes <= 0L || localSpeedBps <= 0L) return null
            val etaSec = (remainingBytes + localSpeedBps - 1L) / localSpeedBps
            if (etaSec <= 0L || etaSec > 86_400L * 7L) return null
            return etaSec * 1000L
        }
    }
}
