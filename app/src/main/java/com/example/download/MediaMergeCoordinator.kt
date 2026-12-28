package com.example.download

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.util.concurrent.ThreadLocalRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Coordinates heavy media processing (merging, remuxing, container conversion) and provides
 * device-aware concurrency caps and jittered backoff helpers so low-RAM / entry-level CPUs
 * (e.g. Helio G36 / 6 GB RAM) stay responsive during downloads and merges.
 */
object MediaMergeCoordinator {

    /** Strict single-permit gate: at most one merge/remux runs at a time to prevent CPU/RAM/eMMC thrashing. */
    private val mergeSemaphore = Semaphore(1)

    @OptIn(ExperimentalCoroutinesApi::class)
    val mergeDispatcher = Dispatchers.IO.limitedParallelism(1)

    /**
     * Runs [block] on the dedicated single-lane merge dispatcher while holding the global merge
     * permit, keeping download workers and the UI thread completely free of merge contention.
     */
    suspend fun <T> withMergePermit(block: suspend () -> T): T =
        mergeSemaphore.withPermit {
            withContext(mergeDispatcher) {
                block()
            }
        }

    /**
     * Computes bounded exponential backoff with ±20% jitter so multiple failing workers do not
     * retry in lockstep against rate-limited servers.
     */
    fun computeRetryBackoffMs(
        attempt: Int,
        retryAfterMs: Long? = null,
        baseMs: Long = 400L,
        maxMs: Long = 8_000L,
        jitterRatio: Double = 0.2,
        randomDouble: Double = ThreadLocalRandom.current().nextDouble()
    ): Long {
        if (retryAfterMs != null && retryAfterMs > 0L) {
            return retryAfterMs.coerceIn(0L, maxMs.coerceAtLeast(retryAfterMs).coerceAtMost(30_000L))
        }
        val safeAttempt = attempt.coerceIn(0, 6)
        val raw = (baseMs * (1L shl safeAttempt)).coerceIn(0L, maxMs)
        val clampedJitter = jitterRatio.coerceIn(0.0, 0.5)
        val factor = (1.0 - clampedJitter) + (randomDouble.coerceIn(0.0, 1.0) * clampedJitter * 2.0)
        return (raw * factor).toLong().coerceIn(50L, maxMs)
    }

    /**
     * Returns a conservative, device-aware concurrency limit for segmented HTTP, HLS, and DASH
     * transfers without modifying user preferences.
     */
    fun computeRecommendedConcurrency(
        requested: Int,
        totalRamBytes: Long,
        isLowRamDevice: Boolean,
        cpuCores: Int,
        isMetered: Boolean,
        hardMax: Int = 8
    ): Int {
        val safeRequested = requested.coerceIn(1, hardMax)
        if (safeRequested == 1) return 1
        val ramGb = totalRamBytes / (1024L * 1024L * 1024L)
        val deviceCap = when {
            isLowRamDevice || (totalRamBytes > 0L && ramGb <= 3L) -> if (isMetered) 2 else 3
            totalRamBytes > 0L && ramGb <= 6L -> if (isMetered) 3 else 4
            cpuCores in 1..4 -> if (isMetered) 3 else 4
            else -> if (isMetered) 4 else hardMax
        }
        return minOf(safeRequested, deviceCap).coerceAtLeast(1)
    }

    fun computeRecommendedStreamConcurrency(
        context: Context,
        requested: Int,
        hardMax: Int = 6
    ): Int {
        val am = runCatching { context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
        val memInfo = ActivityManager.MemoryInfo()
        val totalMem = runCatching {
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem
        }.getOrDefault(0L)
        val isLowRam = runCatching { am?.isLowRamDevice == true }.getOrDefault(false)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val isMetered = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }.getOrDefault(false)
        return computeRecommendedConcurrency(
            requested = requested,
            totalRamBytes = totalMem,
            isLowRamDevice = isLowRam,
            cpuCores = cores,
            isMetered = isMetered,
            hardMax = hardMax
        )
    }

    fun computeRecommendedHttpPartCap(context: Context, requested: Int): Int {
        val am = runCatching { context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
        val memInfo = ActivityManager.MemoryInfo()
        val totalMem = runCatching {
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem
        }.getOrDefault(0L)
        val isLowRam = runCatching { am?.isLowRamDevice == true }.getOrDefault(false)
        val isMetered = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }.getOrDefault(false)
        val ramGb = totalMem / (1024L * 1024L * 1024L)
        val cap = when {
            isLowRam || (totalMem > 0L && ramGb <= 3L) -> if (isMetered) 2 else DownloadPartStore.BALANCED_MAX_PARTS
            totalMem > 0L && ramGb <= 6L -> if (isMetered) DownloadPartStore.BALANCED_MAX_PARTS else DownloadPartStore.PERFORMANCE_MAX_PARTS
            isMetered -> DownloadPartStore.BALANCED_MAX_PARTS
            else -> DownloadPartStore.PERFORMANCE_MAX_PARTS
        }
        return minOf(requested.coerceIn(1, DownloadPartStore.ADVANCED_MAX_PARTS), cap).coerceAtLeast(1)
    }
}
