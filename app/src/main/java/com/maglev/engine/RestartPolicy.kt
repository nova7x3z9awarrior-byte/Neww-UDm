/*
 * Ported verbatim from Kaos599/Maglev RestartPolicy.kt and RestartEntry.kt (GPL-3.0).
 */
package com.maglev.engine

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log

/**
 * Pure decision for a sticky (headless) service restart. No android.* imports in policy objects.
 *
 * The persisted intent always wins: a user shutdown, a user "pause all" and a schedule pause keep the service
 * stopped. [RestartInput.activeTorrents] is the count of transfers that are busy or paused by a rule.
 * [UNKNOWN_COUNT] means the engine has not been started yet, so the count cannot veto a restart.
 */
data class RestartInput(
    val userShutdown: Boolean,
    val userPausedAll: Boolean,
    val scheduleHeld: Boolean,
    val activeTorrents: Int,
)

sealed class RestartDecision {
    object Resume : RestartDecision() {
        override fun toString() = "Resume"
    }

    object StayStopped : RestartDecision() {
        override fun toString() = "StayStopped"
    }
}

object RestartPolicy {
    const val UNKNOWN_COUNT = -1
    fun decide(input: RestartInput): RestartDecision = when {
        input.userShutdown || input.userPausedAll || input.scheduleHeld -> RestartDecision.StayStopped
        input.activeTorrents == 0 -> RestartDecision.StayStopped
        else -> RestartDecision.Resume
    }
}

enum class RestartEntryKind { BootCompleted, PackageReplaced, StickyRestart, AppOpen }

/** What an entry point must do besides re-arming the alarm and the feed worker, which always happens. */
data class RestartPlan(
    /** Try a headless foreground start. */
    val start: Boolean,
    /** Post the "Tap to continue" reminder when no start happened (not tried, or refused). */
    val remind: Boolean,
)

/** Pure decisions for restarting downloads after boot, an update or a swipe-away. No android.* imports. */
object RestartEntryPolicy {
    /** Android 15 stops BOOT_COMPLETED receivers from starting dataSync services. Older releases allow it. */
    fun canStartFromBoot(useSpecialUse: Boolean, sdk: Int): Boolean = useSpecialUse || sdk < 35

    fun plan(
        kind: RestartEntryKind,
        input: RestartInput,
        resumeAfterRestart: Boolean,
        useSpecialUse: Boolean,
        sdk: Int,
    ): RestartPlan {
        // A sticky restart already runs inside the service, and AppOpen has its own check.
        if (kind == RestartEntryKind.StickyRestart || kind == RestartEntryKind.AppOpen) {
            return RestartPlan(false, false)
        }
        if (RestartPolicy.decide(input) == RestartDecision.StayStopped || !resumeAfterRestart) {
            return RestartPlan(false, false)
        }
        return RestartPlan(start = canStartFromBoot(useSpecialUse, sdk), remind = true)
    }

    fun reminderTitle(count: Int): String = when {
        count == 1 -> "Tap to continue 1 download"
        count > 1 -> "Tap to continue $count downloads"
        else -> "Tap to continue your downloads"
    }

    /** Heartbeat gap above which Android is assumed to have killed the process. */
    const val GAP_MS = 2 * 60_000L

    /** When the app opens: gap > 2 min, the last state was running, and the service is not running now. */
    fun shouldShowStoppedNotice(
        nowMs: Long,
        heartbeatAtMs: Long,
        wasRunning: Boolean,
        serviceRunning: Boolean,
    ): Boolean =
        heartbeatAtMs > 0L && nowMs - heartbeatAtMs > GAP_MS && wasRunning && !serviceRunning
}

/** SharedPreferences keys read headless. */
object RestartPrefs {
    const val ENGINE = "maglev_engine"
    const val GOV = "maglev_governance"
    const val KEY_USER_SHUTDOWN = "user_shutdown"
    const val KEY_USER_PAUSED_ALL = "user_paused_all"
    const val KEY_WANTED = "service_wanted"
    const val KEY_LAST_ACTIVE = "lastActiveCount"
    const val KEY_HEARTBEAT = "heartbeat_at"
    const val KEY_RESUME_AFTER_RESTART = "resumeAfterRestart"

    /** Timestamp of the newest user-requested exit already acted on, so one exit restarts the service once. */
    const val KEY_EXIT_HANDLED = "user_exit_handled_at"
    private const val HEARTBEAT_EVERY_MS = 10_000L
    const val STOPPED_NOTICE = "UDM was stopped by Android. Downloads resumed."

