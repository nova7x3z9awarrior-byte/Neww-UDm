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
import com.example.network.HttpCompatibility
import com.example.network.HttpCompatibility.HttpAccessCategory
import com.maglev.engine.httpdl.MaglevRules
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
        val existingManifest = DownloadPartStore.loadManifestWithChecksums(partsDir, downloadId, totalBytes)
        val chunkChecksums = ConcurrentHashMap<Int, String>().apply {
            existingManifest?.checksums?.let { putAll(it) }
        }
        val existingChunks = downloadDao.getChunks(downloadId)
        val hasValidPartition = DownloadPartStore.isValidPartition(existingChunks, totalBytes)
        val chunks = if (hasValidPartition) {
            DownloadPartStore.reconcileChunksWithDisk(partsDir, existingChunks, chunkChecksums)
        } else {
            val recoveredManifest = existingManifest
            if (recoveredManifest != null) {
                Log.w("DownloadEngine", "Recovered multi-part metadata from parts.json for $downloadId")
                val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, recoveredManifest.chunks, chunkChecksums)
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
                chunkChecksums.clear()
                partsDir.mkdirs()
                DownloadPartStore.createInitialChunks(downloadId, totalBytes, partsCount)
            }
        }
        // Clear checksums for any chunk that is no longer completed after disk reconciliation
        chunks.filter { !it.completed }.forEach { chunkChecksums.remove(it.chunkIndex) }
        downloadDao.upsertChunks(chunks)
        DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, chunks, chunkChecksums)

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
        val activeCalls = ConcurrentHashMap.newKeySet<okhttp3.Call>()
        val lastByteAtMs = AtomicLong(System.currentTimeMillis())
        val stallWindowStartMs = AtomicLong(System.currentTimeMillis())
        val stallWindowBytes = AtomicLong(0L)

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
            var smoothBps = 0.0
            while (true) {
                delay(750L)
                val now = System.currentTimeMillis()
                val elapsed = (now - lastTick).coerceAtLeast(1L)
                val delta = windowBytes.getAndSet(0L)
                val instantBps = (delta * 1000L) / elapsed
                smoothBps = if (smoothBps <= 0.0) instantBps.toDouble() else (smoothBps * 0.65 + instantBps * 0.35)
                if (delta > 0L) {
                    lastByteAtMs.set(now)
                    stallWindowBytes.addAndGet(delta)
                }
                val sinceLastByteMs = (now - lastByteAtMs.get()).coerceAtLeast(0L)
                val windowElapsedMs = (now - stallWindowStartMs.get()).coerceAtLeast(0L)
                val speed = MaglevRules.shownSpeed(smoothBps, sinceLastByteMs)
                val isWaitingForServer = MaglevRules.waitingForServer(sinceLastByteMs)
                if (activeWorkers.get() > 0 &&
                    MaglevRules.checkStall(
                        sinceLastByteMs = sinceLastByteMs,
                        windowElapsedMs = windowElapsedMs,
                        windowBytes = stallWindowBytes.get(),
                        floorBps = MaglevRules.stallFloor(speedLimit.get())
                    ) == MaglevRules.StallCheck.STALLED
                ) {
                    Log.w("DownloadEngine", "MaglevRules detected stalled multipart transfer for $downloadId; cancelling active calls to retry")
                    stallWindowStartMs.set(now)
                    stallWindowBytes.set(0L)
                    lastByteAtMs.set(now)
                    activeCalls.forEach { runCatching { it.cancel() } }
                } else if (windowElapsedMs >= MaglevRules.STALL_WINDOW_MS) {
                    stallWindowStartMs.set(now)
                    stallWindowBytes.set(0L)
                }
                lastTick = now
                val currentBytes = totalDownloaded.get().coerceAtMost(totalBytes)
                progressTracker?.updateNetworkProgress(
                    downloadId = downloadId,
                    downloadedBytes = currentBytes,
                    totalBytes = totalBytes,
                    detailText = if (totalBytes > 0L) {
                        val done = completedSet.size
                        val totalP = chunkState.size
                        when {
                            isWaitingForServer -> "Waiting for server..."
                            done < totalP && currentBytes >= totalBytes - 1024L * 1024L ->
                                "Finishing part ${done + 1}/$totalP"
                            else -> "Part ${minOf(done + 1, totalP)}/$totalP"
                        }
                    } else if (isWaitingForServer) "Waiting for server..." else ""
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
                        DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, snap, chunkChecksums)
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
            val maxAllowedWorkers = AtomicInteger(workerCount)
            val deferredSequentialQueue = ArrayDeque<Pair<Int, Long>>()
            val sequentialRetriedSet = ConcurrentHashMap.newKeySet<Int>()

            suspend fun executeOneChunk(
                taskChunk: DownloadChunkEntity,
                endByteRef: AtomicLong,
                isSequentialDrain: Boolean
            ) {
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
                        totalPartsCount = chunkState.size,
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
                        httpClient = httpClient,
                        concurrencyCapProvider = { maxAllowedWorkers.get() },
                        onConcurrencyPressure = {
                            if (maxAllowedWorkers.get() > 1) {
                                maxAllowedWorkers.set(1)
                            }
                        },
                        activeCalls = activeCalls
                    )
                    val finalEnd = endByteRef.get()
                    val finalCursor = cursorRef.get()
                    val expectedFinalLen = (finalEnd - taskChunk.startByte + 1L).coerceAtLeast(0L)
                    val actualFinalLen = if (partFile.exists() && partFile.isFile) partFile.length() else -1L
                    if (finalCursor > finalEnd && actualFinalLen == expectedFinalLen) {
                        val completedSha = DownloadPartStore.computeFileSha256(partFile)
                        completedSet.add(taskChunk.chunkIndex)
                        if (completedSha.isNotEmpty()) {
                            chunkChecksums[taskChunk.chunkIndex] = completedSha
                        }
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
                                DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, fullSnapshot, chunkChecksums)
                            }
                        }
                    }
                } catch (he: DownloadHttpException) {
                    val deferrable = !isSequentialDrain &&
                        he.httpCode == 403 &&
                        workerCount > 1 &&
                        !sequentialRetriedSet.contains(taskChunk.chunkIndex) &&
                        (he.accessCategory == HttpAccessCategory.CONCURRENT_LIMIT ||
                            he.accessCategory == HttpAccessCategory.FORBIDDEN_GENERIC)
                    if (deferrable) {
                        sequentialRetriedSet.add(taskChunk.chunkIndex)
                        maxAllowedWorkers.set(1)
                        val backoffMs = (he.retryAfterMs ?: 600L).coerceIn(250L, 4_000L)
                        splitMutex.withLock {
                            deferredSequentialQueue.addLast(taskChunk.chunkIndex to backoffMs)
                        }
                        HttpCompatibility.logSafePartEvent(
                            url = url,
                            partIndex = taskChunk.chunkIndex,
                            totalParts = chunkState.size,
                            requestedRange = "${cursorRef.get()}-${endByteRef.get()}",
                            status = he.httpCode,
                            concurrencyCap = 1,
                            multipartMode = true,
                            note = "deferred_for_sequential_retry delayMs=$backoffMs category=${he.accessCategory}"
                        )
                    } else {
                        val doneParts = completedSet.size
                        val totalPartsNow = chunkState.size
                        val savedKb = totalDownloaded.get().coerceAtLeast(0L) / 1024L
                        val partLabel = (he.partIndex ?: taskChunk.chunkIndex) + 1
                        throw DownloadHttpException(
                            httpCode = he.httpCode,
                            partIndex = he.partIndex ?: taskChunk.chunkIndex,
                            message = "Part $partLabel/$totalPartsNow failed (${he.message.orEmpty().trim()}) " +
                                "[$doneParts/$totalPartsNow parts complete, $savedKb KB preserved]",
                            cause = he,
                            accessCategory = he.accessCategory,
                            retryAfterMs = he.retryAfterMs
                        )
                    }
                } finally {
                    activeWorkers.decrementAndGet()
                }
            }

            if (pendingQueue.isNotEmpty()) {
                coroutineScope {
                    val workers = (0 until workerCount).map {
                        async {
                            while (true) {
                                coroutineContext.ensureActive()
                                if (workerCount > 1 && maxAllowedWorkers.get() <= 1) {
                                    // Step down cleanly so sibling workers finish and sequential drain takes over.
                                    break
                                }
                                val nextTask = splitMutex.withLock {
                                    if (workerCount > 1 && maxAllowedWorkers.get() <= 1) {
                                        return@withLock null
                                    }
                                    if (pendingQueue.isNotEmpty()) {
                                        val idx = pendingQueue.removeFirst()
                                        val c = chunkState[idx] ?: return@withLock null
                                        c to endByteMap[idx]!!
                                    } else {
                                        if (maxAllowedWorkers.get() <= 1) return@withLock null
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
                                        chunkChecksums.remove(updatedParent.chunkIndex)
                                        chunkChecksums.remove(stolen.chunkIndex)
                                        runCatching {
                                            withContext(NonCancellable) {
                                                downloadDao.upsertChunks(listOf(updatedParent, stolen))
                                                DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, fullSnapshot, chunkChecksums)
                                            }
                                        }.onFailure { err ->
                                            Log.w("DownloadEngine", "Failed to persist split chunks for $downloadId", err)
                                        }
                                        stolen to endByteMap[stolen.chunkIndex]!!
                                    }
                                } ?: break

                                executeOneChunk(nextTask.first, nextTask.second, isSequentialDrain = false)
                            }
                        }
                    }
                    workers.awaitAll()
                }
            }

            // Sequential drain phase: runs remaining pending or deferred chunks strictly one at a time
            // after concurrency step-down, preserving all healthy completed sibling parts.
            while (true) {
                coroutineContext.ensureActive()
                val nextSeq: Triple<DownloadChunkEntity, AtomicLong, Long>? = splitMutex.withLock {
                    when {
                        pendingQueue.isNotEmpty() -> {
                            val idx = pendingQueue.removeFirst()
                            val c = chunkState[idx] ?: return@withLock null
                            Triple(c, endByteMap[idx]!!, 0L)
                        }
                        deferredSequentialQueue.isNotEmpty() -> {
                            val (idx, delayMs) = deferredSequentialQueue.removeFirst()
                            val c = chunkState[idx] ?: return@withLock null
                            Triple(c, endByteMap[idx]!!, delayMs)
                        }
                        else -> null
                    }
                }
                if (nextSeq == null) break
                val (seqChunk, seqEndRef, seqDelayMs) = nextSeq
                if (completedSet.contains(seqChunk.chunkIndex)) continue
                if (seqDelayMs > 0L) {
                    delay(seqDelayMs)
                }
                executeOneChunk(seqChunk, seqEndRef, isSequentialDrain = true)
            }
        } finally {
            progressJob.cancel()
            runCatching {
                withContext(NonCancellable) {
                    val snap = snapshotChunksForDb()
                    downloadDao.upsertChunks(snap)
                    DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, snap, chunkChecksums)
                }
            }.onFailure { err ->
                Log.w("DownloadEngine", "Final chunk flush failed for $downloadId", err)
            }
        }

        coroutineContext.ensureActive()
        val finalChunks = DownloadPartStore.reconcileChunksWithDisk(
            partsDir = partsDir,
            chunks = snapshotChunksForDb(),
            checksums = chunkChecksums,
            verifyChecksums = false
        )
        finalChunks.filter { !it.completed }.forEach { chunkChecksums.remove(it.chunkIndex) }
        downloadDao.upsertChunks(finalChunks)
        DownloadPartStore.saveManifest(partsDir, downloadId, totalBytes, finalChunks, chunkChecksums)

        // R2/R3: Thoroughly verify every part ONCE (incl. checksums) BEFORE transitioning UI/DB to ASSEMBLING (MUXING).
        val inspection = DownloadPartStore.inspectPartsForAssembly(
            partsDir = partsDir,
            chunks = finalChunks,
            totalBytes = totalBytes,
            checksums = chunkChecksums,
            verifyChecksums = true
        )
        if (!inspection.isReady) {
            val savedKb = DownloadPartStore.totalBytesOnDisk(partsDir, finalChunks) / 1024L
            throw DownloadAssemblyException(
                message = "Cannot assemble yet: ${inspection.summarize()} " +
                    "(${inspection.validParts}/${inspection.totalParts} parts ready, $savedKb KB preserved). Tap Resume to recover only missing data.",
                missingOrInvalidParts = inspection.affectedPartIndexes
            )
        }

        val job = coroutineContext[Job]
        progressTracker?.timerStore?.startOrResumeAssembly(downloadId)
        var currentStage = TransferStage.ASSEMBLING
        var currentDetail = "Assembling parts"
        var lastWrittenBytes = 0L
        progressTracker?.updateFinalizationProgress(
            downloadId = downloadId,
            stage = TransferStage.ASSEMBLING,
            processedBytes = 0L,
            totalBytes = totalBytes,
            percent = 0,
            detailText = currentDetail
        )
        downloadDao.updateStatus(downloadId, DownloadStatus.MUXING, "Assembling parts")
        val assemblyResult = DownloadPartStore.assemblePartsDetailed(
            partsDir = partsDir,
            chunks = finalChunks,
            totalBytes = totalBytes,
            destinationFile = assembledFile,
            checksums = chunkChecksums,
            skipPreValidationChecksums = true,
            allowSinglePartMove = true,
            onStage = { stage, detail ->
                currentStage = stage
                currentDetail = detail
                val pct = if (totalBytes > 0L) ((lastWrittenBytes * 100L) / totalBytes).toInt().coerceIn(0, 99) else null
                progressTracker?.updateFinalizationProgress(
                    downloadId = downloadId,
                    stage = stage,
                    processedBytes = lastWrittenBytes,
                    totalBytes = totalBytes,
                    percent = pct,
                    detailText = detail
                )
            },
            onProgress = { written, total ->
                lastWrittenBytes = written
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 99) else null
                progressTracker?.updateFinalizationProgress(
                    downloadId = downloadId,
                    stage = currentStage,
                    processedBytes = written,
                    totalBytes = total,
                    percent = pct,
                    detailText = currentDetail
                )
            },
            isCancelled = { job?.isActive == false }
        )
        coroutineContext.ensureActive()
        Log.i(
            "DownloadEngine",
            "Assembly finished for $downloadId ok=${assemblyResult.success} type=${assemblyResult.errorType} " +
                "directMove=${assemblyResult.usedDirectSinglePartMove} " +
                "validateMs=${assemblyResult.timings.validateMs} mergeMs=${assemblyResult.timings.mergeMs} " +
                "flushMs=${assemblyResult.timings.flushSyncMs} checksumMs=${assemblyResult.timings.checksumMs} " +
                "replaceMs=${assemblyResult.timings.replaceMs} totalMs=${assemblyResult.timings.totalMs}"
        )
        if (!assemblyResult.success) {
            progressTracker?.clearItem(downloadId)
            val partLabel = DownloadPartStore.formatPartCountLabel(inspection.validParts, inspection.totalParts)
            val errCode = assemblyResult.errorType?.name ?: "IO_ERROR"
            throw DownloadAssemblyException(
                message = "Assembly failed [$errCode]: ${assemblyResult.errorMessage} " +
                    "($partLabel preserved — tap Resume to retry assembly.)",
                missingOrInvalidParts = assemblyResult.affectedPartIndexes.ifEmpty { inspection.affectedPartIndexes }
            )
        }
    }

    private suspend fun downloadChunkWithRetry(
        downloadId: String,
        url: String,
        headers: Map<String, String>,
        etag: String,
        lastModified: String,
        expectedTotalBytes: Long,
        totalPartsCount: Int,
        chunk: DownloadChunkEntity,
        partFile: File,
        cursorRef: AtomicLong,
        endByteRef: AtomicLong,
        totalDownloaded: AtomicLong,
        windowBytes: AtomicLong,
        bufferBytes: Int,
        speedCapProvider: () -> Long,
        autoRetry: Boolean,
        httpClient: OkHttpClient,
        concurrencyCapProvider: () -> Int = { 1 },
        onConcurrencyPressure: () -> Unit = {},
        activeCalls: MutableSet<okhttp3.Call>? = null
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
        var stripOriginRetry = false
        val buf = ByteArray(bufferBytes)

        val onDiskStart = if (partFile.exists()) partFile.length().coerceAtLeast(0L) else 0L
        val expectedInitialEnd = endByteRef.get()
        val expectedInitialLen = (expectedInitialEnd - chunk.startByte + 1L).coerceAtLeast(0L)
        val clampedDiskLen = if (onDiskStart > expectedInitialLen) {
            val truncatedOk = runCatching {
                RandomAccessFile(partFile, "rw").use { it.setLength(expectedInitialLen) }
            }.isSuccess
            val afterLen = if (partFile.exists()) partFile.length().coerceAtLeast(0L) else -1L
            if (truncatedOk && afterLen == expectedInitialLen) {
                expectedInitialLen
            } else {
                // Truncation failed — discard corrupt over-length file and restart chunk cleanly
                runCatching { partFile.delete() }
                0L
            }
        } else {
            onDiskStart
        }
        cursorRef.set(chunk.startByte + clampedDiskLen)

        while (true) {
            val currentEnd = endByteRef.get()
            var cursor = cursorRef.get()
            if (cursor > currentEnd) break

            attempt++
            var retryDelayMs: Long? = null
            try {
                val baseLiveHeaders = HttpCompatibility.mergeLiveCookiesForUrl(url, headers)
                val liveHeaders = if (stripOriginRetry) {
                    baseLiveHeaders.filterKeys { !it.equals("Origin", ignoreCase = true) }
                } else {
                    baseLiveHeaders
                }
                val reqRange = "bytes=$cursor-$currentEnd"
                val hadCookieNow = liveHeaders.keys.any { it.equals("Cookie", true) && !liveHeaders[it].isNullOrBlank() }
                val hadRefererNow = liveHeaders.keys.any { it.equals("Referer", true) && !liveHeaders[it].isNullOrBlank() }
                val hadOriginNow = liveHeaders.keys.any { it.equals("Origin", true) && !liveHeaders[it].isNullOrBlank() }
                val hadAuthNow = liveHeaders.keys.any { it.equals("Authorization", true) && !liveHeaders[it].isNullOrBlank() }
                val reqBuilder = Request.Builder().url(url)
                liveHeaders.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
                reqBuilder.header("Accept-Encoding", "identity")
                reqBuilder.header("Range", reqRange)
                if (useIfRange) {
                    reqBuilder.header("If-Range", ifRangeValue)
                }

                var retryWithoutIfRangeNow = false
                val call = httpClient.newCall(reqBuilder.build())
                activeCalls?.add(call)
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { call.cancel() }
                }
                try {
                    call.execute().use { resp ->
                        val redirectHops = HttpCompatibility.countRedirectHops(resp)
                        val respContentRange = resp.header("Content-Range")
                        val respContentLength = resp.header("Content-Length")
                        if (resp.code != 206) {
                            HttpCompatibility.logSafePartEvent(
                                url = url,
                                partIndex = chunk.chunkIndex,
                                totalParts = totalPartsCount,
                                requestedRange = reqRange,
                                status = resp.code,
                                contentRange = respContentRange,
                                contentLength = respContentLength,
                                redirects = redirectHops,
                                attempt = attempt,
                                concurrencyCap = concurrencyCapProvider(),
                                multipartMode = true,
                                hasCookie = hadCookieNow,
                                hasReferer = hadRefererNow,
                                hasOrigin = hadOriginNow,
                                hasAuth = hadAuthNow,
                                hasIfRange = useIfRange
                            )
                        }
                        if (resp.code == 416) {
                            val cr = DownloadHelpers.parseContentRangeDetails(respContentRange)
                            val savedPartBytes = (cursor - chunk.startByte).coerceAtLeast(0L)
                            if (cr.total != null && (cr.total <= cursor || cursor > endByteRef.get())) {
                                if (expectedTotalBytes > 0L && cr.total != expectedTotalBytes) {
                                    throw DownloadHttpException(
                                        httpCode = 416,
                                        partIndex = chunk.chunkIndex,
                                        message = "File size changed on server (HTTP 416). Existing ${savedPartBytes / 1024L} KB preserved."
                                    )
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
                            throw DownloadHttpException(
                                httpCode = 416,
                                partIndex = chunk.chunkIndex,
                                message = "Range not satisfiable (HTTP 416). Existing ${savedPartBytes / 1024L} KB preserved."
                            )
                        }
                        if (resp.code == 401 || resp.code == 403 || resp.code == 410) {
                            val respMap = buildMap {
                                for (i in 0 until resp.headers.size) put(resp.headers.name(i), resp.headers.value(i))
                            }
                            val snippet = HttpCompatibility.readBoundedErrorSnippet(resp.body)
                            val savedPartBytes = (cursor - chunk.startByte).coerceAtLeast(0L)
                            val diag = HttpCompatibility.classifyHttpForbidden(
                                httpCode = resp.code,
                                requestUrl = url,
                                hadRange = true,
                                hadCookie = hadCookieNow,
                                hadReferer = hadRefererNow,
                                hadOrigin = hadOriginNow,
                                responseHeaders = respMap,
                                bodySnippet = snippet,
                                preservedBytes = savedPartBytes
                            )
                            if (resp.code == 403 &&
                                hadOriginNow &&
                                !stripOriginRetry &&
                                !HttpCompatibility.hasExpiredTimestampInUrl(url) &&
                                diag.category != HttpAccessCategory.EXPIRED_SIGNED_URL &&
                                diag.category != HttpAccessCategory.INVALID_SIGNATURE &&
                                diag.category != HttpAccessCategory.WAF_OR_BOT_CHALLENGE &&
                                diag.category != HttpAccessCategory.GEO_OR_ACCESS_RESTRICTED &&
                                diag.category != HttpAccessCategory.CONCURRENT_LIMIT &&
                                diag.category != HttpAccessCategory.RANGE_NOT_ALLOWED
                            ) {
                                stripOriginRetry = true
                                retryWithoutIfRangeNow = true
                                HttpCompatibility.logSafePartEvent(
                                    url = url,
                                    partIndex = chunk.chunkIndex,
                                    totalParts = totalPartsCount,
                                    requestedRange = reqRange,
                                    status = resp.code,
                                    redirects = redirectHops,
                                    attempt = attempt,
                                    concurrencyCap = concurrencyCapProvider(),
                                    hasOrigin = true,
                                    note = "retrying_without_origin"
                                )
                                return@use
                            }
                            if (resp.code == 403 &&
                                diag.category == HttpAccessCategory.RANGE_NOT_ALLOWED &&
                                savedPartBytes == 0L
                            ) {
                                throw RangeNotSupportedException()
                            }
                            val retryAfterMs = DownloadHelpers.parseRetryAfterMillis(resp.header("Retry-After"))
                            throw DownloadHttpException(
                                httpCode = resp.code,
                                partIndex = chunk.chunkIndex,
                                message = diag.userMessage,
                                accessCategory = diag.category,
                                retryAfterMs = retryAfterMs
                            )
                        }
                        if (resp.code == 404) {
                            throw IllegalStateException("File not found (HTTP 404).")
                        }
                        if (resp.code == 429 || resp.code == 503) {
                            if (attempt >= 2) {
                                onConcurrencyPressure()
                            }
                            retryDelayMs = MaglevRules.backoffDelayMs(
                                attempt = (attempt - 1).coerceAtLeast(0),
                                retryAfterMs = DownloadHelpers.parseRetryAfterMillis(resp.header("Retry-After")),
                                jitter = Math.random()
                            )
                            throw IllegalStateException("Server busy (HTTP ${resp.code})")
                        }
                        if (resp.code == 200) {
                            validateResumeValidators(
                                expectedEtag = etag,
                                expectedLastModified = lastModified,
                                responseEtag = resp.header("ETag").orEmpty(),
                                responseLastModified = resp.header("Last-Modified").orEmpty()
                            )?.let { mismatch -> throw IllegalStateException(mismatch) }
                            if (useIfRange && !retriedWithoutIfRange) {
                                useIfRange = false
                                retriedWithoutIfRange = true
                                retryWithoutIfRangeNow = true
                                return@use
                            }
                            throw RangeNotSupportedException()
                        }
                        if (resp.code == 206) {
                            // R8: enforce ETag / Last-Modified even when servers ignore If-Range on HTTP 206
                            validateResumeValidators(
                                expectedEtag = etag,
                                expectedLastModified = lastModified,
                                responseEtag = resp.header("ETag").orEmpty(),
                                responseLastModified = resp.header("Last-Modified").orEmpty()
                            )?.let { mismatch ->
                                HttpCompatibility.logSafePartEvent(
                                    url = url,
                                    partIndex = chunk.chunkIndex,
                                    totalParts = totalPartsCount,
                                    requestedRange = reqRange,
                                    status = 206,
                                    contentRange = respContentRange,
                                    contentLength = respContentLength,
                                    redirects = redirectHops,
                                    attempt = attempt,
                                    concurrencyCap = concurrencyCapProvider(),
                                    resourceValid = false,
                                    note = "validator_mismatch"
                                )
                                throw IllegalStateException(mismatch)
                            }
                            // R9: strict Content-Range bounds & declared Content-Length consistency check
                            val bodyContentLen = resp.body?.contentLength() ?: -1L
                            validatePartialContentRange(
                                rawHeader = respContentRange,
                                expectedStart = cursor,
                                maxAllowedEnd = currentEnd,
                                expectedTotalBytes = expectedTotalBytes,
                                bodyContentLength = bodyContentLen
                            )?.let { err ->
                                HttpCompatibility.logSafePartEvent(
                                    url = url,
                                    partIndex = chunk.chunkIndex,
                                    totalParts = totalPartsCount,
                                    requestedRange = reqRange,
                                    status = 206,
                                    contentRange = respContentRange,
                                    contentLength = respContentLength,
                                    redirects = redirectHops,
                                    attempt = attempt,
                                    concurrencyCap = concurrencyCapProvider(),
                                    resourceValid = false,
                                    note = "invalid_content_range"
                                )
                                throw IllegalStateException(err)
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
                    activeCalls?.remove(call)
                    cancelHandle?.dispose()
                }

                val targetLen = (endByteRef.get() - chunk.startByte + 1L).coerceAtLeast(0L)
                if (partFile.exists() && partFile.length() > targetLen) {
                    val truncatedOk = runCatching {
                        RandomAccessFile(partFile, "rw").use { it.setLength(targetLen) }
                    }.isSuccess
                    val verifiedLen = if (partFile.exists()) partFile.length().coerceAtLeast(0L) else -1L
                    if (truncatedOk && verifiedLen == targetLen) {
                        cursorRef.set(chunk.startByte + targetLen)
                    } else {
                        runCatching { partFile.delete() }
                        cursorRef.set(chunk.startByte)
                    }
                }

                if (retryWithoutIfRangeNow) {
                    continue
                }
                if (cursorRef.get() > endByteRef.get()) {
                    break
                } else {
                    if (attempt >= maxAttempts) throw IllegalStateException("Stream ended early on part ${chunk.chunkIndex}")
                    delay(MaglevRules.backoffDelayMs(attempt = (attempt - 1).coerceAtLeast(0), retryAfterMs = null, jitter = Math.random()))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (rnse: RangeNotSupportedException) {
                throw rnse
            } catch (t: Throwable) {
                coroutineContext.ensureActive()
                val msg = t.message.orEmpty()
                val fatal = t is DownloadHttpException ||
                    t is DownloadAssemblyException ||
                    msg.contains("Link expired", ignoreCase = true) ||
                    msg.contains("Signed link expired", ignoreCase = true) ||
                    msg.contains("Access denied", ignoreCase = true) ||
                    msg.contains("Access restricted", ignoreCase = true) ||
                    msg.contains("Sign-in or session required", ignoreCase = true) ||
                    msg.contains("Missing or expired browser cookies", ignoreCase = true) ||
                    msg.contains("hotlink/Referer", ignoreCase = true) ||
                    msg.contains("anti-bot check", ignoreCase = true) ||
                    msg.contains("rejected URL signature", ignoreCase = true) ||
                    msg.contains("rejected byte-range request", ignoreCase = true) ||
                    msg.contains("HTTP 401", ignoreCase = true) ||
                    msg.contains("HTTP 403", ignoreCase = true) ||
                    msg.contains("HTTP 410", ignoreCase = true) ||
                    msg.contains("File not found") ||
                    msg.contains("File changed on server") ||
                    msg.contains("File size changed on server") ||
                    msg.contains("invalid Content-Range", ignoreCase = true) ||
                    msg.contains("Unexpected Content-Range", ignoreCase = true) ||
                    msg.contains("Content-Range exceeds", ignoreCase = true) ||
                    msg.contains("Content-Length mismatch", ignoreCase = true) ||
                    msg.contains("inverted Content-Range", ignoreCase = true) ||
                    msg.contains("Range not satisfiable") ||
                    msg.contains("Server returned an HTML") ||
                    msg.contains("ENOSPC", ignoreCase = true) ||
                    msg.contains("No space left", ignoreCase = true) ||
                    msg.contains("Not enough storage", ignoreCase = true)
                if (fatal || (retryDelayMs == null && !DownloadNetworkProber.isAnyNetworkConnected(context)) || attempt >= maxAttempts) throw t
                delay(retryDelayMs ?: MaglevRules.backoffDelayMs(attempt = (attempt - 1).coerceAtLeast(0), retryAfterMs = null, jitter = Math.random()))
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
        var stripOriginRetry = false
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

                val baseLiveHeaders = com.example.network.HttpCompatibility.mergeLiveCookiesForUrl(url, headers)
                val liveHeaders = if (stripOriginRetry) {
                    baseLiveHeaders.filterKeys { !it.equals("Origin", ignoreCase = true) }
                } else {
                    baseLiveHeaders
                }
                val reqBuilder = Request.Builder().url(url).get()
                liveHeaders.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
                val sendRange = existingBytes > 0L && acceptRanges
                if (sendRange) {
                    reqBuilder.header("Accept-Encoding", "identity")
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
                            val hadOriginNow = liveHeaders.keys.any { it.equals("Origin", true) && !liveHeaders[it].isNullOrBlank() }
                            if (resp.code == 403 && existingBytes == 0L && hadOriginNow && !stripOriginRetry &&
                                !com.example.network.HttpCompatibility.hasExpiredTimestampInUrl(url)
                            ) {
                                stripOriginRetry = true
                                retryWithoutIfRangeNow = true
                                return@use
                            }
                            val respMap = buildMap {
                                for (i in 0 until resp.headers.size) put(resp.headers.name(i), resp.headers.value(i))
                            }
                            val snippet = com.example.network.HttpCompatibility.readBoundedErrorSnippet(resp.body)
                            val diag = com.example.network.HttpCompatibility.classifyHttpForbidden(
                                httpCode = resp.code,
                                requestUrl = url,
                                hadRange = sendRange,
                                hadCookie = liveHeaders.keys.any { it.equals("Cookie", true) && !liveHeaders[it].isNullOrBlank() },
                                hadReferer = liveHeaders.keys.any { it.equals("Referer", true) && !liveHeaders[it].isNullOrBlank() },
                                hadOrigin = hadOriginNow,
                                responseHeaders = respMap,
                                bodySnippet = snippet,
                                preservedBytes = existingBytes
                            )
                            throw DownloadHttpException(
                                httpCode = resp.code,
                                partIndex = null,
                                message = diag.userMessage
                            )
                        }
                        if (resp.code == 404) {
                            throw IllegalStateException("File not found (HTTP 404).")
                        }
                        if (resp.code == 429 || resp.code == 503) {
                            retryDelayMs = MaglevRules.backoffDelayMs(
                                attempt = (attempt - 1).coerceAtLeast(0),
                                retryAfterMs = DownloadHelpers.parseRetryAfterMillis(resp.header("Retry-After")),
                                jitter = Math.random()
                            )
                            throw IllegalStateException("Server busy (HTTP ${resp.code})")
                        }
                        if (!resp.isSuccessful && resp.code != 206) {
                            throw IllegalStateException("HTTP ${resp.code}")
                        }

                        if (existingBytes > 0L && resp.code == 200) {
                            validateResumeValidators(
                                expectedEtag = etag,
                                expectedLastModified = lastModified,
                                responseEtag = resp.header("ETag").orEmpty(),
                                responseLastModified = resp.header("Last-Modified").orEmpty()
                            )?.let { mismatch -> throw IllegalStateException(mismatch) }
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
                            // R8: verify ETag / Last-Modified before appending to existing partial file
                            validateResumeValidators(
                                expectedEtag = etag,
                                expectedLastModified = lastModified,
                                responseEtag = resp.header("ETag").orEmpty(),
                                responseLastModified = resp.header("Last-Modified").orEmpty()
                            )?.let { mismatch -> throw IllegalStateException(mismatch) }
                            // R9: strict Content-Range + Content-Length check on single-stream resume
                            val bodyContentLen = resp.body?.contentLength() ?: -1L
                            validatePartialContentRange(
                                rawHeader = resp.header("Content-Range"),
                                expectedStart = existingBytes,
                                maxAllowedEnd = if (knownTotal > 0L) knownTotal - 1L else null,
                                expectedTotalBytes = knownTotal,
                                bodyContentLength = bodyContentLen
                            )?.let { err -> throw IllegalStateException(err) }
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
                        val singleLastByteAtMs = AtomicLong(System.currentTimeMillis())
                        val singleWindowStartMs = AtomicLong(System.currentTimeMillis())
                        val singleWindowBytes = AtomicLong(0L)
                        val singleBytesRef = AtomicLong(downloaded)
                        val singleLimitRef = AtomicLong(speedLimit)
                        val stallWatchJob = launch {
                            while (true) {
                                delay(2_000L)
                                val nowCheck = System.currentTimeMillis()
                                val sinceLast = (nowCheck - singleLastByteAtMs.get()).coerceAtLeast(0L)
                                val winElapsed = (nowCheck - singleWindowStartMs.get()).coerceAtLeast(0L)
                                if (MaglevRules.waitingForServer(sinceLast)) {
                                    progressTracker?.updateNetworkProgress(
                                        downloadId = downloadId,
                                        downloadedBytes = singleBytesRef.get(),
                                        totalBytes = total,
                                        detailText = "Waiting for server..."
                                    )
                                }
                                when (MaglevRules.checkStall(
                                    sinceLastByteMs = sinceLast,
                                    windowElapsedMs = winElapsed,
                                    windowBytes = singleWindowBytes.get(),
                                    floorBps = MaglevRules.stallFloor(singleLimitRef.get())
                                )) {
                                    MaglevRules.StallCheck.STALLED -> {
                                        Log.w("DownloadEngine", "MaglevRules detected stalled single-stream transfer for $downloadId; cancelling call to retry")
                                        runCatching { call.cancel() }
                                        break
                                    }
                                    MaglevRules.StallCheck.HEALTHY -> {
                                        singleWindowStartMs.set(nowCheck)
                                        singleWindowBytes.set(0L)
                                    }
                                    MaglevRules.StallCheck.FINE -> Unit
                                }
                            }
                        }

                        try {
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
                                            singleBytesRef.set(downloaded)
                                            singleLastByteAtMs.set(System.currentTimeMillis())
                                            singleWindowBytes.addAndGet(read.toLong())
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
                                                val rawSpeed = (window * 1000L) / (now - lastTick).coerceAtLeast(1L)
                                                val speed = MaglevRules.shownSpeed(rawSpeed.toDouble(), (now - singleLastByteAtMs.get()).coerceAtLeast(0L))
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
                                                singleLimitRef.set(speedLimit)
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
                        } finally {
                            stallWatchJob.cancel()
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
                val fatal = t is DownloadHttpException ||
                    t is DownloadAssemblyException ||
                    msg.contains("Link expired", ignoreCase = true) ||
                    msg.contains("Signed link expired", ignoreCase = true) ||
                    msg.contains("Access denied", ignoreCase = true) ||
                    msg.contains("Access restricted", ignoreCase = true) ||
                    msg.contains("Sign-in or session required", ignoreCase = true) ||
                    msg.contains("Missing or expired browser cookies", ignoreCase = true) ||
                    msg.contains("hotlink/Referer", ignoreCase = true) ||
                    msg.contains("anti-bot check", ignoreCase = true) ||
                    msg.contains("rejected URL signature", ignoreCase = true) ||
                    msg.contains("rejected byte-range request", ignoreCase = true) ||
                    msg.contains("HTTP 401", ignoreCase = true) ||
                    msg.contains("HTTP 403", ignoreCase = true) ||
                    msg.contains("HTTP 410", ignoreCase = true) ||
                    msg.contains("File not found") ||
                    msg.contains("File changed on server") ||
                    msg.contains("File size changed on server") ||
                    msg.contains("HTTP 200 instead of 206") ||
                    msg.contains("Server does not support resume") ||
                    msg.contains("Unexpected Content-Range") ||
                    msg.contains("Invalid Content-Range") ||
                    msg.contains("Content-Range exceeds") ||
                    msg.contains("Content-Length mismatch") ||
                    msg.contains("Inverted Content-Range") ||
                    msg.contains("HTTP 416") ||
                    msg.contains("Server returned an HTML") ||
                    msg.contains("ENOSPC", ignoreCase = true) ||
                    msg.contains("No space left", ignoreCase = true) ||
                    msg.contains("Not enough storage", ignoreCase = true)
                if (fatal || (retryDelayMs == null && !DownloadNetworkProber.isAnyNetworkConnected(context)) || attempt >= maxAttempts) throw t
                delay(retryDelayMs ?: MaglevRules.backoffDelayMs(attempt = (attempt - 1).coerceAtLeast(0), retryAfterMs = null, jitter = Math.random()))
            }
        }
    }

    companion object {
        /**
         * Validates ETag (strong) and Last-Modified (when neither side provides a strong ETag)
         * against saved resume validators. Returns an error message on mismatch, or null if safe.
         */
        fun validateResumeValidators(
            expectedEtag: String,
            expectedLastModified: String,
            responseEtag: String,
            responseLastModified: String
        ): String? {
            val expStrong = DownloadHelpers.isStrongEtag(expectedEtag)
            val respStrong = DownloadHelpers.isStrongEtag(responseEtag)
            if (expStrong && respStrong && expectedEtag.trim() != responseEtag.trim()) {
                return "File changed on server (ETag mismatch). Existing data preserved — tap Redownload to restart."
            }
            if ((!expStrong || !respStrong) &&
                expectedLastModified.isNotBlank() &&
                responseLastModified.isNotBlank() &&
                !expectedLastModified.trim().equals(responseLastModified.trim(), ignoreCase = true)
            ) {
                return "File changed on server (Last-Modified mismatch). Existing data preserved — tap Redownload to restart."
            }
            return null
        }

        /**
         * Validates HTTP 206 Content-Range completeness, bounds, expected total length, and
         * declared body Content-Length consistency. Returns an error message on invalid header,
         * or null if safe to write.
         */
        fun validatePartialContentRange(
            rawHeader: String?,
            expectedStart: Long,
            maxAllowedEnd: Long?,
            expectedTotalBytes: Long,
            bodyContentLength: Long
        ): String? {
            if (rawHeader.isNullOrBlank()) {
                return "Invalid Content-Range (missing header on HTTP 206). Existing data preserved."
            }
            val cr = DownloadHelpers.parseContentRangeDetails(rawHeader)
            if (cr.start == null || cr.end == null) {
                return "Invalid Content-Range $rawHeader (incomplete bounds). Existing data preserved."
            }
            if (cr.start != expectedStart) {
                return "Unexpected Content-Range $rawHeader (expected start $expectedStart). Existing data preserved."
            }
            if (cr.end < cr.start) {
                return "Inverted Content-Range $rawHeader. Existing data preserved."
            }
            if (expectedTotalBytes > 0L) {
                if (cr.total != null && cr.total != expectedTotalBytes) {
                    return "File size changed on server (Content-Range total ${cr.total} != $expectedTotalBytes). Existing data preserved."
                }
                if (cr.end >= expectedTotalBytes) {
                    return "Content-Range exceeds expected file size ($rawHeader, total=$expectedTotalBytes). Existing data preserved."
                }
            } else if (cr.total != null && cr.end >= cr.total) {
                return "Content-Range exceeds declared total ($rawHeader). Existing data preserved."
            }
            if (maxAllowedEnd != null && maxAllowedEnd >= expectedStart && cr.end > maxAllowedEnd) {
                return "Content-Range exceeds requested chunk end ($rawHeader > $maxAllowedEnd). Existing data preserved."
            }
            val declaredRangeLen = cr.end - cr.start + 1L
            if (bodyContentLength > 0L && bodyContentLength != declaredRangeLen) {
                return "Content-Length mismatch on HTTP 206 (body=$bodyContentLength != range=$declaredRangeLen). Existing data preserved."
            }
            return null
        }
    }
}
