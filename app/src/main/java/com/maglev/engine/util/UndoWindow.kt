/*
 * Ported verbatim from Kaos599/Maglev utils/undoWindow.ts (GPL-3.0).
 */
package com.maglev.engine.util

import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityManager
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * How long "Removed X · Undo" stays. Android can ask for longer through its accessibility timeout setting
 * (`AccessibilityManager.getRecommendedTimeoutMillis`, API 29+). Never shorter than the base.
 */
object UndoWindow {
    const val UNDO_BASE_MS = 5_000L
    const val BATCH_UNDO_BASE_MS = 8_000L

    @Volatile
    private var recommendedMs: Long? = null

    /** The window for a recommended timeout: the larger of it and the base; missing/invalid gives the base. */
    fun undoWindowMs(recommended: Long?, base: Long = UNDO_BASE_MS): Long =
        if (recommended != null && recommended > 0L) max(base, recommended) else base

    fun undoWindowMs(recommended: Double?, base: Long = UNDO_BASE_MS): Long =
        if (recommended != null && recommended.isFinite() && recommended > 0.0) {
            max(base, recommended.roundToLong())
        } else {
            base
        }

    fun setRecommendedUndoTimeout(ms: Long?) {
        recommendedMs = ms?.takeIf { it > 0L }
    }

    /** Reads Android's accessibility recommended timeout (API 29+) and caches it. */
    fun refreshFromSystem(context: Context): Long {
        val sys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                am?.getRecommendedTimeoutMillis(
                    UNDO_BASE_MS.toInt(),
                    AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS,
                )?.toLong()
            }.getOrNull()
        } else {
            null
        }
        setRecommendedUndoTimeout(sys)
        return undoWindowMs(sys, UNDO_BASE_MS)
    }

    fun singleUndoWindowMs(): Long = undoWindowMs(recommendedMs, UNDO_BASE_MS)

    fun batchUndoWindowMs(): Long = undoWindowMs(recommendedMs, BATCH_UNDO_BASE_MS)
}