    @Volatile
    private var lastBeat = 0L

    fun resumeAfterRestart(c: Context): Boolean =
        c.getSharedPreferences(GOV, Context.MODE_PRIVATE).getBoolean(KEY_RESUME_AFTER_RESTART, true)

    fun setResumeAfterRestart(c: Context, value: Boolean) {
        c.getSharedPreferences(GOV, Context.MODE_PRIVATE).edit().putBoolean(KEY_RESUME_AFTER_RESTART, value).apply()
    }

    fun setUserShutdown(c: Context, value: Boolean) {
        c.getSharedPreferences(ENGINE, Context.MODE_PRIVATE).edit().putBoolean(KEY_USER_SHUTDOWN, value).apply()
    }

    fun setUserPausedAll(c: Context, value: Boolean) {
        c.getSharedPreferences(ENGINE, Context.MODE_PRIVATE).edit().putBoolean(KEY_USER_PAUSED_ALL, value).apply()
    }

    fun setWanted(c: Context, value: Boolean) {
        c.getSharedPreferences(ENGINE, Context.MODE_PRIVATE).edit().putBoolean(KEY_WANTED, value).apply()
    }

    /** Called on every telemetry tick: the heartbeat (throttled to 10 s) and [KEY_LAST_ACTIVE] when it changes. */
    fun recordTick(c: Context, activeCount: Int) {
        val p = c.getSharedPreferences(ENGINE, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val e = p.edit()
        var dirty = false
        if (now - lastBeat >= HEARTBEAT_EVERY_MS) {
            lastBeat = now
            e.putLong(KEY_HEARTBEAT, now)
            dirty = true
        }
        if (p.getInt(KEY_LAST_ACTIVE, Int.MIN_VALUE) != activeCount) {
            e.putInt(KEY_LAST_ACTIVE, activeCount)
            dirty = true
        }
        if (dirty) e.apply()
    }

    /** Persisted intent plus the last known active count. A missing count (older install) is UNKNOWN. */
    fun input(c: Context, scheduleHeld: Boolean = false): RestartInput {
        val p = c.getSharedPreferences(ENGINE, Context.MODE_PRIVATE)
        return RestartInput(
            userShutdown = p.getBoolean(KEY_USER_SHUTDOWN, false),
            userPausedAll = p.getBoolean(KEY_USER_PAUSED_ALL, false),
            scheduleHeld = scheduleHeld,
            activeTorrents = if (p.contains(KEY_LAST_ACTIVE)) p.getInt(KEY_LAST_ACTIVE, 0) else RestartPolicy.UNKNOWN_COUNT,
        )
    }

    /**
     * True once per user-requested exit: the newest process exit of this app was REASON_USER_REQUESTED and is
     * newer than the last one handled. API 30+ only.
     */
    fun userStoppedSinceLastCheck(c: Context, p: SharedPreferences): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val last = am.getHistoricalProcessExitReasons(c.packageName, 0, 1).firstOrNull() ?: return false
            if (last.reason != ApplicationExitInfo.REASON_USER_REQUESTED) return false
            if (last.timestamp <= p.getLong(KEY_EXIT_HANDLED, 0L)) return false
            p.edit().putLong(KEY_EXIT_HANDLED, last.timestamp).apply()
            true
        } catch (t: Throwable) {
            Log.w("MaglevRestart", "exit reasons unavailable", t)
            false
        }
    }

    /**
     * AppOpen check: returns true when the one-time notice is due.
     * The heartbeat is reset so the notice cannot repeat.
     */
    fun checkAppOpenRecovery(c: Context, serviceRunning: Boolean): Boolean {
        val p = c.getSharedPreferences(ENGINE, Context.MODE_PRIVATE)
        val running = p.getBoolean(KEY_WANTED, false) &&
            p.getInt(KEY_LAST_ACTIVE, 0) > 0 &&
            !p.getBoolean(KEY_USER_SHUTDOWN, false) &&
            !p.getBoolean(KEY_USER_PAUSED_ALL, false)
        val now = System.currentTimeMillis()
        val userStopped = running && !serviceRunning && userStoppedSinceLastCheck(c, p)
        val due = userStopped || RestartEntryPolicy.shouldShowStoppedNotice(
            now, p.getLong(KEY_HEARTBEAT, 0L), running, serviceRunning,
        )
        if (due) {
            p.edit().putLong(KEY_HEARTBEAT, now).apply()
        }
        return due
    }
}
