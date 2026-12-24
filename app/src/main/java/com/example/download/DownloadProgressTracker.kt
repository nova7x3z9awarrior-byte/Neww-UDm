package com.example.download

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Explicit lifecycle stage for an active download task.
 * Keeps network transfer progress clearly separated from post-download processing.
 */
enum class TransferStage(val label: String) {
    DOWNLOADING("Downloading"),
    PAUSING("Pausing"),
    ASSEMBLING("Assembling"),
    MERGING("Merging"),
    REMUXING("Remuxing"),
    CONVERTING("Converting"),
    SAVING("Saving"),
    VERIFYING("Verifying")
}

/**
 * Lightweight runtime telemetry snapshot emitted for an active or finalizing download.
 * Merging/remuxing/converting entries never contribute to [DownloadProgressTracker.totalNetworkSpeedBps].
 */
data class DownloadLiveTelemetry(
    val downloadId: String,
    val stage: TransferStage,
    val processedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val percent: Int? = null,
    val networkSpeedBps: Long = 0L,
    val isNetworkActive: Boolean = false,
    val detailText: String = "",
    val updatedAtMs: Long = 0L
)

/**
 * Coordinates UI state for bulk queue actions so buttons reflect in-flight pause/resume safely.
 */
data class BulkQueueState(
    val isPausingAll: Boolean = false,
    val isResumingAll: Boolean = false,
    val schedulingSuspended: Boolean = false
)

/**
 * Aggregates real-time actual received network bytes across active downloads on a smooth
 * 600 ms window without double-counting or letting merge/remux I/O inflate network speed.
 *
 * The sampler coroutine only runs while at least one network transfer is active so idle
 * CPU/battery usage stays at zero.
 */
