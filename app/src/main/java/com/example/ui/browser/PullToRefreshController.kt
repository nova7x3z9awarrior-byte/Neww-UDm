package com.example.ui.browser

import kotlin.math.abs

/**
 * Pure gesture state machine for WebView pull-to-refresh.
 *
 * Designed specifically because Android WebView does not emit Compose NestedScroll events.
 * Behavior guarantees:
 * - Only begins tracking when the gesture starts at the top of the page (scrollY <= 2).
 * - Requires deliberate downward drag beyond [activationSlopPx] and vertical dominance
 *   to avoid accidental triggers during taps, horizontal swipes, or slight jitter.
 * - Dragging down past [triggerThresholdPx] and then dragging back up below it cancels
 *   the trigger so releasing does NOT refresh.
 * - Refresh fires only on pointer release ([onUp]) while [currentOffsetPx] >= [triggerThresholdPx].
 */
internal class PullToRefreshController(
    private val activationSlopPx: Float,
    val triggerThresholdPx: Float,
    val maxPullPx: Float,
    private val damping: Float = 0.48f,
    private val verticalDominanceRatio: Float = 1.35f,
    private val topScrollTolerancePx: Int = 2
) {
    data class MoveResult(
        val offsetPx: Float,
        val isReady: Boolean,
        val consumed: Boolean,
        val justEngaged: Boolean
    )

    private var tracking = false
    private var engaged = false
    private var startX = 0f
    private var startY = 0f

    var currentOffsetPx: Float = 0f
        private set

    val isEngaged: Boolean
        get() = engaged

    val isReady: Boolean
        get() = engaged && currentOffsetPx >= triggerThresholdPx

    fun onDown(rawX: Float, rawY: Float, scrollY: Int, enabled: Boolean) {
        engaged = false
        currentOffsetPx = 0f
        if (!enabled || scrollY > topScrollTolerancePx) {
            tracking = false
            return
        }
        tracking = true
        startX = rawX
        startY = rawY
    }

    fun onMove(rawX: Float, rawY: Float, scrollY: Int, pointerCount: Int, enabled: Boolean): MoveResult {
        if (!enabled || !tracking || pointerCount > 1) {
            val wasEngaged = engaged
            onCancel()
            return MoveResult(
                offsetPx = 0f,
                isReady = false,
                consumed = wasEngaged,
                justEngaged = false
            )
        }

        val dx = rawX - startX
        val dy = rawY - startY

        if (!engaged) {
            // If the page started scrolling down away from top, abandon tracking so scrolling stays silky smooth.
            if (scrollY > topScrollTolerancePx) {
                tracking = false
                return MoveResult(0f, isReady = false, consumed = false, justEngaged = false)
            }
            // Cancel on clear upward swipe or horizontal gesture (drawer / carousel / slider).
            if (dy < -activationSlopPx || (abs(dx) > activationSlopPx && abs(dx) >= abs(dy))) {
                tracking = false
                return MoveResult(0f, isReady = false, consumed = false, justEngaged = false)
            }
            if (dy >= activationSlopPx && abs(dy) > abs(dx) * verticalDominanceRatio) {
                engaged = true
                currentOffsetPx = computeDampedOffset(dy)
                return MoveResult(
                    offsetPx = currentOffsetPx,
                    isReady = currentOffsetPx >= triggerThresholdPx,
                    consumed = true,
                    justEngaged = true
                )
            }
            return MoveResult(0f, isReady = false, consumed = false, justEngaged = false)
        }

        // Already engaged: smoothly follow finger up and down.
        // If user pushes back up above startY/slop, offset drops to 0 and isReady becomes false.
        currentOffsetPx = computeDampedOffset(dy)
        return MoveResult(
            offsetPx = currentOffsetPx,
            isReady = currentOffsetPx >= triggerThresholdPx,
            consumed = true,
            justEngaged = false
        )
    }

    /**
     * Completes the gesture on ACTION_UP.
     * Returns true ONLY if the pull stayed engaged AND is at or beyond [triggerThresholdPx] on release.
     */
    fun onUp(): Boolean {
        val shouldRefresh = engaged && currentOffsetPx >= triggerThresholdPx
        tracking = false
        engaged = false
        currentOffsetPx = 0f
        return shouldRefresh
    }

    fun onCancel() {
        tracking = false
        engaged = false
        currentOffsetPx = 0f
    }

    private fun computeDampedOffset(dy: Float): Float {
        val effectiveDy = (dy - activationSlopPx).coerceAtLeast(0f)
        return (effectiveDy * damping).coerceIn(0f, maxPullPx)
    }
}
