package com.example.download

import android.content.Context
import android.util.Log
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.SettingsRepository
import com.example.data.preferences.UdmSettings
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import okhttp3.OkHttpClient
import okhttp3.Request

internal class DownloadTransferRunner(
    private val context: Context,
    private val activeDirProvider: () -> File,
    private val downloadDao: DownloadDao,
    private val settingsRepository: SettingsRepository,
    private val isDashItem: (DownloadEntity) -> Boolean,
    private val progressTracker: DownloadProgressTracker? = null
) {

    suspend fun flushPersistedByteProgress(id: String) {
        val activeDir = activeDirProvider()
        val item = downloadDao.getById(id)
        val dashWorkDir = File(activeDir, "dash_$id")
        if ((item != null && isDashItem(item)) || dashWorkDir.exists()) {
            val dashBytes = DashMuxer.computeDownloadedBytes(dashWorkDir)
            downloadDao.updateDownloadedBytesOnly(id, dashBytes.coerceAtLeast(0L))
            return
        }
        val hlsWorkDir = File(activeDir, "hls_$id")
        if (item?.isHls == true || hlsWorkDir.exists()) {
            val hlsBytes = HlsMuxer.computeDownloadedBytes(hlsWorkDir)
            downloadDao.updateDownloadedBytesOnly(id, hlsBytes.coerceAtLeast(0L))
            return
        }
        val chunksRaw = downloadDao.getChunks(id)
        val partsDir = DownloadPartStore.partsDirFor(activeDir, id)
        val expectedTotal = item?.totalBytes ?: -1L
        val chunks = if (partsDir.exists() &&
            (chunksRaw.isEmpty() || (expectedTotal > 0L && !DownloadPartStore.isValidPartition(chunksRaw, expectedTotal)))
        ) {
            val manifest = DownloadPartStore.loadManifest(partsDir, id, expectedTotal)
            if (manifest != null) {
                val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, manifest)
                if (chunksRaw.isNotEmpty()) downloadDao.deleteChunks(id)
                downloadDao.upsertChunks(reconciled)
                val manifestTotal = if (expectedTotal > 0L) expectedTotal else reconciled.maxOf { it.endByte } + 1L
                DownloadPartStore.saveManifest(partsDir, id, manifestTotal, reconciled)
                reconciled
            } else {
                chunksRaw
            }
        } else {
            chunksRaw
        }
        val best = if (chunks.isNotEmpty() && partsDir.exists()) {
            val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, chunks)
            downloadDao.upsertChunks(reconciled)
            if (expectedTotal > 0L && DownloadPartStore.isValidPartition(reconciled, expectedTotal)) {
                DownloadPartStore.saveManifest(partsDir, id, expectedTotal, reconciled)
            }
            reconciled.sumOf { (it.currentByte - it.startByte).coerceAtLeast(0L) }
        } else if (partsDir.exists()) {
            partsDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".bin") }
                ?.sumOf { it.length().coerceAtLeast(0L) } ?: 0L
        } else {
            val partFile = File(activeDir, "$id.part")
            val partBytes = if (partFile.exists()) partFile.length().coerceAtLeast(0L) else 0L
            if (chunks.isNotEmpty() && partBytes <= 0L) {
                val reconciled = chunks.map { it.copy(currentByte = it.startByte, completed = false) }
                downloadDao.upsertChunks(reconciled)
                0L
            } else {
                partBytes
            }
        }
        downloadDao.updateDownloadedBytesOnly(id, best.coerceAtLeast(0L))
    }

    suspend fun downloadMultiPart(
        downloadId: String,
        url: String,
        headers: Map<String, String>,
        etag: String,
        lastModified: String = "",
        partsDir: File,
        assembledFile: File,
        totalBytes: Long,
        partsCount: Int,
        bufferBytes: Int,
        wifiOnly: Boolean,
        autoRetry: Boolean,
        httpClient: OkHttpClient
    ) = withContext(Dispatchers.IO) {
        if (!partsDir.exists()) partsDir.mkdirs()

        val activeDir = activeDirProvider()
        val existingChunks = downloadDao.getChunks(downloadId)
        val hasValidPartition = DownloadPartStore.isValidPartition(existingChunks, totalBytes)
        val chunks = if (hasValidPartition) {
            DownloadPartStore.reconcileChunksWithDisk(partsDir, existingChunks)
        } else {
            val recoveredManifest = DownloadPartStore.loadManifest(partsDir, downloadId, totalBytes)
            if (recoveredManifest != null) {
                Log.w("DownloadEngine", "Recovered multi-part metadata from parts.json for $downloadId")
                val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, recoveredManifest)
                if (existingChunks.isNotEmpty()) downloadDao.deleteChunks(downloadId)
                reconciled
            } else {
                val anyManifest = DownloadPartStore.loadManifest(partsDir, downloadId, -1L)
                val existingBinBytes = partsDir.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".bin") }
                    ?.sumOf { it.length().coerceAtLeast(0L) } ?: 0L
                if (existingBinBytes > 0L) {
                    if (anyManifest != null) {
                        val oldTotal = anyManifest.maxOfOrNull { it.endByte }?.plus(1L) ?: -1L
                        if (oldTotal > 0L && oldTotal != totalBytes) {
                            throw IllegalStateException(
                                "File size changed on server (${oldTotal / 1024} KB -> ${totalBytes / 1024} KB; ${existingBinBytes / 1024} KB preserved). Tap Redownload to restart."
                            )
                        }
                    }
                    throw IllegalStateException(
                        "Saved part metadata mismatch (${existingBinBytes / 1024} KB preserved on disk). Tap Redownload to restart."
                    )
                }
                if (existingChunks.isNotEmpty()) downloadDao.deleteChunks(downloadId)
                DownloadPartStore.deletePartsDir(activeDir, downloadId)
                partsDir.mkdirs()
                DownloadPartStore.createInitialChunks(downloadId, totalBytes, partsCount)
            }
        }
        downloadDao.upsertChunks(chunks)
        DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, chunks)

        val splitMutex = Mutex()
        val chunkState = LinkedHashMap<Int, DownloadChunkEntity>()
        val cursorMap = ConcurrentHashMap<Int, AtomicLong>()
        val endByteMap = ConcurrentHashMap<Int, AtomicLong>()
        val completedSet = ConcurrentHashMap.newKeySet<Int>()
        val pendingQueue = ArrayDeque<Int>()
        var maxChunkIdx = -1

        for (c in chunks) {
            chunkState[c.chunkIndex] = c
            cursorMap[c.chunkIndex] = AtomicLong(c.currentByte)
            endByteMap[c.chunkIndex] = AtomicLong(c.endByte)
            if (c.completed) {
                completedSet.add(c.chunkIndex)
            } else {
                pendingQueue.addLast(c.chunkIndex)
            }
            if (c.chunkIndex > maxChunkIdx) maxChunkIdx = c.chunkIndex
        }
        val nextChunkIdx = AtomicInteger(maxChunkIdx + 1)

        val initialDownloaded = chunks.sumOf { (it.currentByte - it.startByte).coerceAtLeast(0L) }
        val totalDownloaded = AtomicLong(initialDownloaded)
        val windowBytes = AtomicLong(0L)
        val initialItemCap = downloadDao.getPerItemSpeedLimit(downloadId) ?: 0L
        val speedLimit = AtomicLong(
            DownloadHelpers.effectiveSpeedLimitBytes(
                settingsRepository.getCurrent().speedLimitBytesPerSec,
                initialItemCap
            )
        )
        val activeWorkers = AtomicInteger(0)

        suspend fun snapshotChunksForDb(): List<DownloadChunkEntity> = splitMutex.withLock {
            chunkState.values.map { c ->
                val end = endByteMap[c.chunkIndex]?.get() ?: c.endByte
                val cur = (cursorMap[c.chunkIndex]?.get() ?: c.currentByte).coerceIn(c.startByte, end + 1L)
                c.copy(
                    endByte = end,
                    currentByte = cur,
                    completed = completedSet.contains(c.chunkIndex) || cur > end
                )
            }
        }

        val progressJob = launch {
            var lastTick = System.currentTimeMillis()
            var lastGuardCheck = System.currentTimeMillis()
            var lastChunkFlush = System.currentTimeMillis()
            while (true) {
                delay(750L)
                val now = System.currentTimeMillis()
                val elapsed = (now - lastTick).coerceAtLeast(1L)
                val delta = windowBytes.getAndSet(0L)
                val speed = (delta * 1000L) / elapsed
                lastTick = now
                val currentBytes = totalDownloaded.get().coerceAtMost(totalBytes)
                progressTracker?.updateNetworkProgress(
                    downloadId = downloadId,
                    downloadedBytes = currentBytes,
                    totalBytes = totalBytes
                )
                downloadDao.updateProgress(
                    id = downloadId,
                    downloadedBytes = currentBytes,
                    totalBytes = totalBytes,
                    speed = speed,
                    status = DownloadStatus.DOWNLOADING
                )
                if (now - lastChunkFlush >= 4000L) {
                    lastChunkFlush = now
                    runCatching {
                        val snap = snapshotChunksForDb()
                        downloadDao.upsertChunks(snap)
                        DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, snap)
                    }.onFailure { err ->
                        Log.w("DownloadEngine", "Periodic chunk flush failed for $downloadId", err)
                    }
                }
                if (now - lastGuardCheck > 2500L) {
                    lastGuardCheck = now
                    val liveSettings = settingsRepository.getCurrent()
                    val itemCap = downloadDao.getPerItemSpeedLimit(downloadId) ?: 0L
                    speedLimit.set(
                        DownloadHelpers.effectiveSpeedLimitBytes(liveSettings.speedLimitBytesPerSec, itemCap)
                    )
                    DownloadNetworkProber.checkEnvironmentGuards(context, liveSettings, wifiOnly)?.let { reason ->
                        throw PauseForGuardException(reason)
                    }
                }
            }
        }

        try {
            val workerCount = minOf(partsCount.coerceIn(1, DownloadPartStore.MAX_TOTAL_PARTS), maxOf(1, pendingQueue.size))
            if (pendingQueue.isNotEmpty()) {
                coroutineScope {
                    val workers = (0 until workerCount).map {
                        async {
                            while (true) {
                                coroutineContext.ensureActive()
                                val nextTask = splitMutex.withLock {
                                    if (pendingQueue.isNotEmpty()) {
                                        val idx = pendingQueue.removeFirst()
                                        val c = chunkState[idx] ?: return@withLock null
                                        c to endByteMap[idx]!!
                                    } else {
                                        val curSnapshot = chunkState.values.map { c ->
                                            val e = endByteMap[c.chunkIndex]?.get() ?: c.endByte
                                            val cur = (cursorMap[c.chunkIndex]?.get() ?: c.currentByte)
                                            c.copy(
                                                endByte = e,
                                                currentByte = cur,
                                                completed = completedSet.contains(c.chunkIndex) || cur > e
                                            )
                                        }
                                        val cursorSnapshot = cursorMap.mapValues { it.value.get() }
                                        val split = DownloadPartStore.computeDynamicSplit(
                                            downloadId = downloadId,
                                            currentChunks = curSnapshot,
                                            currentCursors = cursorSnapshot,
                                            nextChunkIndex = nextChunkIdx.get(),
                                            maxTotalParts = DownloadPartStore.MAX_TOTAL_PARTS
                                        ) ?: return@withLock null

                                        val (updatedParent, stolen) = split
                                        nextChunkIdx.incrementAndGet()
                                        chunkState[updatedParent.chunkIndex] = updatedParent
                                        endByteMap[updatedParent.chunkIndex]?.set(updatedParent.endByte)
                                        chunkState[stolen.chunkIndex] = stolen
                                        cursorMap[stolen.chunkIndex] = AtomicLong(stolen.startByte)
                                        endByteMap[stolen.chunkIndex] = AtomicLong(stolen.endByte)
                                        val fullSnapshot = chunkState.values.map { c ->
                                            val e = endByteMap[c.chunkIndex]?.get() ?: c.endByte
                                            val cur = (cursorMap[c.chunkIndex]?.get() ?: c.currentByte).coerceIn(c.startByte, e + 1L)
                                            c.copy(
                                                endByte = e,
                                                currentByte = cur,
                                                completed = completedSet.contains(c.chunkIndex) || cur > e
                                            )
                                        }
                                        runCatching {
                                            withContext(NonCancellable) {
                                                downloadDao.upsertChunks(listOf(updatedParent, stolen))
                                                DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, fullSnapshot)
                                            }
                                        }.onFailure { err ->
                                            Log.w("DownloadEngine", "Failed to persist split chunks for $downloadId", err)
                                        }
                                        stolen to endByteMap[stolen.chunkIndex]!!
                                    }
                                } ?: break

                                val (taskChunk, endByteRef) = nextTask
                                val cursorRef = cursorMap[taskChunk.chunkIndex]!!
                                val partFile = DownloadPartStore.partFileInDir(partsDir, taskChunk.chunkIndex)
                                activeWorkers.incrementAndGet()
                                try {
                                    downloadChunkWithRetry(
                                        downloadId = downloadId,
                                        url = url,
                                        headers = headers,
                                        etag = etag,
                                        lastModified = lastModified,
                                        expectedTotalBytes = totalBytes,
                                        chunk = taskChunk,
                                        partFile = partFile,
                                        cursorRef = cursorRef,
                                        endByteRef = endByteRef,
                                        totalDownloaded = totalDownloaded,
                                        windowBytes = windowBytes,
                                        bufferBytes = bufferBytes,
                                        speedCapProvider = {
                                            val cap = speedLimit.get()
                                            val active = activeWorkers.get().coerceAtLeast(1)
                                            if (cap > 0L) (cap / active).coerceAtLeast(8192L) else 0L
                                        },
                                        autoRetry = autoRetry,
                                        httpClient = httpClient
                                    )
                                    val finalEnd = endByteRef.get()
                                    val finalCursor = cursorRef.get()
                                    if (finalCursor > finalEnd) {
                                        completedSet.add(taskChunk.chunkIndex)
                                        splitMutex.withLock {
                                            val updated = taskChunk.copy(
                                                endByte = finalEnd,
                                                currentByte = finalEnd + 1L,
                                                completed = true
                                            )
                                            chunkState[taskChunk.chunkIndex] = updated
                                            val fullSnapshot = chunkState.values.map { c ->
                                                val e = endByteMap[c.chunkIndex]?.get() ?: c.endByte
                                                val cur = (cursorMap[c.chunkIndex]?.get() ?: c.currentByte).coerceIn(c.startByte, e + 1L)
                                                c.copy(
                                                    endByte = e,
                                                    currentByte = cur,
                                                    completed = completedSet.contains(c.chunkIndex) || cur > e
                                                )
                                            }
                                            withContext(NonCancellable) {
                                                downloadDao.upsertChunks(listOf(updated))
                                                DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, fullSnapshot)
                                            }
                                        }
                                    }
                                } finally {
                                    activeWorkers.decrementAndGet()
                                }
                            }
                        }
                    }
                    workers.awaitAll()
                }
            }
        } finally {
            progressJob.cancel()
            runCatching {
                withContext(NonCancellable) {
                    val snap = snapshotChunksForDb()
                    downloadDao.upsertChunks(snap)
                    DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, snap)
                }
            }.onFailure { err ->
                Log.w("DownloadEngine", "Final chunk flush failed for $downloadId", err)
            }
        }

        coroutineContext.ensureActive()
        val finalChunks = DownloadPartStore.reconcileChunksWithDisk(partsDir, snapshotChunksForDb())
        downloadDao.upsertChunks(finalChunks)
        DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, finalChunks)
        val incomplete = finalChunks.filter { !it.completed }
        if (incomplete.isNotEmpty()) {
            throw IllegalStateException("Download incomplete (${incomplete.size} part(s) remaining). Tap Resume.")
        }

        val job = coroutineContext[Job]
        progressTracker?.updateFinalizationProgress(
            downloadId = downloadId,
            stage = TransferStage.ASSEMBLING,
            processedBytes = 0L,
            totalBytes = totalBytes,
            percent = 0,
            detailText = "Assembling"
        )
        downloadDao.updateStatus(downloadId, DownloadStatus.MUXING, "Assembling parts")
        val assembledOk = DownloadPartStore.assemblePartsToFile(
            partsDir = partsDir,
            chunks = finalChunks,
            totalBytes = totalBytes,
            destinationFile = assembledFile,
            onProgress = { written, total ->
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 99) else null
                progressTracker?.updateFinalizationProgress(
                    downloadId = downloadId,
                    stage = TransferStage.ASSEMBLING,
                    processedBytes = written,
                    totalBytes = total,
                    percent = pct,
                    detailText = "Assembling"
                )
            },
            isCancelled = { job?.isActive == false }
        )
        coroutineContext.ensureActive()
        if (!assembledOk) {
            throw IllegalStateException("Failed to verify assembled file. Part files preserved — tap Resume to retry assembly.")
        }
    }

    private suspend fun downloadChunkWithRetry(
        downloadId: String,
        url: String,
        headers: Map<String, String>,
        etag: String,
        lastModified: String,
        expectedTotalBytes: Long,
        chunk: DownloadChunkEntity,
        partFile: File,
        cursorRef: AtomicLong,
        endByteRef: AtomicLong,
        totalDownloaded: AtomicLong,
        windowBytes: AtomicLong,
        bufferBytes: Int,
        speedCapProvider: () -> Long,
        autoRetry: Boolean,
        httpClient: OkHttpClient
    ) {
        val maxAttempts = if (autoRetry) 6 else 2
        var attempt = 0
        val ifRangeValue = when {
            DownloadHelpers.isStrongEtag(etag) -> etag.trim()
            lastModified.isNotBlank() -> lastModified.trim()
            else -> ""
        }
        var useIfRange = ifRangeValue.isNotEmpty()
        var retriedWithoutIfRange = false
        val buf = ByteArray(bufferBytes)

        val onDiskStart = if (partFile.exists()) partFile.length().coerceAtLeast(0L) else 0L
        val expectedInitialEnd = endByteRef.get()
        val expectedInitialLen = (expectedInitialEnd - chunk.startByte + 1L).coerceAtLeast(0L)
        if (onDiskStart > expectedInitialLen) {
            runCatching { RandomAccessFile(partFile, "rw").use { it.setLength(expectedInitialLen) } }
        }
        val clampedDiskLen = minOf(onDiskStart, expectedInitialLen)
        cursorRef.set(chunk.startByte + clampedDiskLen)

        while (true) {
            val currentEnd = endByteRef.get()
            var cursor = cursorRef.get()
            if (cursor > currentEnd) break

            attempt++
            var retryDelayMs: Long? = null
            try {
                val reqBuilder = Request.Builder().url(url)
                headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
                reqBuilder.header("Accept-Encoding", "identity")
                reqBuilder.header("Range", "bytes=$cursor-$currentEnd")
                if (useIfRange) {
                    reqBuilder.header("If-Range", ifRangeValue)
                }

                var retryWithoutIfRangeNow = false
                val call = httpClient.newCall(reqBuilder.build())
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { call.cancel() }
                }
                try {
                    call.execute().use { resp ->
                        if (resp.code == 416) {
                            val cr = DownloadHelpers.parseContentRangeDetails(resp.header("Content-Range"))
                            if (cr.total != null && (cr.total <= cursor || cursor > endByteRef.get())) {
                                if (expectedTotalBytes > 0L && cr.total != expectedTotalBytes) {
                                    throw IllegalStateException("File size changed on server (HTTP 416). Existing data preserved.")
                                }
                                cursorRef.set(endByteRef.get() + 1L)
                                return@use
                            }
                            if (useIfRange && !retriedWithoutIfRange) {
                                useIfRange = false
                                retriedWithoutIfRange = true
                                retryWithoutIfRangeNow = true
                                return@use
                            }
                            throw IllegalStateException("Range not satisfiable (HTTP 416)")
                        }
                        if (resp.code == 401 || resp.code == 403 || resp.code == 410) {
                            throw IllegalStateException("Link expired (HTTP ${resp.code}). Tap Refresh link to resume.")
                        }
                        if (resp.code == 404) {
                            throw IllegalStateException("File not found (HTTP 404).")
                        }
                        if (resp.code == 429 || resp.code == 503) {
                            retryDelayMs = MediaMergeCoordinator.computeRetryBackoffMs(
                                attempt = attempt,
                                retryAfterMs = DownloadHelpers.parseRetryAfterMillis(resp.header("Retry-After")),
                                baseMs = 800L,
                                maxMs = 8_000L
                            )
                            throw IllegalStateException("Server busy (HTTP ${resp.code})")
                        }
                        if (resp.code == 200) {
                            if (useIfRange) {
                                val respEtag = resp.header("ETag").orEmpty()
                                if (DownloadHelpers.isStrongEtag(etag) && DownloadHelpers.isStrongEtag(respEtag) && etag.trim() != respEtag.trim()) {
                                    throw IllegalStateException("File changed on server (ETag mismatch). Existing data preserved.")
                                }
                                if (!retriedWithoutIfRange) {
                                    useIfRange = false
                                    retriedWithoutIfRange = true
                                    retryWithoutIfRangeNow = true
                                    return@use
                                }
                            }
                            throw RangeNotSupportedException()
                        }
                        if (resp.code == 206) {
                            val cr = DownloadHelpers.parseContentRangeDetails(resp.header("Content-Range"))
                            if (cr.start == null || cr.start != cursor) {
                                throw IllegalStateException("Server returned invalid Content-Range ${resp.header("Content-Range")} (expected start $cursor)")
                            }
                            if (cr.end != null && cr.end < cr.start) {
                                throw IllegalStateException("Server returned inverted Content-Range ${resp.header("Content-Range")}")
                            }
                            if (expectedTotalBytes > 0L && cr.total != null && cr.total != expectedTotalBytes) {
                                throw IllegalStateException("File size changed on server (Content-Range total ${cr.total} != $expectedTotalBytes)")
                            }
                        } else if (!resp.isSuccessful) {
                            throw IllegalStateException("HTTP ${resp.code}")
                        } else {
                            throw RangeNotSupportedException()
                        }
                        val respContentType = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                        val expectHtml = DownloadHelpers.isHtmlExpectedFileName(url.substringBefore('?'))
                        if (!expectHtml && (respContentType == "text/html" || respContentType == "application/xhtml+xml")) {
                            throw IllegalStateException("Server returned an HTML error/login page instead of the file (HTTP ${resp.code}).")
                        }
                        val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty body")
                        var throttleWindowStart = System.currentTimeMillis()
                        var throttleBytes = 0L
                        var checkedOffsetZeroHtml = cursor != 0L || expectHtml
                        val recordNetworkBytes = progressTracker?.acquireByteRecorder(downloadId)

                        BufferedOutputStream(
                            FileOutputStream(partFile, partFile.exists() && partFile.length() > 0L),
                            256 * 1024
                        ).use { out ->
                            try {
                                stream.use { input ->
                                    while (true) {
                                        coroutineContext.ensureActive()
                                        val allowedEnd = endByteRef.get()
                                        val remaining = allowedEnd - cursor + 1L
                                        if (remaining <= 0L) break

                                        val maxRead = minOf(buf.size.toLong(), remaining).toInt()
                                        val read = input.read(buf, 0, maxRead)
                                        if (read == -1) break

                                        if (!checkedOffsetZeroHtml) {
                                            checkedOffsetZeroHtml = true
                                            if (DownloadHelpers.isLikelyHtmlResponse(buf, read)) {
                                                throw IllegalStateException("Server returned an HTML page instead of the requested file.")
                                            }
                                        }

                                        val postReadEnd = endByteRef.get()
                                        val allowedWrite = minOf(read.toLong(), (postReadEnd - cursor + 1L).coerceAtLeast(0L)).toInt()
                                        if (allowedWrite <= 0) break

                                        out.write(buf, 0, allowedWrite)
                                        cursor += allowedWrite
                                        cursorRef.set(cursor)
                                        totalDownloaded.addAndGet(allowedWrite.toLong())
                                        windowBytes.addAndGet(allowedWrite.toLong())
                                        recordNetworkBytes?.invoke(allowedWrite.toLong())

                                        val perWorkerSpeedCap = speedCapProvider()
                                        if (perWorkerSpeedCap > 0L) {
                                            throttleBytes += allowedWrite
                                            val elapsed = System.currentTimeMillis() - throttleWindowStart
                                            val expectedMs = (throttleBytes * 1000L) / perWorkerSpeedCap
                                            if (expectedMs > elapsed) {
                                                delay((expectedMs - elapsed).coerceAtMost(500L))
                                            }
                                            if (elapsed > 1000L) {
                                                throttleWindowStart = System.currentTimeMillis()
                                                throttleBytes = 0L
                                            }
                                        }
                                    }
                                }
                            } finally {
                                runCatching { out.flush() }
                            }
                        }
                    }
                } finally {
                    cancelHandle?.dispose()
                }

                val targetLen = (endByteRef.get() - chunk.startByte + 1L).coerceAtLeast(0L)
                if (partFile.exists() && partFile.length() > targetLen) {
                    runCatching { RandomAccessFile(partFile, "rw").use { it.setLength(targetLen) } }
                    cursorRef.set(chunk.startByte + targetLen)
                }

                if (retryWithoutIfRangeNow) {
                    continue
                }
                if (cursorRef.get() > endByteRef.get()) {
                    break
                } else {
                    if (attempt >= maxAttempts) throw IllegalStateException("Stream ended early on part ${chunk.chunkIndex}")
                    delay(MediaMergeCoordinator.computeRetryBackoffMs(attempt = attempt, baseMs = 450L, maxMs = 4_000L))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (rnse: RangeNotSupportedException) {
                throw rnse
            } catch (t: Throwable) {
                coroutineContext.ensureActive()
                val msg = t.message.orEmpty()
                val fatal = msg.contains("Link expired") ||
                    msg.contains("File not found") ||
                    msg.contains("File changed on server") ||
                    msg.contains("File size changed on server") ||
                    msg.contains("invalid Content-Range") ||
                    msg.contains("inverted Content-Range") ||
                    msg.contains("Range not satisfiable") ||
                    msg.contains("Server returned an HTML") ||
                    msg.contains("ENOSPC", ignoreCase = true) ||
                    msg.contains("No space left", ignoreCase = true) ||
                    msg.contains("Not enough storage", ignoreCase = true)
                if (fatal || (retryDelayMs == null && !DownloadNetworkProber.isAnyNetworkConnected(context)) || attempt >= maxAttempts) throw t
                delay(retryDelayMs ?: MediaMergeCoordinator.computeRetryBackoffMs(attempt = attempt, baseMs = 600L, maxMs = 4_000L))
            }
        }
    }

    suspend fun downloadSingleStream(
        downloadId: String,
        url: String,
        headers: Map<String, String>,
        etag: String,
        lastModified: String = "",
        partFile: File,
        knownTotal: Long,
        acceptRanges: Boolean,
        bufferBytes: Int,
        wifiOnly: Boolean,
        autoRetry: Boolean,
        httpClient: OkHttpClient
    ) = withContext(Dispatchers.IO) {
        val maxAttempts = if (autoRetry) 5 else 2
        var attempt = 0
        val ifRangeValue = when {
            DownloadHelpers.isStrongEtag(etag) -> etag.trim()
            lastModified.isNotBlank() -> lastModified.trim()
            else -> ""
        }
        var useIfRange = ifRangeValue.isNotEmpty()
        var retriedWithoutIfRange = false
        val buf = ByteArray(bufferBytes)

        while (true) {
            attempt++
            var retryDelayMs: Long? = null
            try {
                val existingBytes = if (partFile.exists()) partFile.length().coerceAtLeast(0L) else 0L
                if (knownTotal > 0L && existingBytes == knownTotal) {
                    downloadDao.updateProgress(downloadId, existingBytes, knownTotal, 0L, DownloadStatus.DOWNLOADING)
                    break
                }
                if (existingBytes > 0L && !acceptRanges) {
                    throw IllegalStateException("Server does not support resume. Existing ${existingBytes / 1024} KB preserved — tap Redownload to restart.")
                }

                val reqBuilder = Request.Builder().url(url).get()
                headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
                reqBuilder.header("Accept-Encoding", "identity")
                if (existingBytes > 0L && acceptRanges) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                    if (useIfRange) {
                        reqBuilder.header("If-Range", ifRangeValue)
                    }
                }

                var retryWithoutIfRangeNow = false
                val call = httpClient.newCall(reqBuilder.build())
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { call.cancel() }
                }
                try {
                    call.execute().use { resp ->
                        if (resp.code == 416 && existingBytes > 0L) {
                            val cr = DownloadHelpers.parseContentRangeDetails(resp.header("Content-Range"))
                            val confirmedComplete = (cr.total != null && cr.total == existingBytes) ||
                                (cr.total == null && knownTotal > 0L && existingBytes == knownTotal)
                            if (confirmedComplete) {
                                downloadDao.updateProgress(downloadId, existingBytes, existingBytes, 0L, DownloadStatus.DOWNLOADING)
                                return@withContext
                            }
                            if (cr.total != null && cr.total != existingBytes) {
                                throw IllegalStateException("File size changed on server (HTTP 416: remote=${cr.total}, local=$existingBytes). Existing data preserved.")
                            }
                            throw IllegalStateException("Server rejected resume offset (HTTP 416 at $existingBytes bytes). Existing data preserved.")
                        }
                        if (resp.code == 401 || resp.code == 403 || resp.code == 410) {
                            throw IllegalStateException("Link expired (HTTP ${resp.code}). Tap Refresh link to resume.")
                        }
                        if (resp.code == 404) {
                            throw IllegalStateException("File not found (HTTP 404).")
                        }
                        if (resp.code == 429 || resp.code == 503) {
                            retryDelayMs = MediaMergeCoordinator.computeRetryBackoffMs(
                                attempt = attempt,
                                retryAfterMs = DownloadHelpers.parseRetryAfterMillis(resp.header("Retry-After")),
                                baseMs = 800L,
                                maxMs = 8_000L
                            )
                            throw IllegalStateException("Server busy (HTTP ${resp.code})")
                        }
                        if (!resp.isSuccessful && resp.code != 206) {
                            throw IllegalStateException("HTTP ${resp.code}")
                        }

                        if (existingBytes > 0L && resp.code == 200) {
                            val respEtag = resp.header("ETag").orEmpty()
                            if (DownloadHelpers.isStrongEtag(etag) && DownloadHelpers.isStrongEtag(respEtag) && etag.trim() != respEtag.trim()) {
                                throw IllegalStateException("File changed on server (ETag mismatch). Existing ${existingBytes / 1024} KB preserved — tap Redownload.")
                            }
                            if (useIfRange && !retriedWithoutIfRange) {
                                useIfRange = false
                                retriedWithoutIfRange = true
                                retryWithoutIfRangeNow = true
                                return@use
                            }
                            throw IllegalStateException("Server returned HTTP 200 instead of 206 on resume. Existing ${existingBytes / 1024} KB preserved — tap Redownload to restart.")
                        }

                        val contentRange = if (resp.code == 206) {
                            DownloadHelpers.parseContentRangeDetails(resp.header("Content-Range"))
                        } else {
                            DownloadHelpers.ContentRangeHeader(null, null, null)
                        }
                        if (resp.code == 206 && existingBytes > 0L) {
                            if (contentRange.start == null || contentRange.start != existingBytes) {
                                throw IllegalStateException("Unexpected Content-Range ${resp.header("Content-Range")} (expected start $existingBytes). Existing data preserved.")
                            }
                            if (contentRange.end != null && contentRange.end < contentRange.start) {
                                throw IllegalStateException("Inverted Content-Range ${resp.header("Content-Range")}. Existing data preserved.")
                            }
                            if (knownTotal > 0L && contentRange.total != null && contentRange.total != knownTotal) {
                                throw IllegalStateException("File size changed on server (Content-Range total ${contentRange.total} != $knownTotal). Existing data preserved.")
                            }
                        }

                        val isResumingAppend = (resp.code == 206 && existingBytes > 0L)
                        var downloaded = if (isResumingAppend) existingBytes else 0L
                        val bodyLen = resp.body?.contentLength()?.takeIf { it > 0L } ?: -1L
                        val total = when {
                            contentRange.total != null && contentRange.total > 0L -> contentRange.total
                            isResumingAppend && bodyLen > 0L -> existingBytes + bodyLen
                            bodyLen > 0L -> bodyLen
                            else -> knownTotal
                        }
                        val respContentType = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                        val expectHtml = DownloadHelpers.isHtmlExpectedFileName(url.substringBefore('?'))
                        if (!expectHtml && (respContentType == "text/html" || respContentType == "application/xhtml+xml")) {
                            throw IllegalStateException("Server returned an HTML error/login page instead of the file (HTTP ${resp.code}).")
                        }
                        val input = resp.body?.byteStream() ?: throw IllegalStateException("Empty stream")
                        var lastTick = System.currentTimeMillis()
                        var lastGuardCheck = System.currentTimeMillis()
                        var window = 0L
                        var throttleWindowStart = System.currentTimeMillis()
                        var throttleBytes = 0L
                        var checkedOffsetZeroHtml = isResumingAppend || expectHtml
                        var speedLimit = DownloadHelpers.effectiveSpeedLimitBytes(
                            settingsRepository.getCurrent().speedLimitBytesPerSec,
                            downloadDao.getPerItemSpeedLimit(downloadId) ?: 0L
                        )

                        val recordNetworkBytes = progressTracker?.acquireByteRecorder(downloadId)

                        BufferedOutputStream(
                            FileOutputStream(partFile, isResumingAppend),
                            256 * 1024
                        ).use { out ->
                            try {
                                input.use { stream ->
                                    while (true) {
                                        coroutineContext.ensureActive()
                                        val read = stream.read(buf)
                                        if (read == -1) break
                                        if (!checkedOffsetZeroHtml) {
                                            checkedOffsetZeroHtml = true
                                            if (DownloadHelpers.isLikelyHtmlResponse(buf, read)) {
                                                throw IllegalStateException("Server returned an HTML page instead of the requested file.")
                                            }
                                        }
                                        out.write(buf, 0, read)
                                        downloaded += read
                                        window += read
                                        recordNetworkBytes?.invoke(read.toLong())

                                        if (speedLimit > 0L) {
                                            throttleBytes += read
                                            val elapsed = System.currentTimeMillis() - throttleWindowStart
                                            val expectedMs = (throttleBytes * 1000L) / speedLimit
                                            if (expectedMs > elapsed) {
                                                delay((expectedMs - elapsed).coerceAtMost(500L))
                                            }
                                            if (elapsed > 1000L) {
                                                throttleWindowStart = System.currentTimeMillis()
                                                throttleBytes = 0L
                                            }
                                        }

                                        val now = System.currentTimeMillis()
                                        if (now - lastTick >= 750L) {
                                            val speed = (window * 1000L) / (now - lastTick).coerceAtLeast(1L)
                                            window = 0L
                                            lastTick = now
                                            progressTracker?.updateNetworkProgress(
                                                downloadId = downloadId,
                                                downloadedBytes = downloaded,
                                                totalBytes = total
                                            )
                                            downloadDao.updateProgress(
                                                id = downloadId,
                                                downloadedBytes = downloaded,
                                                totalBytes = total,
                                                speed = speed,
                                                status = DownloadStatus.DOWNLOADING
                                            )
                                        }
                                        if (now - lastGuardCheck > 2500L) {
                                            lastGuardCheck = now
                                            val liveSettings = settingsRepository.getCurrent()
                                            val itemCap = downloadDao.getPerItemSpeedLimit(downloadId) ?: 0L
                                            speedLimit = DownloadHelpers.effectiveSpeedLimitBytes(
                                                liveSettings.speedLimitBytesPerSec,
                                                itemCap
                                            )
                                            DownloadNetworkProber.checkEnvironmentGuards(context, liveSettings, wifiOnly)?.let { reason ->
                                                throw PauseForGuardException(reason)
                                            }
                                        }
                                    }
                                }
                            } finally {
                                runCatching { out.flush() }
                            }
                        }
                        downloadDao.updateProgress(
                            downloadId,
                            downloaded,
                            if (total > 0) total else downloaded,
                            0L,
                            DownloadStatus.DOWNLOADING
                        )
                        if (total > 0L && downloaded < total && attempt < maxAttempts) {
                            continue
                        }
                    }
                } finally {
                    cancelHandle?.dispose()
                }
                if (retryWithoutIfRangeNow) {
                    continue
                }
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                coroutineContext.ensureActive()
                val msg = t.message.orEmpty()
                val fatal = msg.contains("Link expired") ||
                    msg.contains("File not found") ||
                    msg.contains("File changed on server") ||
                    msg.contains("File size changed on server") ||
                    msg.contains("HTTP 200 instead of 206") ||
                    msg.contains("Server does not support resume") ||
                    msg.contains("Unexpected Content-Range") ||
                    msg.contains("Inverted Content-Range") ||
                    msg.contains("HTTP 416") ||
                    msg.contains("Server returned an HTML") ||
                    msg.contains("ENOSPC", ignoreCase = true) ||
                    msg.contains("No space left", ignoreCase = true) ||
                    msg.contains("Not enough storage", ignoreCase = true)
                if (fatal || (retryDelayMs == null && !DownloadNetworkProber.isAnyNetworkConnected(context)) || attempt >= maxAttempts) throw t
                delay(retryDelayMs ?: MediaMergeCoordinator.computeRetryBackoffMs(attempt = attempt, baseMs = 600L, maxMs = 4_000L))
            }
        }
    }
}