class DownloadProgressTracker(
    private val scope: CoroutineScope,
    private val sampleIntervalMs: Long = 900L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private class ByteCounter {
        val pendingBytes = AtomicLong(0L)
        @Volatile var lastSampleSpeedBps: Long = 0L
        @Volatile var activeNetwork: Boolean = true
    }

    private val counters = ConcurrentHashMap<String, ByteCounter>()
    private val samplerLock = Any()
    private var samplerJob: Job? = null
    @Volatile private var samplerRunning: Boolean = false

    private val _totalNetworkSpeedBps = MutableStateFlow(0L)
    val totalNetworkSpeedBps: StateFlow<Long> = _totalNetworkSpeedBps.asStateFlow()

    private val _telemetryById = MutableStateFlow<Map<String, DownloadLiveTelemetry>>(emptyMap())
    val telemetryById: StateFlow<Map<String, DownloadLiveTelemetry>> = _telemetryById.asStateFlow()

    private val _bulkQueueState = MutableStateFlow(BulkQueueState())
    val bulkQueueState: StateFlow<BulkQueueState> = _bulkQueueState.asStateFlow()

    fun setBulkState(
        isPausingAll: Boolean = _bulkQueueState.value.isPausingAll,
        isResumingAll: Boolean = _bulkQueueState.value.isResumingAll,
        schedulingSuspended: Boolean = _bulkQueueState.value.schedulingSuspended
    ) {
        _bulkQueueState.value = BulkQueueState(
            isPausingAll = isPausingAll,
            isResumingAll = isResumingAll,
            schedulingSuspended = schedulingSuspended
        )
    }

    /**
     * Records actual newly received network bytes for [downloadId].
     * Never pass already-downloaded cumulative totals or disk-copy/merge byte counts here.
     */
    fun recordNetworkBytes(downloadId: String, deltaBytes: Long) {
        if (deltaBytes <= 0L) return
        val counter = counters.computeIfAbsent(downloadId) { ByteCounter() }
        counter.activeNetwork = true
        counter.pendingBytes.addAndGet(deltaBytes)
        if (!samplerRunning) {
            ensureSamplerRunning()
        }
    }

    /**
     * Returns a lightweight byte-recording closure bound to [downloadId] so tight network read
     * loops avoid repeating map lookups and lock checks on every 64 KB buffer read.
     */
    fun acquireByteRecorder(downloadId: String): (Long) -> Unit {
        var cached = counters.computeIfAbsent(downloadId) { ByteCounter() }
        cached.activeNetwork = true
        if (!samplerRunning) {
            ensureSamplerRunning()
        }
        return { deltaBytes ->
            if (deltaBytes > 0L) {
                var c = cached
                if (!c.activeNetwork) {
                    c = counters.computeIfAbsent(downloadId) { ByteCounter() }
                    c.activeNetwork = true
                    cached = c
                }
                c.pendingBytes.addAndGet(deltaBytes)
                if (!samplerRunning) {
                    ensureSamplerRunning()
                }
            }
        }
    }

    fun updateNetworkProgress(
        downloadId: String,
        downloadedBytes: Long,
        totalBytes: Long,
        detailText: String = ""
    ) {
        val now = clockMs()
        val counter = counters.computeIfAbsent(downloadId) { ByteCounter() }
        counter.activeNetwork = true
        val safePercent = if (totalBytes > 0L) {
            // Cap network progress at 99% so UI never shows 100% before finalization succeeds.
            ((downloadedBytes.coerceAtLeast(0L) * 100L) / totalBytes).toInt().coerceIn(0, 99)
        } else {
            null
        }
        val currentSpeed = counter.lastSampleSpeedBps
        _telemetryById.update { map ->
            map + (
                downloadId to DownloadLiveTelemetry(
                    downloadId = downloadId,
                    stage = TransferStage.DOWNLOADING,
                    processedBytes = downloadedBytes.coerceAtLeast(0L),
                    totalBytes = totalBytes,
                    percent = safePercent,
                    networkSpeedBps = currentSpeed,
                    isNetworkActive = true,
                    detailText = detailText,
                    updatedAtMs = now
                )
            )
        }
        ensureSamplerRunning()
    }

    /**
     * Transitions [downloadId] into a post-network finalization stage (Assembling, Merging,
     * Remuxing, Converting, Verifying, Saving). Immediately zeroes its network speed contribution.
     */
    fun updateFinalizationProgress(
        downloadId: String,
        stage: TransferStage,
        processedBytes: Long,
        totalBytes: Long,
        percent: Int? = null,
        detailText: String = ""
    ) {
        require(stage != TransferStage.DOWNLOADING) { "Use updateNetworkProgress for DOWNLOADING stage" }
        stopNetworkCounter(downloadId)
        val computedPct = when {
            percent != null -> percent.coerceIn(0, 99)
            totalBytes > 0L && processedBytes >= 0L -> ((processedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
            else -> null
        }
        val now = clockMs()
        _telemetryById.update { map ->
            map + (
                downloadId to DownloadLiveTelemetry(
                    downloadId = downloadId,
                    stage = stage,
                    processedBytes = processedBytes.coerceAtLeast(0L),
                    totalBytes = totalBytes,
                    percent = computedPct,
                    networkSpeedBps = 0L,
                    isNetworkActive = false,
                    detailText = detailText.ifBlank { stage.label },
                    updatedAtMs = now
                )
            )
        }
    }

    /**
     * Immediately marks [downloadId] as pausing and drops its network speed contribution while
     * active sockets/workers finish draining and flushing state off the main thread.
     */
    fun markPausing(downloadId: String, processedBytes: Long = 0L, totalBytes: Long = -1L) {
        val prev = _telemetryById.value[downloadId]
        val safeProcessed = processedBytes.coerceAtLeast(prev?.processedBytes ?: 0L)
        val safeTotal = if (totalBytes > 0L) totalBytes else (prev?.totalBytes ?: -1L)
        updateFinalizationProgress(
            downloadId = downloadId,
            stage = TransferStage.PAUSING,
            processedBytes = safeProcessed,
            totalBytes = safeTotal,
            percent = prev?.percent,
            detailText = "Pausing"
        )
    }

    fun getSpeedBps(downloadId: String): Long =
        counters[downloadId]?.takeIf { it.activeNetwork }?.lastSampleSpeedBps ?: 0L

    fun getTelemetry(downloadId: String): DownloadLiveTelemetry? =
        _telemetryById.value[downloadId]

    fun clearItem(downloadId: String) {
        stopNetworkCounter(downloadId)
        _telemetryById.update { map ->
            if (map.containsKey(downloadId)) map - downloadId else map
        }
    }

    fun clearAll() {
        counters.clear()
        _telemetryById.value = emptyMap()
        _totalNetworkSpeedBps.value = 0L
        synchronized(samplerLock) {
            samplerJob?.cancel()
            samplerJob = null
            samplerRunning = false
        }
    }

    /**
     * Triggers one immediate speed calculation window (useful for deterministic unit tests).
     */
    internal fun sampleOnce(elapsedMs: Long) {
        val safeElapsed = elapsedMs.coerceAtLeast(1L)
        var totalSpeed = 0L
        val speedSnapshot = HashMap<String, Long>(counters.size)
        val activeIter = counters.entries.iterator()
        while (activeIter.hasNext()) {
            val (id, counter) = activeIter.next()
            if (!counter.activeNetwork) {
                activeIter.remove()
                continue
            }
            val bytes = counter.pendingBytes.getAndSet(0L)
            val speed = (bytes * 1000L) / safeElapsed
            counter.lastSampleSpeedBps = speed
            speedSnapshot[id] = speed
            totalSpeed += speed
        }
        _totalNetworkSpeedBps.value = totalSpeed
        if (speedSnapshot.isNotEmpty()) {
            _telemetryById.update { current ->
                var changed = false
                val next = HashMap<String, DownloadLiveTelemetry>(current.size)
                for ((id, item) in current) {
                    val sampled = speedSnapshot[id]
                    if (item.isNetworkActive && sampled != null && sampled != item.networkSpeedBps) {
                        next[id] = item.copy(networkSpeedBps = sampled)
                        changed = true
                    } else {
                        next[id] = item
                    }
                }
                if (changed) next else current
            }
        }
    }

    private fun stopNetworkCounter(downloadId: String) {
        val removed = counters.remove(downloadId)
        if (removed != null) {
            removed.activeNetwork = false
            removed.pendingBytes.set(0L)
            removed.lastSampleSpeedBps = 0L
            recomputeTotalImmediate()
        }
    }

    private fun recomputeTotalImmediate() {
        var total = 0L
        for (c in counters.values) {
            if (c.activeNetwork) total += c.lastSampleSpeedBps
        }
        _totalNetworkSpeedBps.value = total
    }

    private fun ensureSamplerRunning() {
        if (samplerRunning) return
        synchronized(samplerLock) {
            if (samplerJob?.isActive == true) {
                samplerRunning = true
                return
            }
            samplerRunning = true
            samplerJob = scope.launch {
                try {
                    var lastTick = clockMs()
                    while (isActive) {
                        delay(sampleIntervalMs)
                        val now = clockMs()
                        val elapsed = (now - lastTick).coerceAtLeast(1L)
                        lastTick = now
                        sampleOnce(elapsed)
                        if (counters.isEmpty()) {
                            _totalNetworkSpeedBps.value = 0L
                            break
                        }
                    }
                } finally {
                    synchronized(samplerLock) {
                        samplerJob = null
                        samplerRunning = false
                    }
                }
            }
        }
    }

    companion object {
        fun formatSpeed(bytesPerSec: Long): String {
            if (bytesPerSec <= 0L) return "0 B/s"
            val kb = bytesPerSec / 1024.0
            val mb = kb / 1024.0
            return when {
                mb >= 1.0 -> "%.2f MB/s".format(mb)
                kb >= 1.0 -> "%.1f KB/s".format(kb)
                else -> "$bytesPerSec B/s"
            }
        }
    }
}
