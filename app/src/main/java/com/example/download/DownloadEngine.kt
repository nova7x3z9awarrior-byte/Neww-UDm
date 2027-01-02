package com.example.download

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.PostQueueAction
import com.example.data.preferences.SettingsRepository
import com.example.data.preferences.UdmSettings
import com.example.network.CloudflareDohDns
import com.maglev.engine.browser.DownloadCookies
import com.maglev.engine.browser.StreamLinkRefresh
import com.maglev.engine.storage.Admission
import com.maglev.engine.storage.StagingCleanup
import java.io.File
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

class DownloadEngine(
    private val context: Context,
    private val downloadDao: DownloadDao,
    private val settingsRepository: SettingsRepository,
    private val clientProvider: () -> OkHttpClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hlsMuxer = HlsMuxer(clientProvider).withLowMemory(com.maglev.engine.browser.WebViewSupport.lowMemory(context))
    private val dashMuxer = DashMuxer(clientProvider)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val cancellingIds = ConcurrentHashMap.newKeySet<String>()
    private val refreshingIds = ConcurrentHashMap.newKeySet<String>()
    private val autoRefreshedIds = ConcurrentHashMap.newKeySet<String>()
    private val downloadLocks = ConcurrentHashMap<String, Mutex>()
    private val autoPausedForNetwork = ConcurrentHashMap.newKeySet<String>()
    private val liveStopFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val activeLiveIds = ConcurrentHashMap.newKeySet<String>()
    private val queueMutex = Mutex()
    private val bulkOperationMutex = Mutex()
    private val schedulingSuspended = AtomicBoolean(false)
    private val hadActiveQueueCycle = AtomicBoolean(false)
    private val cycleCompletedCount = AtomicInteger(0)
    private val suppressPostQueueOnce = AtomicBoolean(false)
    private val _postQueueEvents = MutableSharedFlow<PostQueueEvent>(extraBufferCapacity = 4)
    val postQueueEvents: SharedFlow<PostQueueEvent> = _postQueueEvents.asSharedFlow()

    val timerStore = DownloadTimerStore(context)
    val progressTracker = DownloadProgressTracker(scope, timerStore = timerStore)
    val totalNetworkSpeedBps: StateFlow<Long> = progressTracker.totalNetworkSpeedBps
    val telemetryById: StateFlow<Map<String, DownloadLiveTelemetry>> = progressTracker.telemetryById
    val bulkQueueState: StateFlow<BulkQueueState> = progressTracker.bulkQueueState

    private val downloadDispatcher = Dispatcher().apply {
        maxRequests = 16
        maxRequestsPerHost = 8
    }
    private val proxyClientCache = object : LinkedHashMap<String, OkHttpClient>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OkHttpClient>?): Boolean = size > 4
    }

    @Volatile
    private var cachedDownloadClient: OkHttpClient? = null
    @Volatile
    private var cachedBaseClientRef: OkHttpClient? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var powerReceiver: BroadcastReceiver? = null
    private var scheduleWatcherJob: Job? = null

    private val activeDir: File
        get() = File(context.filesDir, "udm_active").apply { if (!exists()) mkdirs() }

    private val hiddenDownloadsDir: File
        get() = File(context.filesDir, "udm_hidden").apply { if (!exists()) mkdirs() }

    private val fallbackDownloadsDir: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "UDM")
            .apply { if (!exists()) mkdirs() }

    private val mediaStore = DownloadMediaStore(
        context = context,
        activeDirProvider = { activeDir },
        hiddenDownloadsDirProvider = { hiddenDownloadsDir },
        fallbackDownloadsDirProvider = { fallbackDownloadsDir }
    )

    private val fileManager = DownloadFileManager(
        context = context,
        downloadDao = downloadDao,
        mediaStore = mediaStore,
        activeDirProvider = { activeDir },
        fallbackDownloadsDirProvider = { fallbackDownloadsDir }
    )

    private val finalizer = DownloadFinalizer(
        context = context,
        downloadDao = downloadDao,
        settingsRepository = settingsRepository,
        mediaStore = mediaStore,
        progressTracker = progressTracker,
        activeDirProvider = { activeDir },
        onDownloadFinished = { finishedId ->
            autoRefreshedIds.remove(finishedId)
            downloadLocks.remove(finishedId)
            cycleCompletedCount.incrementAndGet()
        }
    )

    private val transferRunner = DownloadTransferRunner(
        context = context,
        activeDirProvider = { activeDir },
        downloadDao = downloadDao,
        settingsRepository = settingsRepository,
        isDashItem = ::isDashItem,
        progressTracker = progressTracker
    )

    val downloadsFlow: Flow<List<DownloadEntity>> = downloadDao.observeAll()

    fun observeChunks(downloadId: String): Flow<List<DownloadChunkEntity>> =
        downloadDao.observeChunks(downloadId)

    init {
        scope.launch {
            applyDispatcherLimits(settingsRepository.getCurrent())
            timerStore.freezeOpenSegmentsOnStartup()
            recoverInterruptedDownloads()
            ensureScheduleWatcherIfNeeded()
        }
        registerNetworkCallback()
        registerPowerReceiver()
    }

    private fun applyDispatcherLimits(settings: UdmSettings) {
        val globalMax = settings.maxHttpRequests.coerceIn(4, 32)
        val perHostMax = settings.maxHttpRequestsPerHost.coerceIn(2, globalMax)
        if (downloadDispatcher.maxRequests != globalMax) {
            downloadDispatcher.maxRequests = globalMax
        }
        if (downloadDispatcher.maxRequestsPerHost != perHostMax) {
            downloadDispatcher.maxRequestsPerHost = perHostMax
        }
    }

    private fun lockFor(id: String): Mutex = downloadLocks.getOrPut(id) { Mutex() }

    private suspend fun cancelAndJoinJob(id: String) {
        FfmpegMediaEngine.cancelSession(id)
        val job = activeJobs[id]
        if (job != null && job !== coroutineContext[Job]) {
            runCatching { job.cancelAndJoin() }
            activeJobs.remove(id, job)
        } else if (job == null) {
            activeJobs.remove(id)
        }
    }

    private fun registerNetworkCallback() {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    scope.launch {
                        delay(800L)
                        if (!DownloadNetworkProber.isAnyNetworkConnected(context)) {
                            pauseActiveForNetworkLoss()
                        }
                    }
                }

                override fun onAvailable(network: Network) {
                    scope.launch {
                        delay(900L)
                        if (DownloadNetworkProber.isAnyNetworkConnected(context)) {
                            resumeAutoPausedForNetwork()
                            resumeEligibleGuardPausedDownloads()
                        }
                    }
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    ) {
                        scope.launch {
                            delay(600L)
                            resumeEligibleGuardPausedDownloads()
                        }
                    }
                }
            }
            networkCallback = callback
            cm.registerNetworkCallback(req, callback)
        }
    }

    private fun registerPowerReceiver() {
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_POWER_CONNECTED) {
                        scope.launch {
                            delay(500L)
                            resumeEligibleGuardPausedDownloads()
                        }
                    }
                }
            }
            powerReceiver = receiver
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(Intent.ACTION_POWER_CONNECTED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    private fun ensureScheduleWatcherIfNeeded() {
        if (scheduleWatcherJob?.isActive == true) return
        scheduleWatcherJob = scope.launch {
            while (true) {
                val scheduledCount = runCatching { downloadDao.countScheduledPaused() }.getOrDefault(0)
                if (scheduledCount == 0) break
                val settings = settingsRepository.getCurrent()
                if (!settings.schedulingEnabled ||
                    DownloadNetworkProber.isWithinSchedule(settings.scheduleStartTime, settings.scheduleEndTime)
                ) {
                    resumeEligibleGuardPausedDownloads()
                    break
                }
                delay(30_000L)
            }
        }
    }

    private suspend fun resumeEligibleGuardPausedDownloads() {
        val settings = settingsRepository.getCurrent()
        val pausedList = runCatching { downloadDao.getPausedDownloads() }.getOrDefault(emptyList())
        var resumedAny = false
        for (item in pausedList) {
            val isGuardPause = item.errorMessage.startsWith("Waiting for ", ignoreCase = true) ||
                item.errorMessage.startsWith("Scheduled for", ignoreCase = true) ||
                item.errorMessage.startsWith("Paused: battery below", ignoreCase = true)
            if (!isGuardPause) continue
            if (DownloadNetworkProber.checkEnvironmentGuards(context, settings, item.wifiOnly) == null) {
                downloadDao.updateStatus(item.id, DownloadStatus.QUEUED, "")
                resumedAny = true
            }
        }
        if (resumedAny) {
            scheduleNextFromQueue()
        }
    }

    fun release() {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            networkCallback?.let { cm?.unregisterNetworkCallback(it) }
            networkCallback = null
        }
        runCatching {
            powerReceiver?.let { context.unregisterReceiver(it) }
            powerReceiver = null
        }
        scheduleWatcherJob?.cancel()
        scheduleWatcherJob = null
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        cancellingIds.clear()
        progressTracker.clearAll()
    }

    private suspend fun pauseActiveForNetworkLoss() = bulkOperationMutex.withLock {
        schedulingSuspended.set(true)
        progressTracker.setBulkState(schedulingSuspended = true)
        try {
            val runningIds = (activeJobs.keys + downloadDao.getActiveAndQueuedIds()).distinct()
            val jobsToJoin = mutableListOf<Pair<String, Job?>>()
            for (id in runningIds) {
                val item = downloadDao.getById(id) ?: continue
                if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED) {
                    autoPausedForNetwork.add(id)
                    cancellingIds.add(id)
                    downloadDao.updateStatus(id, DownloadStatus.PAUSED, "No internet — paused (will auto-resume)")
                    FfmpegMediaEngine.cancelSession(id)
                    val job = activeJobs[id]
                    if (job != null && job !== coroutineContext[Job]) {
                        job.cancel()
                    }
                    jobsToJoin.add(id to job)
                }
            }
            for ((id, job) in jobsToJoin) {
                if (job != null && job !== coroutineContext[Job]) {
                    runCatching { job.join() }
                    activeJobs.remove(id, job)
                }
                lockFor(id).withLock {
                    transferRunner.flushPersistedByteProgress(id)
                }
                progressTracker.clearItem(id)
                cancellingIds.remove(id)
            }
        } finally {
            schedulingSuspended.set(false)
            progressTracker.setBulkState(schedulingSuspended = false)
            syncForegroundService()
        }
    }

    private suspend fun resumeAutoPausedForNetwork() {
        if (autoPausedForNetwork.isEmpty()) return
        val ids = autoPausedForNetwork.toList()
        autoPausedForNetwork.clear()
        var resumedAny = false
        for (id in ids) {
            val item = downloadDao.getById(id) ?: continue
            if (item.status == DownloadStatus.PAUSED &&
                item.errorMessage.contains("No internet", ignoreCase = true)
            ) {
                downloadDao.updateStatus(id, DownloadStatus.QUEUED, "")
                resumedAny = true
            }
        }
        if (resumedAny) {
            scheduleNextFromQueue()
        }
    }

    private suspend fun recoverInterruptedDownloads() {
        val all = runCatching { downloadDao.getAllOnce() }.getOrDefault(emptyList())
        val knownIds = all.mapTo(HashSet(all.size)) { it.id }

        activeDir.listFiles()?.forEach { f ->
            when {
                f.isFile && (f.name.endsWith(".assembling") || f.name.endsWith(".prefix") || f.name.endsWith(".muxtmp")) -> {
                    runCatching { f.delete() }
                }
                f.isFile && (f.name.endsWith("_muxed.mp4") || f.name.contains("_dash_muxed.")) -> {
                    val ownerId = f.name.substringBefore("_muxed.").substringBefore("_dash_muxed.")
                    if (ownerId !in knownIds) {
                        runCatching { f.delete() }
                    }
                }
                f.isDirectory && (f.name.startsWith("hls_") || f.name.startsWith("dash_")) -> {
                    f.listFiles()?.forEach { sub ->
                        if (sub.isFile && (sub.name.endsWith(".tmp") || sub.name.endsWith(".assembling") || sub.name.endsWith(".muxtmp"))) {
                            runCatching { sub.delete() }
                        }
                    }
                }
            }
        }
        val protectedIds = HashSet<String>(knownIds).apply { addAll(activeJobs.keys) }
        FfmpegMediaEngine.cleanupOrphanedTempFiles(activeDir, protectedIds)
        val partsRoot = File(activeDir, "parts")
        val orphanGraceMs = 60_000L
        val nowMs = System.currentTimeMillis()
        partsRoot.listFiles()?.forEach { dir ->
            if (dir.isDirectory) {
                if (dir.name !in activeJobs.keys) {
                    val relPaths = dir.listFiles()?.filter {
                        it.isFile && (it.name.endsWith(".assembling") || it.name.endsWith(".prefix") || it.name.endsWith(".muxtmp"))
                    }?.map { it.name }.orEmpty()
                    if (relPaths.isNotEmpty()) {
                        StagingCleanup.free(activeDir, dir, relPaths) { _, _ -> true }
                    }
                }
                val isStaleOrphan = (nowMs - dir.lastModified()) > orphanGraceMs
                if (isStaleOrphan &&
                    dir.name !in knownIds &&
                    dir.name !in activeJobs.keys &&
                    runCatching { downloadDao.getById(dir.name) }.getOrNull() == null
                ) {
                    val orphanRels = dir.walkBottomUp().filter { it.isFile }.map { it.relativeTo(dir).path }.toList()
                    if (orphanRels.isNotEmpty()) {
                        StagingCleanup.free(activeDir, dir, orphanRels) { _, _ -> true }
                    }
                }
            }
        }
        var hasQueued = false
        for (item in all) {
            when (item.status) {
                DownloadStatus.DOWNLOADING -> {
                    lockFor(item.id).withLock {
                        transferRunner.flushPersistedByteProgress(item.id)
                    }
                    progressTracker.clearItem(item.id)
                    downloadDao.updateStatus(item.id, DownloadStatus.PAUSED, "Interrupted — tap Resume")
                }
                DownloadStatus.MUXING -> {
                    lockFor(item.id).withLock {
                        transferRunner.flushPersistedByteProgress(item.id)
                    }
                    progressTracker.clearItem(item.id)
                    downloadDao.updateStatus(item.id, DownloadStatus.PAUSED, "Interrupted during merge — tap Resume")
                }
                DownloadStatus.PAUSED -> {
                    if (item.downloadedBytes > 0L || item.isHls || isDashItem(item)) {
                        lockFor(item.id).withLock {
                            transferRunner.flushPersistedByteProgress(item.id)
                        }
                    }
                }
                DownloadStatus.QUEUED -> {
                    hasQueued = true
                }
                else -> Unit
            }
        }
        if (hasQueued) {
            scheduleNextFromQueue()
        }
    }

    fun startNewDownload(
        url: String,
        fileName: String? = null,
        pageUrl: String = "",
        headers: Map<String, String> = emptyMap(),
        isHls: Boolean = false,
        customParts: Int? = null,
        customFolder: String? = null
    ) {
        startNewDownload(
            DownloadRequestOptions(
                url = url,
                fileName = fileName,
                pageUrl = pageUrl,
                headers = headers,
                isHls = isHls,
                customParts = customParts,
                customFolder = customFolder
            )
        )
    }

    suspend fun findDuplicateConflict(options: DownloadRequestOptions): DuplicateFileConflict? = withContext(Dispatchers.IO) {
        if (options.useSystemDownloadManager || options.duplicateAction != DuplicateAction.ASK) {
            return@withContext null
        }
        val settings = settingsRepository.getCurrent()
        val hlsFlag = options.isHls ||
            options.url.lowercase().substringBefore('?').substringBefore('#').endsWith(".m3u8") ||
            isDashUrl(options.url)
        val rawName = options.fileName?.takeIf { it.isNotBlank() } ?: inferFileName(options.url, hlsFlag)
        val safeName = if (settings.assistantEnabled) cleanSmartFileName(rawName) else sanitizeFileName(rawName)
        val resolvedFolder = resolveCategorizedFolder(
            requestedFolder = options.customFolder?.takeIf { it.isNotBlank() } ?: settings.storagePath,
            fileName = safeName,
            isHls = hlsFlag
        )
        val matchingDb = runCatching { downloadDao.findByFileNameAndHidden(safeName, options.hiddenFile) }
            .getOrDefault(emptyList())
            .firstOrNull { it.saveFolder.equals(resolvedFolder, ignoreCase = true) }

        val localDir = mediaStore.resolveLocalDirForFolder(resolvedFolder, options.hiddenFile)
        val localFile = File(localDir, safeName)
        val localExists = localFile.exists() && localFile.isFile
        val mediaStoreSize = if (!options.hiddenFile && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mediaStore.findMediaStoreFileSize(safeName, resolvedFolder)
        } else {
            -1L
        }
        val existsOnDisk = localExists || mediaStoreSize >= 0L
        if (matchingDb == null && !existsOnDisk) return@withContext null

        val existingNamesLower = HashSet<String>()
        runCatching { downloadDao.getFileNamesInFolder(resolvedFolder, options.hiddenFile) }
            .getOrDefault(emptyList())
            .forEach { existingNamesLower.add(it.lowercase()) }
        localDir.listFiles()?.forEach { existingNamesLower.add(it.name.lowercase()) }
        if (!options.hiddenFile && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mediaStore.listMediaStoreNamesInFolder(resolvedFolder).forEach { existingNamesLower.add(it.lowercase()) }
        }
        existingNamesLower.add(safeName.lowercase())
        val suggested = DownloadHelpers.suggestRenamedFileName(safeName, existingNamesLower)
        val existingSize = when {
            mediaStoreSize >= 0L -> mediaStoreSize
            localExists -> localFile.length()
            matchingDb != null && matchingDb.totalBytes > 0L -> matchingDb.totalBytes
            matchingDb != null && matchingDb.downloadedBytes > 0L -> matchingDb.downloadedBytes
            else -> -1L
        }
        DuplicateFileConflict(
            options = options.copy(fileName = safeName, customFolder = resolvedFolder),
            resolvedFileName = safeName,
            destinationFolder = resolvedFolder,
            suggestedRename = suggested,
            existingDownloadId = matchingDb?.id,
            existingStatus = matchingDb?.status,
            existingSizeBytes = existingSize,
            existsOnDisk = existsOnDisk
        )
    }

    fun startNewDownload(options: DownloadRequestOptions) {
        if (options.duplicateAction == DuplicateAction.SKIP) return
        if (options.useSystemDownloadManager) {
            enqueueSystemDownloadManager(options)
            return
        }
        scope.launch {
            val settings = settingsRepository.getCurrent()
            val id = "dl_${UUID.randomUUID().toString().take(8)}"
            val hlsFlag = options.isHls ||
                options.url.lowercase().substringBefore('?').substringBefore('#').endsWith(".m3u8") ||
                isDashUrl(options.url)
            val rawName = options.fileName?.takeIf { it.isNotBlank() } ?: inferFileName(options.url, hlsFlag)
            var safeName = if (settings.assistantEnabled) cleanSmartFileName(rawName) else sanitizeFileName(rawName)
            val resolvedParts = if (options.useAdvanceMethod) {
                (options.customParts ?: settings.partsCount).coerceIn(1, 32)
            } else {
                1
            }
            val resolvedFolder = resolveCategorizedFolder(
                requestedFolder = options.customFolder?.takeIf { it.isNotBlank() } ?: settings.storagePath,
                fileName = safeName,
                isHls = hlsFlag
            )
            if (options.duplicateAction == DuplicateAction.OVERWRITE) {
                val matchedIds = LinkedHashSet<String>()
                options.overwriteExistingId?.let { matchedIds.add(it) }
                downloadDao.findByFileNameAndHidden(safeName, options.hiddenFile)
                    .filter { it.saveFolder.equals(resolvedFolder, ignoreCase = true) }
                    .forEach { matchedIds.add(it.id) }
                matchedIds.forEach { oldId ->
                    removeDownloadAndWait(oldId, deleteLocalFile = true)
                }
                runCatching {
                    val localFile = File(mediaStore.resolveLocalDirForFolder(resolvedFolder, options.hiddenFile), safeName)
                    if (localFile.exists()) localFile.delete()
                }
                if (!options.hiddenFile && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    mediaStore.deleteMediaStoreDuplicates(safeName, resolvedFolder)
                }
            } else if (options.duplicateAction == DuplicateAction.KEEP_BOTH) {
                val existingNamesLower = HashSet<String>()
                downloadDao.getFileNamesInFolder(resolvedFolder, options.hiddenFile)
                    .forEach { existingNamesLower.add(it.lowercase()) }
                mediaStore.resolveLocalDirForFolder(resolvedFolder, options.hiddenFile)
                    .listFiles()?.forEach { existingNamesLower.add(it.name.lowercase()) }
                if (!options.hiddenFile && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    mediaStore.listMediaStoreNamesInFolder(resolvedFolder).forEach { existingNamesLower.add(it.lowercase()) }
                }
                safeName = DownloadHelpers.suggestRenamedFileName(safeName, existingNamesLower)
            }
            val resolvedContainer = FfmpegMediaEngine.normalizeOutputContainer(
                options.outputContainer.ifBlank { settings.defaultRemuxContainer }
            )
            val entity = DownloadEntity(
                id = id,
                fileName = safeName,
                url = options.url.trim(),
                pageUrl = options.pageUrl,
                headersJson = encodeHeaders(options.headers),
                mimeType = guessMimeType(safeName),
                isHls = hlsFlag || FfmpegMediaEngine.isFfmpegProtocolUrl(options.url),
                totalBytes = options.knownSizeBytes,
                status = if (options.startImmediately || options.addToQueueOnly) DownloadStatus.QUEUED else DownloadStatus.PAUSED,
                saveFolder = resolvedFolder,
                partsCount = resolvedParts,
                wifiOnly = options.wifiOnly,
                autoRetryOverride = options.retry,
                hiddenFile = options.hiddenFile,
                useAdvanceMethod = options.useAdvanceMethod,
                proxyHost = if (options.useProxy) options.proxyHost.trim() else "",
                proxyPort = if (options.useProxy) options.proxyPort.coerceIn(1, 65535) else 0,
                queuePriority = options.queuePriority,
                perItemSpeedLimitBytesPerSec = options.perItemSpeedLimitBytesPerSec.coerceAtLeast(0L),
                outputContainer = resolvedContainer
            )
            downloadDao.upsert(entity)
            if (options.startImmediately) {
                com.maglev.engine.RestartPrefs.setUserShutdown(context, false)
                com.maglev.engine.RestartPrefs.setUserPausedAll(context, false)
                com.maglev.engine.RestartPrefs.setWanted(context, true)
                suppressPostQueueOnce.set(false)
                hadActiveQueueCycle.set(true)
                scheduleNextFromQueue()
            }
        }
    }

    private fun enqueueSystemDownloadManager(options: DownloadRequestOptions) {
        runCatching {
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val cleanUrl = options.url.trim()
            val safeName = sanitizeFileName(
                options.fileName?.takeIf { it.isNotBlank() } ?: inferFileName(cleanUrl, options.isHls)
            )
            val categorized = resolveCategorizedFolder(
                requestedFolder = options.customFolder ?: "Download/UDM",
                fileName = safeName,
                isHls = options.isHls
            )
            val subFolder = toMediaStoreRelativeSubfolder(categorized)
            val req = DownloadManager.Request(Uri.parse(cleanUrl)).apply {
                setTitle(safeName)
                setDescription("Queued via UDM")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(!options.wifiOnly)
                setAllowedOverRoaming(false)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "$subFolder/$safeName")
                options.headers.forEach { (k, v) ->
                    if (v.isNotBlank()) addRequestHeader(k, v)
                }
            }
            dm.enqueue(req)
        }
    }

    suspend fun probeDownloadMetadata(
        url: String,
        headers: Map<String, String> = emptyMap(),
        proxyHost: String = "",
        proxyPort: Int = 0
    ): DownloadMetadataProbe = withContext(Dispatchers.IO) {
        val client = buildClient(proxyHost, proxyPort)
        DownloadNetworkProber.probeDownloadMetadata(url, headers, client)
    }

    fun clearProxyClientCache() {
        synchronized(proxyClientCache) {
            proxyClientCache.clear()
        }
    }

    private fun buildClient(proxyHost: String, proxyPort: Int): OkHttpClient {
        val base = clientProvider()
        val pooledDownloadBase = if (cachedBaseClientRef === base && cachedDownloadClient != null) {
            cachedDownloadClient!!
        } else {
            base.newBuilder()
                .dispatcher(downloadDispatcher)
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
                .also {
                    cachedBaseClientRef = base
                    cachedDownloadClient = it
                }
        }
        if (proxyHost.isBlank() || proxyPort <= 0) return pooledDownloadBase
        val trimmedProxy = proxyHost.trim()
        val proxyKey = if (trimmedProxy.contains('@')) {
            val c = trimmedProxy.substringBeforeLast('@')
            val h = trimmedProxy.substringAfterLast('@').lowercase()
            "$c@$h:$proxyPort"
        } else {
            "${trimmedProxy.lowercase()}:$proxyPort"
        }
        synchronized(proxyClientCache) {
            proxyClientCache[proxyKey]?.let { return it }
        }
        return runCatching {
            val (creds, hostOnly) = if (trimmedProxy.contains('@')) {
                trimmedProxy.substringBeforeLast('@') to trimmedProxy.substringAfterLast('@')
            } else {
                "" to trimmedProxy
            }
            val builder = pooledDownloadBase.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(hostOnly.trim(), proxyPort)))
            if (creds.contains(':')) {
                val user = creds.substringBefore(':')
                val pass = creds.substringAfter(':')
                val basic = Credentials.basic(user, pass)
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder().header("Proxy-Authorization", basic).build()
                }
            }
            builder.build().also { built ->
                synchronized(proxyClientCache) {
                    proxyClientCache[proxyKey] = built
                }
            }
        }.getOrDefault(pooledDownloadBase)
    }

    fun pauseDownload(id: String) {
        scope.launch {
            pauseDownloadAndWait(id)
        }
    }

    suspend fun pauseDownloadAndWait(id: String, scheduleAfter: Boolean = true) {
        autoPausedForNetwork.remove(id)
        cancellingIds.add(id)
        try {
            val item = downloadDao.getById(id) ?: return
            if (item.status == DownloadStatus.FINISHED) {
                cancelAndJoinJob(id)
                progressTracker.clearItem(id)
                return
            }
            if (activeLiveIds.contains(id)) {
                liveStopFlags.getOrPut(id) { AtomicBoolean(false) }.set(true)
                FfmpegMediaEngine.cancelSession(id)
                progressTracker.updateFinalizationProgress(
                    downloadId = id,
                    stage = TransferStage.SAVING,
                    processedBytes = item.downloadedBytes,
                    totalBytes = item.totalBytes,
                    percent = null,
                    detailText = "Finalizing live recording"
                )
                downloadDao.updateStatus(id, DownloadStatus.MUXING, "Finalizing live recording")
                val job = activeJobs[id]
                if (job != null && job !== coroutineContext[Job]) {
                    val finishedCleanly = withTimeoutOrNull(25_000L) {
                        job.join()
                        true
                    } ?: false
                    if (!finishedCleanly) {
                        cancelAndJoinJob(id)
                        lockFor(id).withLock {
                            transferRunner.flushPersistedByteProgress(id)
                        }
                        downloadDao.updateStatus(id, DownloadStatus.PAUSED, "Live recording stopped")
                    }
                }
                progressTracker.clearItem(id)
                return
            }
            if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED || item.status == DownloadStatus.MUXING) {
                progressTracker.markPausing(id, item.downloadedBytes, item.totalBytes)
                timerStore.pause(id)
                val msg = if (item.status == DownloadStatus.MUXING) "Merge paused — tap Resume" else ""
                downloadDao.updateStatus(id, DownloadStatus.PAUSED, msg)
                cancelAndJoinJob(id)
                lockFor(id).withLock {
                    transferRunner.flushPersistedByteProgress(id)
                }
            } else {
                timerStore.pause(id)
                cancelAndJoinJob(id)
            }
            progressTracker.clearItem(id)
        } finally {
            cancellingIds.remove(id)
            if (scheduleAfter && !schedulingSuspended.get()) {
                scheduleNextFromQueue()
            } else {
                syncForegroundService()
            }
        }
    }

    fun pauseAll() {
        scope.launch {
            pauseAllAndWait()
        }
    }

    /**
     * Coordinated 8-step bulk pause:
     * 1) acquire bulk coordination lock
     * 2) suspend queue scheduling
     * 3) mark active/queued IDs as cancelling so no duplicate workers spawn
     * 4) persist PAUSED state (never modifying FINISHED items) and signal cancellation
     * 5) wait for all active workers to terminate (without holding queueMutex)
     * 6) flush chunk/part metadata and actual byte progress
     * 7) clear cancelling flags and runtime telemetry
     * 8) release scheduling suspension and bulk coordination lock
     */
    suspend fun pauseAllAndWait() = bulkOperationMutex.withLock {
        com.maglev.engine.RestartPrefs.setUserPausedAll(context, true)
        com.maglev.engine.RestartPrefs.setWanted(context, false)
        schedulingSuspended.set(true)
        suppressPostQueueOnce.set(true)
        progressTracker.setBulkState(isPausingAll = true, isResumingAll = false, schedulingSuspended = true)
        val toPauseIds = (activeJobs.keys + downloadDao.getActiveAndQueuedIds()).distinct()
        toPauseIds.forEach { cancellingIds.add(it) }
        try {
            val jobsToJoin = mutableListOf<Pair<String, Job?>>()
            for (id in toPauseIds) {
                val item = downloadDao.getById(id) ?: continue
                if (item.status == DownloadStatus.FINISHED) continue
                autoPausedForNetwork.remove(id)
                if (activeLiveIds.contains(id)) {
                    liveStopFlags.getOrPut(id) { AtomicBoolean(false) }.set(true)
                }
                progressTracker.markPausing(id, item.downloadedBytes, item.totalBytes)
                timerStore.pause(id)
                val pauseMsg = if (item.status == DownloadStatus.MUXING) "Merge paused — tap Resume" else ""
                downloadDao.updateStatus(id, DownloadStatus.PAUSED, pauseMsg)
                FfmpegMediaEngine.cancelSession(id)
                val job = activeJobs[id]
                if (job != null && job !== coroutineContext[Job]) {
                    job.cancel()
                }
                jobsToJoin.add(id to job)
            }

            // Await termination OUTSIDE queueMutex so worker finally blocks can never deadlock
            for ((id, job) in jobsToJoin) {
                if (job != null && job !== coroutineContext[Job]) {
                    runCatching { job.join() }
                    activeJobs.remove(id, job)
                }
            }

            // Flush part/chunk metadata and persisted byte progress for every paused task
            for (id in toPauseIds) {
                val current = downloadDao.getById(id) ?: continue
                if (current.status == DownloadStatus.FINISHED) continue
                lockFor(id).withLock {
                    transferRunner.flushPersistedByteProgress(id)
                }
                val msg = if (current.errorMessage.isNotBlank()) current.errorMessage else ""
                if (current.status != DownloadStatus.PAUSED) {
                    downloadDao.updateStatus(id, DownloadStatus.PAUSED, msg)
                }
                progressTracker.clearItem(id)
            }
        } finally {
            toPauseIds.forEach { cancellingIds.remove(it) }
            schedulingSuspended.set(false)
            progressTracker.setBulkState(isPausingAll = false, isResumingAll = false, schedulingSuspended = false)
            syncForegroundService()
        }
    }

    fun resumeAllPaused() {
        scope.launch {
            resumeAllPausedAndWait()
        }
    }

    suspend fun resumeAllPausedAndWait() = bulkOperationMutex.withLock {
        progressTracker.setBulkState(isPausingAll = false, isResumingAll = true, schedulingSuspended = schedulingSuspended.get())
        try {
            val settings = settingsRepository.getCurrent()
            val pausedList = downloadDao.getPausedDownloads()
            var resumedAny = false
            for (item in pausedList) {
                if (item.id in cancellingIds || activeJobs[item.id]?.isActive == true) continue
                val guardFailure = DownloadNetworkProber.checkEnvironmentGuards(context, settings, item.wifiOnly)
                if (guardFailure != null) {
                    downloadDao.updateStatus(item.id, DownloadStatus.PAUSED, guardFailure)
                    if (guardFailure.startsWith("Scheduled for", ignoreCase = true)) {
                        ensureScheduleWatcherIfNeeded()
                    }
                    continue
                }
                autoPausedForNetwork.remove(item.id)
                downloadDao.updateStatus(item.id, DownloadStatus.QUEUED, "")
                resumedAny = true
            }
            if (resumedAny) {
                com.maglev.engine.RestartPrefs.setUserShutdown(context, false)
                com.maglev.engine.RestartPrefs.setUserPausedAll(context, false)
                com.maglev.engine.RestartPrefs.setWanted(context, true)
                suppressPostQueueOnce.set(false)
                hadActiveQueueCycle.set(true)
            }
        } finally {
            progressTracker.setBulkState(isPausingAll = false, isResumingAll = false, schedulingSuspended = schedulingSuspended.get())
        }
        scheduleNextFromQueue()
    }

    fun startQueue() {
        scope.launch {
            suppressPostQueueOnce.set(false)
            hadActiveQueueCycle.set(true)
            scheduleNextFromQueue()
        }
    }

    fun clearFinishedDownloads(deleteFiles: Boolean = false) {
        scope.launch {
            val finishedIds = downloadDao.getFinishedIds()
            finishedIds.forEach { id ->
                removeDownloadAndWait(id, deleteLocalFile = deleteFiles)
            }
        }
    }

    fun moveQueuePriority(id: String, action: QueueMoveAction) {
        scope.launch {
            val item = downloadDao.getById(id) ?: return@launch
            val newPriority = when (action) {
                QueueMoveAction.TOP -> (downloadDao.getMaxQueuePriority() + 1).coerceAtLeast(1)
                QueueMoveAction.UP -> item.queuePriority + 1
                QueueMoveAction.DOWN -> (item.queuePriority - 1).coerceAtLeast(0)
            }
            downloadDao.updateQueuePriority(id, newPriority)
        }
    }

    fun setPerItemSpeedLimit(id: String, bytesPerSec: Long) {
        scope.launch {
            downloadDao.updatePerItemSpeedLimit(id, bytesPerSec.coerceAtLeast(0L))
        }
    }

    fun setOutputContainer(id: String, container: String) {
        scope.launch {
            downloadDao.updateOutputContainer(id, FfmpegMediaEngine.normalizeOutputContainer(container))
        }
    }

    fun resumeDownload(id: String) {
        scope.launch {
            if (id in cancellingIds || id in refreshingIds) return@launch
            val item = downloadDao.getById(id) ?: return@launch
            if (item.status == DownloadStatus.FINISHED) return@launch
            if (activeJobs[id]?.isActive == true && (
                    item.status == DownloadStatus.DOWNLOADING ||
                        item.status == DownloadStatus.QUEUED ||
                        item.status == DownloadStatus.MUXING
                    )
            ) return@launch
            autoPausedForNetwork.remove(id)
            autoRefreshedIds.remove(id)
            com.maglev.engine.RestartPrefs.setUserShutdown(context, false)
            com.maglev.engine.RestartPrefs.setUserPausedAll(context, false)
            com.maglev.engine.RestartPrefs.setWanted(context, true)
            downloadDao.updateStatus(id, DownloadStatus.QUEUED, "")
            scheduleNextFromQueue()
        }
    }

    fun redownload(
        id: String,
        newName: String? = null,
        newFolder: String? = null,
        newParts: Int? = null,
        newReferer: String? = null,
        wifiOnly: Boolean? = null,
        retry: Boolean? = null,
        proxyHost: String? = null,
        proxyPort: Int? = null
    ) {
        scope.launch {
            autoPausedForNetwork.remove(id)
            cancelAndJoinJob(id)
            lockFor(id).withLock {
                val existing = downloadDao.getById(id) ?: return@withLock
                if (existing.status == DownloadStatus.FINISHED) {
                    if (existing.localPath.isNotBlank()) {
                        runCatching { File(existing.localPath).delete() }
                    }
                    if (existing.contentUri.startsWith("content://")) {
                        runCatching { context.contentResolver.delete(Uri.parse(existing.contentUri), null, null) }
                    }
                }
                mediaStore.cleanupWorkingFiles(id)
                timerStore.clear(id)
                downloadDao.deleteChunks(id)
                val resolvedName = newName?.takeIf { it.isNotBlank() }?.let(::sanitizeFileName) ?: existing.fileName
                val updatedHeaders = if (!newReferer.isNullOrBlank()) {
                    decodeHeaders(existing.headersJson).toMutableMap().apply { put("Referer", newReferer.trim()) }
                } else {
                    decodeHeaders(existing.headersJson)
                }
                val updated = existing.copy(
                    fileName = resolvedName,
                    saveFolder = newFolder?.takeIf { it.isNotBlank() }
                        ?.let { resolveCategorizedFolder(it, resolvedName, existing.isHls) }
                        ?: existing.saveFolder,
                    partsCount = (newParts ?: existing.partsCount).coerceIn(1, 32),
                    headersJson = encodeHeaders(updatedHeaders),
                    mimeType = guessMimeType(resolvedName),
                    wifiOnly = wifiOnly ?: existing.wifiOnly,
                    autoRetryOverride = retry ?: existing.autoRetryOverride,
                    proxyHost = proxyHost?.trim() ?: existing.proxyHost,
                    proxyPort = proxyPort ?: existing.proxyPort,
                    downloadedBytes = 0L,
                    totalBytes = -1L,
                    speedBytesPerSec = 0L,
                    etag = "",
                    lastModified = "",
                    retryCount = 0,
                    status = DownloadStatus.QUEUED,
                    localPath = "",
                    contentUri = "",
                    errorMessage = ""
                )
                downloadDao.upsert(updated)
            }
            scheduleNextFromQueue()
        }
    }

    private fun hasSavedWorkingFiles(id: String): Boolean = fileManager.hasSavedWorkingFiles(id)

    private fun computeSavedHttpBytes(id: String, fallbackDbBytes: Long): Long =
        fileManager.computeSavedHttpBytes(id, fallbackDbBytes)

    private fun isDistinctResourceFileName(existingName: String, candidateName: String?): Boolean =
        fileManager.isDistinctResourceFileName(existingName, candidateName)

    private fun isPermanentHttpErrorMessage(msg: String): Boolean =
        fileManager.isPermanentHttpErrorMessage(msg)

    suspend fun refreshUrlAndResumeResult(
        id: String,
        newUrl: String,
        newHeaders: Map<String, String>,
        isHlsHint: Boolean? = null,
        isDashHint: Boolean? = null,
        newPageUrl: String? = null,
        allowRestartOnMismatch: Boolean = false,
        suggestedFileName: String? = null
    ): RefreshLinkResult {
        val cleanNewUrl = newUrl.trim()
        if (cleanNewUrl.isBlank() || !DownloadHelpers.isSupportedDownloadUrl(cleanNewUrl)) {
            return RefreshLinkResult.InvalidUrl("Invalid refreshed download link.")
        }
        if (!refreshingIds.add(id)) {
            return RefreshLinkResult.AlreadyRefreshing(id)
        }
        return try {
            withContext(Dispatchers.IO) {
                val initial = downloadDao.getById(id)
                    ?: return@withContext RefreshLinkResult.MissingOrFinished(id, "Download entry no longer exists.")
                if (initial.status == DownloadStatus.FINISHED) {
                    return@withContext RefreshLinkResult.MissingOrFinished(id, "Download is already finished.")
                }

                autoPausedForNetwork.remove(id)
                cancelAndJoinJob(id)
                var shouldSchedule = false
                var outcome: RefreshLinkResult = RefreshLinkResult.Accepted(id, restartedFromScratch = false)

                lockFor(id).withLock {
                    val existing = downloadDao.getById(id) ?: run {
                        outcome = RefreshLinkResult.MissingOrFinished(id, "Download entry no longer exists.")
                        return@withLock
                    }
                    if (existing.status == DownloadStatus.FINISHED) {
                        outcome = RefreshLinkResult.MissingOrFinished(id, "Download is already finished.")
                        return@withLock
                    }

                    val lowerUrl = cleanNewUrl.lowercase()
                    val lowerPath = lowerUrl.substringBefore('?').substringBefore('#')
                    val newIsDash = (isDashHint == true) ||
                        lowerPath.endsWith(".mpd") ||
                        lowerUrl.contains("format=mpd") ||
                        lowerUrl.contains("application/dash+xml")
                    val oldIsDash = isDashItem(existing)
                    val newIsHls = (isHlsHint == true) ||
                        lowerPath.endsWith(".m3u8") ||
                        lowerUrl.contains("format=m3u8") ||
                        lowerUrl.contains("mpegurl")
                    val explicitDirectFile = isHlsHint == false && isDashHint == false &&
                        (lowerPath.endsWith(".mp4") || lowerPath.endsWith(".mkv") || lowerPath.endsWith(".webm") ||
                            lowerPath.endsWith(".mp3") || lowerPath.endsWith(".m4a") || lowerPath.endsWith(".zip") ||
                            lowerPath.endsWith(".apk") || lowerPath.endsWith(".pdf"))
                    val isStream = when {
                        newIsDash || newIsHls -> true
                        explicitDirectFile -> false
                        else -> existing.isHls &&
                            !lowerPath.endsWith(".mp4") && !lowerPath.endsWith(".mkv") && !lowerPath.endsWith(".webm")
                    }
                    val mime = when {
                        newIsDash -> "application/dash+xml"
                        newIsHls -> "application/vnd.apple.mpegurl"
                        else -> existing.mimeType.takeIf { it.isNotBlank() && !it.contains("dash+xml") && !it.contains("mpegurl") }
                            ?: guessMimeType(inferFileName(cleanNewUrl, isStream))
                    }
                    // Merge previous headers beneath fresh headers, stripping sensitive credentials/cookies across unrelated domains.
                    val mergedHeaders = LinkedHashMap<String, String>()
                    com.example.network.HttpCompatibility.stripCrossDomainSensitiveHeaders(
                        oldUrl = existing.url,
                        newUrl = cleanNewUrl,
                        oldHeaders = decodeHeaders(existing.headersJson)
                    ).forEach { (k, v) ->
                        if (k.isNotBlank() && v.isNotBlank()) mergedHeaders[k] = v
                    }
                    DownloadNetworkProber.sanitizeHeaders(
                        newHeaders,
                        includeDerivedOrigin = !com.example.network.HttpCompatibility.isSignedMediaUrl(cleanNewUrl) && (newIsDash || newIsHls)
                    ).forEach { (k, v) ->
                        if (k.isNotBlank() && v.isNotBlank()) {
                            mergedHeaders.keys.removeAll { it.equals(k, ignoreCase = true) }
                            mergedHeaders[k] = v
                        }
                    }
                    val finalHeaders = com.example.network.HttpCompatibility.mergeLiveCookiesForUrl(cleanNewUrl, mergedHeaders)
                    val resolvedPageUrl = newPageUrl?.trim().orEmpty().ifBlank { existing.pageUrl }
                    val streamTypeChanged = existing.isHls != isStream ||
                        (oldIsDash != newIsDash && (newIsDash || newIsHls))

                    val isDirectHttp = !isStream && !FfmpegMediaEngine.isFfmpegProtocolUrl(cleanNewUrl)
                    val savedBytes = if (isDirectHttp) computeSavedHttpBytes(id, existing.downloadedBytes) else existing.downloadedBytes.coerceAtLeast(0L)
                    val hasSavedProgress = savedBytes > 0L || hasSavedWorkingFiles(id)

                    if (isDirectHttp && !streamTypeChanged && hasSavedProgress && !allowRestartOnMismatch) {
                        val httpClient = buildClient(existing.proxyHost, existing.proxyPort)
                        val probe = DownloadNetworkProber.probeServer(
                            url = cleanNewUrl,
                            headers = finalHeaders,
                            httpClient = httpClient,
                            parentJob = coroutineContext[Job]
                        )
                        if (probe.probeFailed) {
                            val errMsg = when (probe.httpCode) {
                                401, 403, 410 -> probe.accessDiagnosis?.userMessage
                                    ?: "Refreshed link rejected (HTTP ${probe.httpCode}). Existing data preserved."
                                404 -> "Refreshed link not found (HTTP 404). Existing data preserved."
                                in 1..999 -> "Could not verify refreshed link (HTTP ${probe.httpCode}). Existing data preserved."
                                else -> "Could not connect to verify refreshed link. Existing data preserved."
                            }
                            outcome = RefreshLinkResult.Failed(id, errMsg)
                            return@withLock
                        }

                        val remoteName = probe.suggestedName?.takeIf { it.isNotBlank() } ?: suggestedFileName
                        val oldStrong = DownloadHelpers.isStrongEtag(existing.etag)
                        val newStrong = DownloadHelpers.isStrongEtag(probe.etag)

                        val mismatchReason: String? = when {
                            isDistinctResourceFileName(existing.fileName, remoteName) ->
                                "Refreshed link points to a different file name ($remoteName instead of ${existing.fileName})."
                            existing.totalBytes > 0L && probe.contentLength > 0L && existing.totalBytes != probe.contentLength ->
                                "File size changed on server (expected ${existing.totalBytes} B, got ${probe.contentLength} B)."
                            oldStrong && newStrong && existing.etag.trim() != probe.etag.trim() ->
                                "File identity changed on server (ETag mismatch)."
                            !(oldStrong && newStrong) &&
                                existing.lastModified.isNotBlank() && probe.lastModified.isNotBlank() &&
                                existing.lastModified.trim() != probe.lastModified.trim() ->
                                "File identity changed on server (Last-Modified mismatch)."
                            oldStrong && !newStrong &&
                                (existing.lastModified.isBlank() || probe.lastModified.isBlank()) ->
                                "Cannot verify refreshed file matches original (missing strong ETag)."
                            probe.contentLength <= 0L && !newStrong && probe.lastModified.isBlank() ->
                                "Cannot verify refreshed file identity (missing size and validators)."
                            savedBytes > 0L && !probe.acceptRanges ->
                                "Refreshed link does not support byte-range resume."
                            else -> null
                        }

                        if (mismatchReason != null) {
                            outcome = RefreshLinkResult.ResourceMismatch(
                                downloadId = id,
                                reason = "$mismatchReason Existing progress was preserved.",
                                existingBytes = savedBytes,
                                newTotalBytes = probe.contentLength,
                                suggestedFileName = remoteName
                            )
                            return@withLock
                        }
                    }

                    val shouldRestart = streamTypeChanged || (allowRestartOnMismatch && isDirectHttp)
                    if (shouldRestart) {
                        mediaStore.cleanupWorkingFiles(id)
                        downloadDao.deleteChunks(id)
                        downloadDao.upsert(
                            existing.copy(
                                url = cleanNewUrl,
                                pageUrl = resolvedPageUrl,
                                headersJson = encodeHeaders(finalHeaders),
                                isHls = isStream,
                                mimeType = mime,
                                downloadedBytes = 0L,
                                totalBytes = -1L,
                                speedBytesPerSec = 0L,
                                etag = "",
                                lastModified = "",
                                retryCount = 0,
                                status = DownloadStatus.QUEUED,
                                errorMessage = ""
                            )
                        )
                    } else {
                        downloadDao.refreshUrl(
                            id = id,
                            newUrl = cleanNewUrl,
                            headersJson = encodeHeaders(finalHeaders),
                            isHls = isStream,
                            mimeType = mime,
                            newPageUrl = resolvedPageUrl,
                            status = DownloadStatus.QUEUED
                        )
                    }
                    outcome = RefreshLinkResult.Accepted(id, restartedFromScratch = shouldRestart)
                    shouldSchedule = true
                }

                if (shouldSchedule) {
                    scheduleNextFromQueue()
                }
                outcome
            }
        } finally {
            refreshingIds.remove(id)
        }
    }

    fun refreshUrlAndResume(
        id: String,
        newUrl: String,
        newHeaders: Map<String, String>,
        isHlsHint: Boolean? = null,
        isDashHint: Boolean? = null,
        newPageUrl: String? = null
    ) {
        val cleanNewUrl = newUrl.trim()
        if (cleanNewUrl.isBlank()) return
        scope.launch {
            refreshUrlAndResumeResult(
                id = id,
                newUrl = cleanNewUrl,
                newHeaders = newHeaders,
                isHlsHint = isHlsHint,
                isDashHint = isDashHint,
                newPageUrl = newPageUrl
            )
        }
    }

    fun renameDownload(id: String, newName: String) {
        scope.launch { fileManager.renameDownload(id, newName) }
    }

    suspend fun moveDownloadToFolder(id: String, targetFolderInput: String): Boolean =
        fileManager.moveDownloadToFolder(id, targetFolderInput)

    suspend fun copyDownloadToFolder(
        id: String,
        targetFolderInput: String,
        newFileName: String? = null
    ): Boolean = fileManager.copyDownloadToFolder(id, targetFolderInput, newFileName)

    fun removeDownload(
        id: String,
        deleteLocalFile: Boolean,
        onComplete: ((allFilesDeleted: Boolean) -> Unit)? = null
    ) {
        scope.launch {
            val allDeleted = removeDownloadAndWait(id, deleteLocalFile)
            scheduleNextFromQueue()
            if (onComplete != null) {
                withContext(Dispatchers.Main) {
                    onComplete(allDeleted)
                }
            }
        }
    }

    fun removeDownloads(
        ids: Collection<String>,
        deleteLocalFile: Boolean,
        onComplete: ((removedCount: Int, blockedCount: Int) -> Unit)? = null
    ) {
        val uniqueIds = ids.distinct()
        if (uniqueIds.isEmpty()) {
            onComplete?.invoke(0, 0)
            return
        }
        scope.launch {
            var blockedCount = 0
            for (id in uniqueIds) {
                val allDeleted = removeDownloadAndWait(id, deleteLocalFile)
                if (deleteLocalFile && !allDeleted) {
                    blockedCount++
                }
            }
            scheduleNextFromQueue()
            if (onComplete != null) {
                withContext(Dispatchers.Main) {
                    onComplete(uniqueIds.size, blockedCount)
                }
            }
        }
    }

    private suspend fun removeDownloadAndWait(id: String, deleteLocalFile: Boolean): Boolean {
        autoPausedForNetwork.remove(id)
        cancelAndJoinJob(id)
        var allDeleted = true
        lockFor(id).withLock {
            val item = downloadDao.getById(id)
            if (deleteLocalFile && item != null) {
                allDeleted = mediaStore.deleteAllCopiesForDownload(item).allRemoved
            } else {
                mediaStore.cleanupWorkingFiles(id)
            }
            timerStore.clear(id)
            downloadDao.deleteChunks(id)
            downloadDao.deleteById(id)
        }
        downloadLocks.remove(id)
        return allDeleted
    }

    private suspend fun scheduleNextFromQueue() = queueMutex.withLock {
        if (schedulingSuspended.get()) {
            syncForegroundService()
            return@withLock
        }
        val settings = settingsRepository.getCurrent()
        applyDispatcherLimits(settings)
        val queuedAll = downloadDao.getQueuedDownloads()
        val runningCount = activeJobs.count { it.value.isActive }
        val slotsAvailable = (settings.maxConcurrentDownloads - runningCount).coerceAtLeast(0)

        if (slotsAvailable > 0) {
            for (entity in queuedAll) {
                if (activeJobs.count { it.value.isActive } >= settings.maxConcurrentDownloads) break
                if (schedulingSuspended.get()) break
                if (entity.id in cancellingIds || activeJobs.containsKey(entity.id)) continue
                hadActiveQueueCycle.set(true)
                val job = scope.launch(start = CoroutineStart.LAZY) { executeDownload(entity.id) }
                val existing = activeJobs.putIfAbsent(entity.id, job)
                if (existing == null) {
                    job.start()
                } else {
                    job.cancel()
                }
            }
        }

        val activeAfter = activeJobs.count { it.value.isActive }
        val remainingQueued = queuedAll.size
        if (activeAfter == 0 && remainingQueued == 0 && hadActiveQueueCycle.compareAndSet(true, false)) {
            val completedInCycle = cycleCompletedCount.getAndSet(0)
            val suppressed = suppressPostQueueOnce.getAndSet(false)
            if (!suppressed && completedInCycle > 0) {
                val action = settings.postQueueAction
                if (action != PostQueueAction.NONE) {
                    DownloadForegroundService.notifyQueueComplete(context, completedInCycle, settings)
                    _postQueueEvents.tryEmit(PostQueueEvent(action = action, completedInCycle = completedInCycle))
                }
            }
        }
        syncForegroundService()
    }

    private suspend fun executeDownload(id: String) {
        val myJob = coroutineContext[Job]
        var currentFileName = "download"
        var latestSettings = settingsRepository.getCurrent()
        try {
            lockFor(id).withLock {
                val item = downloadDao.getById(id) ?: return
                if (item.status != DownloadStatus.QUEUED && item.status != DownloadStatus.DOWNLOADING) {
                    return
                }
                currentFileName = item.fileName
                latestSettings = settingsRepository.getCurrent()

                val guardFailure = DownloadNetworkProber.checkEnvironmentGuards(context, latestSettings, item.wifiOnly)
                val isNetworkOnlyGuard = guardFailure == "No internet connection" ||
                    guardFailure == "Waiting for Wi-Fi" ||
                    guardFailure == "Waiting for unmetered network"
                val readyLocally = isNetworkOnlyGuard &&
                    !isDashItem(item) &&
                    !item.isHls &&
                    !FfmpegMediaEngine.isFfmpegProtocolUrl(item.url) &&
                    hasCompleteLocalDataForAssembly(item)
                if (guardFailure != null && !readyLocally) {
                    downloadDao.updateStatus(id, DownloadStatus.PAUSED, guardFailure)
                    if (guardFailure.startsWith("Scheduled for", ignoreCase = true)) {
                        ensureScheduleWatcherIfNeeded()
                    }
                    return
                }

                timerStore.startOrResumeActive(id)
                downloadDao.updateStatus(id, DownloadStatus.DOWNLOADING)
                val isStreamItem = isDashItem(item) || item.isHls
                val rawDecoded = decodeHeaders(item.headersJson)
                val sanitizedBase = DownloadNetworkProber.sanitizeHeaders(
                    rawDecoded,
                    includeDerivedOrigin = isStreamItem && !com.example.network.HttpCompatibility.isSignedMediaUrl(item.url)
                )
                val headers = com.example.network.HttpCompatibility.mergeLiveCookiesForUrl(item.url, sanitizedBase)
                val httpClient = buildClient(item.proxyHost, item.proxyPort)

                try {
                    when {
                        FfmpegMediaEngine.isFfmpegProtocolUrl(item.url) ->
                            executeFfmpegStreamDownload(item, headers, latestSettings)
                        isDashItem(item) -> executeDashDownload(item, headers, latestSettings, httpClient)
                        item.isHls -> executeHlsDownload(item, headers, latestSettings, httpClient)
                        else -> executeHttpDownload(item, headers, latestSettings, httpClient)
                    }
                } catch (firstErr: Throwable) {
                    if (firstErr is CancellationException || firstErr is PauseForGuardException) throw firstErr
                    val isAuthOrExpiredHttp = firstErr is DownloadHttpException &&
                        (firstErr.httpCode == 401 || firstErr.httpCode == 403 || firstErr.httpCode == 410)
                    if (isAuthOrExpiredHttp &&
                        !FfmpegMediaEngine.isFfmpegProtocolUrl(item.url) &&
                        item.pageUrl.let { it.startsWith("http://", true) || it.startsWith("https://", true) } &&
                        autoRefreshedIds.add(item.id)
                    ) {
                        val refreshed = tryMaglevStreamLinkRefresh(item, headers)
                        if (refreshed != null) {
                            val (freshUrl, freshHeaders) = refreshed
                            val refreshedItem = item.copy(
                                url = freshUrl,
                                headersJson = encodeHeaders(freshHeaders)
                            )
                            downloadDao.refreshUrl(
                                id = item.id,
                                newUrl = freshUrl,
                                headersJson = encodeHeaders(freshHeaders),
                                isHls = item.isHls,
                                mimeType = item.mimeType,
                                newPageUrl = item.pageUrl,
                                status = DownloadStatus.DOWNLOADING
                            )
                            when {
                                isDashItem(refreshedItem) -> executeDashDownload(refreshedItem, freshHeaders, latestSettings, httpClient)
                                refreshedItem.isHls -> executeHlsDownload(refreshedItem, freshHeaders, latestSettings, httpClient)
                                else -> executeHttpDownload(refreshedItem, freshHeaders, latestSettings, httpClient)
                            }
                            return
                        }
                    }
                    if (!FfmpegMediaEngine.isFfmpegProtocolUrl(item.url) &&
                        item.proxyHost.isBlank() &&
                        DownloadNetworkProber.isAnyNetworkConnected(context) &&
                        DownloadNetworkProber.isConnectOrDnsFailure(firstErr) &&
                        httpClient.dns is CloudflareDohDns
                    ) {
                        DownloadNetworkProber.bypassDohForUrl(httpClient, item.url)
                        val fallbackClient = DownloadNetworkProber.buildSystemDnsClient(httpClient)
                        when {
                            isDashItem(item) -> executeDashDownload(item, headers, latestSettings, fallbackClient)
                            item.isHls -> executeHlsDownload(item, headers, latestSettings, fallbackClient)
                            else -> executeHttpDownload(item, headers, latestSettings, fallbackClient)
                        }
                    } else {
                        throw firstErr
                    }
                }
            }
        } catch (pg: PauseForGuardException) {
            timerStore.pause(id)
            progressTracker.clearItem(id)
            downloadDao.updateStatus(id, DownloadStatus.PAUSED, pg.reason)
            if (pg.reason.startsWith("Scheduled for", ignoreCase = true)) {
                ensureScheduleWatcherIfNeeded()
            }
        } catch (_: CancellationException) {
            timerStore.pause(id)
            progressTracker.clearItem(id)
        } catch (ae: DownloadAssemblyException) {
            // R6: Local assembly/verification failure is NOT a network/offline error and NEVER an HTTP 403.
            timerStore.pause(id)
            progressTracker.clearItem(id)
            val errMsg = DownloadHelpers.formatUserFacingError(ae.message, fallback = "Assembly failed. Part files preserved.")
            downloadDao.updateStatus(id, DownloadStatus.ERROR, errMsg)
            DownloadForegroundService.notifyError(context, currentFileName, errMsg, latestSettings)
        } catch (e: Throwable) {
            timerStore.pause(id)
            progressTracker.clearItem(id)
            if (e !is DownloadHttpException && !DownloadNetworkProber.isAnyNetworkConnected(context)) {
                autoPausedForNetwork.add(id)
                downloadDao.updateStatus(id, DownloadStatus.PAUSED, "No internet — paused (will auto-resume)")
            } else {
                val errMsg = DownloadHelpers.formatUserFacingError(e.message)
                downloadDao.updateStatus(id, DownloadStatus.ERROR, errMsg)
                DownloadForegroundService.notifyError(context, currentFileName, errMsg, latestSettings)
            }
        } finally {
            progressTracker.clearItem(id)
            if (myJob != null) {
                activeJobs.remove(id, myJob)
            } else {
                activeJobs.remove(id)
            }
            if (!schedulingSuspended.get()) {
                scheduleNextFromQueue()
            }
        }
    }

    private fun isDashUrl(url: String): Boolean {
        val clean = url.lowercase().substringBefore('?').substringBefore('#')
        return clean.endsWith(".mpd")
    }

    private fun isDashItem(item: DownloadEntity): Boolean =
        isDashUrl(item.url) ||
            item.mimeType.equals("application/dash+xml", ignoreCase = true) ||
            File(activeDir, "dash_${item.id}").exists()

    private suspend fun executeHlsDownload(
        item: DownloadEntity,
        headers: Map<String, String>,
        settings: UdmSettings,
        httpClient: OkHttpClient
    ) {
        val hlsWorkDir = File(activeDir, "hls_${item.id}")
        val outputPart = File(activeDir, "${item.id}_muxed.mp4")
        val stopFlag = AtomicBoolean(false)
        liveStopFlags[item.id] = stopFlag
        var lastBytes = item.downloadedBytes
        var lastTime = System.currentTimeMillis()
        var lastGuardCheckMs = System.currentTimeMillis()

        val audioOnly = settings.videoSiteMode.equals("Audio", ignoreCase = true)
        val callerJob = coroutineContext[Job]
        var lastStageDbUpdateMs = 0L
        var lastStageLabel = ""
        try {
            val muxResult = hlsMuxer.downloadAndMuxToMp4(
                playlistUrl = item.url,
                headers = headers,
                workDir = hlsWorkDir,
                outputFile = outputPart,
                preferredQuality = settings.videoSiteQuality,
                concurrency = if (item.useAdvanceMethod) {
                    MediaMergeCoordinator.computeRecommendedStreamConcurrency(context, item.partsCount, hardMax = 8)
                } else 1,
                httpClient = httpClient,
                audioOnly = audioOnly,
                preferredLanguage = settings.subtitlesLanguage,
                onLiveDetected = {
                    activeLiveIds.add(item.id)
                },
                shouldStopLive = { stopFlag.get() },
                onProgress = { progress ->
                    val now = System.currentTimeMillis()
                    if (now - lastGuardCheckMs > 2500L) {
                        lastGuardCheckMs = now
                        val liveSettings = settingsRepository.getCurrent()
                        DownloadNetworkProber.checkEnvironmentGuards(context, liveSettings, item.wifiOnly)?.let { reason ->
                            throw PauseForGuardException(reason)
                        }
                    }
                    val delta = (progress.downloadedBytes - lastBytes).coerceAtLeast(0L)
                    lastBytes = progress.downloadedBytes
                    progressTracker.recordNetworkBytes(item.id, delta)
                    progressTracker.updateNetworkProgress(
                        downloadId = item.id,
                        downloadedBytes = progress.downloadedBytes,
                        totalBytes = progress.estimatedTotalBytes,
                        detailText = if (progress.totalSegments > 0) {
                            "Segment ${progress.completedSegments}/${progress.totalSegments}"
                        } else {
                            "Downloading stream"
                        }
                    )
                    if (now - lastTime >= 750L || (progress.totalSegments > 0 && progress.completedSegments >= progress.totalSegments)) {
                        lastTime = now
                        downloadDao.updateProgress(
                            id = item.id,
                            downloadedBytes = progress.downloadedBytes,
                            totalBytes = progress.estimatedTotalBytes,
                            speed = progressTracker.getSpeedBps(item.id),
                            status = DownloadStatus.DOWNLOADING
                        )
                    }
                },
                onMuxing = {
                    progressTracker.updateFinalizationProgress(
                        downloadId = item.id,
                        stage = TransferStage.MERGING,
                        processedBytes = 0L,
                        totalBytes = lastBytes.coerceAtLeast(0L),
                        percent = 0,
                        detailText = "Merging"
                    )
                    downloadDao.updateStatus(item.id, DownloadStatus.MUXING, "Merging")
                },
                onStageProgress = { stage, processedBytes, totalBytes, percent ->
                    progressTracker.updateFinalizationProgress(
                        downloadId = item.id,
                        stage = stage,
                        processedBytes = processedBytes,
                        totalBytes = totalBytes,
                        percent = percent,
                        detailText = stage.label
                    )
                    val now = System.currentTimeMillis()
                    if (callerJob?.isActive != false && (stage.label != lastStageLabel || now - lastStageDbUpdateMs >= 750L)) {
                        lastStageLabel = stage.label
                        lastStageDbUpdateMs = now
                        val labelSnapshot = stage.label
                        scope.launch {
                            if (callerJob?.isActive != false && downloadDao.getById(item.id)?.status == DownloadStatus.MUXING) {
                                downloadDao.updateStatus(item.id, DownloadStatus.MUXING, labelSnapshot)
                            }
                        }
                    }
                },
                isCancelled = { callerJob?.isActive == false }
            )

            val latestFileName = downloadDao.getById(item.id)?.fileName ?: item.fileName
            val baseName = latestFileName.substringBeforeLast('.')
            val targetExt = muxResult.extension.ifBlank { if (muxResult.isMp4Container) (if (muxResult.isAudioOnly) "m4a" else "mp4") else "ts" }
            val resolvedName = if (baseName.isNotBlank()) "$baseName.$targetExt" else "$latestFileName.$targetExt"
            val adjustedItem = item.copy(fileName = resolvedName, mimeType = muxResult.mimeType)
            finalizeCompletedFile(adjustedItem, muxResult.file)
            hlsWorkDir.deleteRecursively()
        } catch (err: Throwable) {
            if (err is CancellationException || err is PauseForGuardException) throw err
            val msg = err.message.orEmpty()
            val isDiskFull = msg.contains("ENOSPC", ignoreCase = true) ||
                msg.contains("No space left", ignoreCase = true) ||
                msg.contains("Not enough storage", ignoreCase = true)
            val isPermanentHttp = isPermanentHttpErrorMessage(msg)
            if (!isDiskFull && !isPermanentHttp && settings.ffmpegEngineEnabled && FfmpegMediaEngine.isAvailable()) {
                executeFfmpegStreamDownload(item, headers, settings)
                hlsWorkDir.deleteRecursively()
            } else {
                throw err
            }
        } finally {
            activeLiveIds.remove(item.id)
            liveStopFlags.remove(item.id)
        }
    }

    private suspend fun executeDashDownload(
        item: DownloadEntity,
        headers: Map<String, String>,
        settings: UdmSettings,
        httpClient: OkHttpClient
    ) {
        val dashWorkDir = File(activeDir, "dash_${item.id}")
        val outputBase = File(activeDir, "${item.id}_dash_muxed.mp4")
        val stopFlag = AtomicBoolean(false)
        liveStopFlags[item.id] = stopFlag
        var lastBytes = item.downloadedBytes
        var lastTime = System.currentTimeMillis()
        var lastGuardCheckMs = System.currentTimeMillis()

        val audioOnly = settings.videoSiteMode.equals("Audio", ignoreCase = true)
        val callerJob = coroutineContext[Job]
        var lastStageDbUpdateMs = 0L
        var lastStageLabel = ""
        try {
            val muxResult = dashMuxer.downloadAndMux(
                mpdUrl = item.url,
                headers = headers,
                workDir = dashWorkDir,
                outputBaseFile = outputBase,
                preferredQuality = settings.videoSiteQuality,
                preferredLanguage = settings.subtitlesLanguage,
                concurrency = if (item.useAdvanceMethod) {
                    MediaMergeCoordinator.computeRecommendedStreamConcurrency(context, item.partsCount, hardMax = 6)
                } else 1,
                httpClient = httpClient,
                audioOnly = audioOnly,
                onLiveDetected = {
                    activeLiveIds.add(item.id)
                },
                shouldStopLive = { stopFlag.get() },
                onProgress = { progress ->
                    val now = System.currentTimeMillis()
                    if (now - lastGuardCheckMs > 2500L) {
                        lastGuardCheckMs = now
                        val liveSettings = settingsRepository.getCurrent()
                        DownloadNetworkProber.checkEnvironmentGuards(context, liveSettings, item.wifiOnly)?.let { reason ->
                            throw PauseForGuardException(reason)
                        }
                    }
                    val delta = (progress.downloadedBytes - lastBytes).coerceAtLeast(0L)
                    lastBytes = progress.downloadedBytes
                    progressTracker.recordNetworkBytes(item.id, delta)
                    progressTracker.updateNetworkProgress(
                        downloadId = item.id,
                        downloadedBytes = progress.downloadedBytes,
                        totalBytes = progress.estimatedTotalBytes,
                        detailText = if (progress.totalSegments > 0) {
                            "Segment ${progress.completedSegments}/${progress.totalSegments}"
                        } else {
                            "Downloading stream"
                        }
                    )
                    if (now - lastTime >= 750L || (progress.totalSegments > 0 && progress.completedSegments >= progress.totalSegments)) {
                        lastTime = now
                        downloadDao.updateProgress(
                            id = item.id,
                            downloadedBytes = progress.downloadedBytes,
                            totalBytes = progress.estimatedTotalBytes,
                            speed = progressTracker.getSpeedBps(item.id),
                            status = DownloadStatus.DOWNLOADING
                        )
                    }
                },
                onMuxing = {
                    progressTracker.updateFinalizationProgress(
                        downloadId = item.id,
                        stage = TransferStage.MERGING,
                        processedBytes = 0L,
                        totalBytes = lastBytes.coerceAtLeast(0L),
                        percent = 0,
                        detailText = "Merging"
                    )
                    downloadDao.updateStatus(item.id, DownloadStatus.MUXING, "Merging")
                },
                onStageProgress = { stage, processedBytes, totalBytes, percent ->
                    progressTracker.updateFinalizationProgress(
                        downloadId = item.id,
                        stage = stage,
                        processedBytes = processedBytes,
                        totalBytes = totalBytes,
                        percent = percent,
                        detailText = stage.label
                    )
                    val now = System.currentTimeMillis()
                    if (callerJob?.isActive != false && (stage.label != lastStageLabel || now - lastStageDbUpdateMs >= 750L)) {
                        lastStageLabel = stage.label
                        lastStageDbUpdateMs = now
                        val labelSnapshot = stage.label
                        scope.launch {
                            if (callerJob?.isActive != false && downloadDao.getById(item.id)?.status == DownloadStatus.MUXING) {
                                downloadDao.updateStatus(item.id, DownloadStatus.MUXING, labelSnapshot)
                            }
                        }
                    }
                },
                isCancelled = { callerJob?.isActive == false }
            )

            val latestFileName = downloadDao.getById(item.id)?.fileName ?: item.fileName
            val baseName = latestFileName.substringBeforeLast('.')
            val targetExt = muxResult.extension.ifBlank { "mp4" }
            val resolvedName = if (baseName.isNotBlank()) "$baseName.$targetExt" else "$latestFileName.$targetExt"
            val adjustedItem = item.copy(fileName = resolvedName, mimeType = muxResult.mimeType)
            finalizeCompletedFile(adjustedItem, muxResult.file)
            dashWorkDir.deleteRecursively()
        } catch (err: Throwable) {
            if (err is CancellationException || err is PauseForGuardException) throw err
            val msg = err.message.orEmpty()
            val isDiskFull = msg.contains("ENOSPC", ignoreCase = true) ||
                msg.contains("No space left", ignoreCase = true) ||
                msg.contains("Not enough storage", ignoreCase = true)
            val isPermanentHttp = isPermanentHttpErrorMessage(msg)
            if (!isDiskFull && !isPermanentHttp && settings.ffmpegEngineEnabled && FfmpegMediaEngine.isAvailable()) {
                executeFfmpegStreamDownload(item, headers, settings)
                dashWorkDir.deleteRecursively()
            } else {
                throw err
            }
        } finally {
            activeLiveIds.remove(item.id)
            liveStopFlags.remove(item.id)
        }
    }

    private suspend fun executeFfmpegStreamDownload(
        item: DownloadEntity,
        headers: Map<String, String>,
        settings: UdmSettings
    ) {
        if (!settings.ffmpegEngineEnabled) {
            throw IllegalStateException("Enable FFmpeg Engine in Settings to download this stream protocol.")
        }
        val audioOnly = settings.videoSiteMode.equals("Audio", ignoreCase = true)
        val desiredContainer = FfmpegMediaEngine.normalizeOutputContainer(
            item.outputContainer.ifBlank { settings.defaultRemuxContainer }
        ).ifBlank { if (audioOnly) "m4a" else "mkv" }
        val outputFile = File(activeDir, "${item.id}_ffmpeg.$desiredContainer")
        val stopFlag = AtomicBoolean(false)
        liveStopFlags[item.id] = stopFlag
        activeLiveIds.add(item.id)
        var lastBytes = 0L
        var lastTime = System.currentTimeMillis()
        var lastGuardCheckMs = System.currentTimeMillis()
        try {
            val result = FfmpegMediaEngine.recordStreamToFile(
                downloadId = item.id,
                url = item.url,
                headers = headers,
                outputFile = outputFile,
                outputContainer = desiredContainer,
                audioOnly = audioOnly,
                shouldStop = { stopFlag.get() },
                onProgress = { progress ->
                    val now = System.currentTimeMillis()
                    if (now - lastGuardCheckMs > 2500L) {
                        lastGuardCheckMs = now
                        val liveSettings = settingsRepository.getCurrent()
                        DownloadNetworkProber.checkEnvironmentGuards(context, liveSettings, item.wifiOnly)?.let { reason ->
                            stopFlag.set(true)
                            throw PauseForGuardException(reason)
                        }
                    }
                    val delta = (progress.outputBytes - lastBytes).coerceAtLeast(0L)
                    lastBytes = progress.outputBytes
                    progressTracker.recordNetworkBytes(item.id, delta)
                    progressTracker.updateNetworkProgress(
                        downloadId = item.id,
                        downloadedBytes = progress.outputBytes,
                        totalBytes = -1L,
                        detailText = "Recording stream"
                    )
                    if (now - lastTime >= 750L) {
                        lastTime = now
                        downloadDao.updateProgress(
                            id = item.id,
                            downloadedBytes = progress.outputBytes,
                            totalBytes = -1L,
                            speed = progressTracker.getSpeedBps(item.id),
                            status = DownloadStatus.DOWNLOADING
                        )
                    }
                }
            )
            if (!result.success) {
                throw IllegalStateException(result.errorMessage.ifBlank { "FFmpeg stream download failed." })
            }
            val latestFileName = downloadDao.getById(item.id)?.fileName ?: item.fileName
            val baseName = latestFileName.substringBeforeLast('.')
            val resolvedName = if (baseName.isNotBlank()) "$baseName.${result.extension}" else "$latestFileName.${result.extension}"
            finalizeCompletedFile(
                item.copy(fileName = resolvedName, mimeType = result.mimeType, outputContainer = result.extension),
                result.outputFile
            )
        } finally {
            activeLiveIds.remove(item.id)
            liveStopFlags.remove(item.id)
        }
    }

    private suspend fun hasCompleteLocalDataForAssembly(item: DownloadEntity): Boolean {
        if (item.totalBytes <= 0L) return false
        val partFile = File(activeDir, "${item.id}.part")
        if (partFile.exists() && partFile.isFile && partFile.canRead() && partFile.length() == item.totalBytes) {
            return true
        }
        val partsDir = DownloadPartStore.partsDirFor(activeDir, item.id)
        if (!partsDir.exists()) return false
        val loadedManifest = DownloadPartStore.loadManifestWithChecksums(partsDir, item.id, item.totalBytes)
        val dbChunks = downloadDao.getChunks(item.id)
        val candidateChunks = when {
            DownloadPartStore.isValidPartition(dbChunks, item.totalBytes) -> dbChunks
            loadedManifest != null -> loadedManifest.chunks
            else -> emptyList()
        }
        if (candidateChunks.isEmpty()) return false
        return DownloadPartStore.inspectPartsForAssembly(
            partsDir = partsDir,
            chunks = candidateChunks,
            totalBytes = item.totalBytes,
            checksums = loadedManifest?.checksums.orEmpty(),
            verifyChecksums = false
        ).isReady
    }

    private suspend fun executeHttpDownload(
        item: DownloadEntity,
        headers: Map<String, String>,
        settings: UdmSettings,
        httpClient: OkHttpClient
    ) {
        val partsDirPre = DownloadPartStore.partsDirFor(activeDir, item.id)
        val partFilePre = File(activeDir, "${item.id}.part")

        // R4 Fast-Path 1: Already-assembled local file matches expected size — finalize locally with ZERO HTTP requests.
        if (item.totalBytes > 0L && partFilePre.exists() && partFilePre.isFile && partFilePre.canRead() &&
            partFilePre.length() == item.totalBytes
        ) {
            if (item.expectedChecksum.isNotBlank()) {
                val sha = DownloadHelpers.computeSha256(partFilePre)
                if (!sha.equals(item.expectedChecksum.trim(), ignoreCase = true)) {
                    throw DownloadAssemblyException(
                        "Assembled file checksum mismatch. File preserved — tap Redownload or verify source."
                    )
                }
            }
            if (!StreamContainerMuxer.isPlausibleMediaOutput(partFilePre, item.fileName)) {
                throw DownloadAssemblyException(
                    "Assembled file appears invalid or is an HTML error page instead of media."
                )
            }
            val latestName = downloadDao.getById(item.id)?.fileName ?: item.fileName
            finalizeCompletedFile(
                item.copy(fileName = latestName, mimeType = guessMimeType(latestName)),
                partFilePre
            )
            return
        }

        // R4 Fast-Path 2: ALL part files are already complete & verified on disk — assemble & finalize locally with ZERO HTTP requests.
        if (item.totalBytes > 0L && partsDirPre.exists()) {
            val loadedManifest = DownloadPartStore.loadManifestWithChecksums(partsDirPre, item.id, item.totalBytes)
            val preChunksDb = downloadDao.getChunks(item.id)
            val candidateChunks = when {
                DownloadPartStore.isValidPartition(preChunksDb, item.totalBytes) -> preChunksDb
                loadedManifest != null -> loadedManifest.chunks
                else -> emptyList()
            }
            val candidateChecksums = loadedManifest?.checksums.orEmpty()
            if (candidateChunks.isNotEmpty()) {
                val preInspection = DownloadPartStore.inspectPartsForAssembly(
                    partsDir = partsDirPre,
                    chunks = candidateChunks,
                    totalBytes = item.totalBytes,
                    checksums = candidateChecksums
                )
                if (preInspection.isReady) {
                    val job = coroutineContext[Job]
                    timerStore.startOrResumeAssembly(item.id)
                    var currentStage = TransferStage.ASSEMBLING
                    var currentDetail = "Assembling parts"
                    var lastWrittenBytes = 0L
                    progressTracker.updateFinalizationProgress(
                        downloadId = item.id,
                        stage = TransferStage.ASSEMBLING,
                        processedBytes = 0L,
                        totalBytes = item.totalBytes,
                        percent = 0,
                        detailText = currentDetail
                    )
                    downloadDao.updateStatus(item.id, DownloadStatus.MUXING, "Assembling parts")
                    val assemblyResult = DownloadPartStore.assemblePartsDetailed(
                        partsDir = partsDirPre,
                        chunks = candidateChunks,
                        totalBytes = item.totalBytes,
                        destinationFile = partFilePre,
                        checksums = candidateChecksums,
                        expectedOutputChecksum = item.expectedChecksum,
                        skipPreValidationChecksums = true,
                        allowSinglePartMove = true,
                        onStage = { stage, detail ->
                            currentStage = stage
                            currentDetail = detail
                            val pct = if (item.totalBytes > 0L) ((lastWrittenBytes * 100L) / item.totalBytes).toInt().coerceIn(0, 99) else null
                            progressTracker.updateFinalizationProgress(
                                downloadId = item.id,
                                stage = stage,
                                processedBytes = lastWrittenBytes,
                                totalBytes = item.totalBytes,
                                percent = pct,
                                detailText = detail
                            )
                        },
                        onProgress = { written, total ->
                            lastWrittenBytes = written
                            val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 99) else null
                            progressTracker.updateFinalizationProgress(
                                downloadId = item.id,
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
                    android.util.Log.i(
                        "DownloadEngine",
                        "Fast-path assembly for ${item.id} ok=${assemblyResult.success} type=${assemblyResult.errorType} " +
                            "directMove=${assemblyResult.usedDirectSinglePartMove} " +
                            "validateMs=${assemblyResult.timings.validateMs} mergeMs=${assemblyResult.timings.mergeMs} " +
                            "flushMs=${assemblyResult.timings.flushSyncMs} checksumMs=${assemblyResult.timings.checksumMs} " +
                            "replaceMs=${assemblyResult.timings.replaceMs} totalMs=${assemblyResult.timings.totalMs}"
                    )
                    if (!assemblyResult.success) {
                        progressTracker.clearItem(item.id)
                        val partLabel = DownloadPartStore.formatPartCountLabel(preInspection.validParts, preInspection.totalParts)
                        throw DownloadAssemblyException(
                            message = "${assemblyResult.errorMessage} ($partLabel preserved — tap Resume to retry assembly.)",
                            missingOrInvalidParts = assemblyResult.affectedPartIndexes
                        )
                    }
                    val latestName = downloadDao.getById(item.id)?.fileName ?: item.fileName
                    finalizeCompletedFile(
                        item = item.copy(fileName = latestName, mimeType = guessMimeType(latestName)),
                        sourcePartFile = partFilePre,
                        precomputedSha256 = assemblyResult.outputSha256
                    )
                    return
                }
            }
        }

        val hasAnySavedPre = (partFilePre.exists() && partFilePre.length() > 0L) ||
            (partsDirPre.exists() && (partsDirPre.listFiles()?.any { it.isFile && it.name.endsWith(".bin") && it.length() > 0L } == true))
        val probe = DownloadNetworkProber.probeServer(
            url = item.url,
            headers = headers,
            httpClient = httpClient,
            parentJob = coroutineContext[Job],
            allowPlainGetFallbackOn403 = !hasAnySavedPre
        )
        val totalBytes = if (probe.contentLength > 0L) probe.contentLength else item.totalBytes
        val supportsRange = probe.acceptRanges && totalBytes > 256L * 1024L && item.useAdvanceMethod
        val probedContentType = probe.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?.substringBefore(';')
            ?.trim()
            .orEmpty()
        var resolvedName = if (probe.suggestedName != null && (item.fileName.startsWith("download_") || item.fileName == "download.bin" || item.fileName.endsWith(".bin", ignoreCase = true))) {
            if (settings.assistantEnabled) cleanSmartFileName(probe.suggestedName) else sanitizeFileName(probe.suggestedName)
        } else {
            item.fileName
        }
        if (resolvedName.endsWith(".bin", ignoreCase = true) || !resolvedName.contains('.')) {
            val inferredExt = DownloadHelpers.guessExtensionForMime(probedContentType)
            if (!inferredExt.isNullOrBlank()) {
                val base = resolvedName.substringBeforeLast('.').ifBlank { "media_${System.currentTimeMillis() % 100000}" }
                resolvedName = sanitizeFileName("$base.$inferredExt")
            }
        }

        val partsDir = DownloadPartStore.partsDirFor(activeDir, item.id)
        val partFile = File(activeDir, "${item.id}.part")
        val existingChunksRaw = downloadDao.getChunks(item.id)
        val existingChunks = if (partsDir.exists() && totalBytes > 0L &&
            (existingChunksRaw.isEmpty() || !DownloadPartStore.isValidPartition(existingChunksRaw, totalBytes))
        ) {
            val manifest = DownloadPartStore.loadManifest(partsDir, item.id, totalBytes)
            if (manifest != null) {
                android.util.Log.w("DownloadEngine", "Recovered chunk metadata from parts.json for ${item.id}")
                val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, manifest)
                if (existingChunksRaw.isNotEmpty()) downloadDao.deleteChunks(item.id)
                downloadDao.upsertChunks(reconciled)
                DownloadPartStore.saveManifest(partsDir, item.id, totalBytes, reconciled)
                reconciled
            } else {
                existingChunksRaw
            }
        } else {
            existingChunksRaw
        }
        val savedPartBytesFromChunks = if (partsDir.exists() && existingChunks.isNotEmpty()) {
            DownloadPartStore.totalBytesOnDisk(partsDir, existingChunks)
        } else 0L
        val rawPartDirBytes = if (partsDir.exists()) {
            partsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".bin") }?.sumOf { it.length().coerceAtLeast(0L) } ?: 0L
        } else 0L
        val savedPartBytes = maxOf(savedPartBytesFromChunks, rawPartDirBytes)
        val hasSavedSinglePart = partFile.exists() && partFile.length() > 0L
        val hasSavedDiskBytes = savedPartBytes > 0L || hasSavedSinglePart

        if (probe.probeFailed && (probe.httpCode == 401 || probe.httpCode == 403 || probe.httpCode == 410)) {
            val savedBytesMax = maxOf(savedPartBytes, if (hasSavedSinglePart) partFile.length() else 0L)
            val partNote = if (existingChunks.isNotEmpty() && totalBytes > 0L) {
                val insp = DownloadPartStore.inspectPartsForAssembly(partsDir, existingChunks, totalBytes)
                " (${insp.validParts}/${insp.totalParts} parts complete)"
            } else ""
            val msg = probe.accessDiagnosis?.let { diag ->
                val base = if (savedBytesMax > 0L && !diag.userMessage.contains("preserved", ignoreCase = true)) {
                    "${diag.userMessage} Existing ${savedBytesMax / 1024L} KB preserved."
                } else {
                    diag.userMessage
                }
                "$base$partNote"
            } ?: run {
                val preservedNote = if (savedBytesMax > 0L) " Existing ${savedBytesMax / 1024L} KB preserved$partNote — tap Refresh link to resume." else " Tap Refresh link to update the URL."
                "Access denied by server (HTTP ${probe.httpCode}).$preservedNote"
            }
            throw DownloadHttpException(httpCode = probe.httpCode, message = msg)
        }
        if (probe.probeFailed && probe.httpCode == 404) {
            val savedKb = maxOf(savedPartBytes, if (hasSavedSinglePart) partFile.length() else 0L) / 1024L
            val preservedNote = if (savedKb > 0L) " Existing $savedKb KB preserved." else ""
            throw IllegalStateException("File not found (HTTP 404).$preservedNote")
        }

        if (savedPartBytes > 0L && !hasSavedSinglePart) {
            if (probe.probeFailed) {
                val codeInfo = if (probe.httpCode > 0) " (HTTP ${probe.httpCode})" else ""
                throw IllegalStateException("Could not verify server on resume$codeInfo. Existing ${savedPartBytes / 1024} KB preserved — tap Resume to retry.")
            }
            if (!supportsRange || totalBytes <= 0L) {
                throw IllegalStateException("Server did not confirm byte-range resume. Existing ${savedPartBytes / 1024} KB preserved — tap Resume to retry or Redownload to restart.")
            }
        }

        if (hasSavedDiskBytes) {
            if (item.totalBytes > 0L && probe.contentLength > 0L && item.totalBytes != probe.contentLength) {
                throw IllegalStateException("File size changed on server. Existing data preserved — tap Redownload to restart.")
            }
            val oldStrongEtag = DownloadHelpers.isStrongEtag(item.etag)
            val newStrongEtag = DownloadHelpers.isStrongEtag(probe.etag)
            if (oldStrongEtag && newStrongEtag && item.etag.trim() != probe.etag.trim()) {
                throw IllegalStateException("File changed on server (ETag mismatch). Existing data preserved — tap Redownload to restart.")
            }
            if (!oldStrongEtag && !newStrongEtag &&
                item.lastModified.isNotBlank() && probe.lastModified.isNotBlank() &&
                item.lastModified.trim() != probe.lastModified.trim()
            ) {
                throw IllegalStateException("File changed on server (Last-Modified mismatch). Existing data preserved — tap Redownload to restart.")
            }
        }

        val resolvedFolder = resolveCategorizedFolder(item.saveFolder, resolvedName, item.isHls)
        val effectiveParts = if (supportsRange) {
            val cappedRequested = MediaMergeCoordinator.computeRecommendedHttpPartCap(context, item.partsCount)
            DownloadPartStore.computeAdaptivePartCount(totalBytes, cappedRequested)
        } else {
            1
        }
        val persistedEtag = probe.etag.ifBlank { item.etag }
        val persistedLastModified = probe.lastModified.ifBlank { item.lastModified }

        val remainingBytes = if (totalBytes > 0L) {
            val existingDisk = maxOf(savedPartBytes, if (hasSavedSinglePart) partFile.length() else 0L)
            (totalBytes - existingDisk).coerceAtLeast(0L)
        } else {
            0L
        }
        val usableBytes = activeDir.usableSpace
        if (totalBytes > 0L) {
            val mountsText = runCatching { File("/proc/self/mounts").readText() }.getOrDefault("")
            val isFatTarget = Admission.cardIsFat(activeDir.absolutePath, mountsText)
            if (Admission.tooBigForCard(totalBytes, isFatTarget)) {
                throw IllegalStateException("File exceeds the 4 GB FAT32 storage limit on this card. Existing data preserved.")
            }
            if (usableBytes > 0L && remainingBytes > 0L) {
                val allOthers = runCatching { downloadDao.getAllOnce() }.getOrDefault(emptyList())
                val pendingOtherBytes = allOthers.filter { it.id != item.id }.sumOf { other ->
                    val state = when (other.status) {
                        DownloadStatus.QUEUED -> "queued"
                        DownloadStatus.DOWNLOADING, DownloadStatus.MUXING -> "downloading"
                        DownloadStatus.PAUSED -> "paused"
                        DownloadStatus.ERROR -> "error"
                        DownloadStatus.FINISHED -> "finished"
                    }
                    Admission.downloadNeed(
                        state = state,
                        size = other.totalBytes.takeIf { it > 0L },
                        downloaded = other.downloadedBytes,
                        errorCode = null,
                        httpStatus = null,
                        pausedBy = if (other.status == DownloadStatus.PAUSED) Admission.PAUSED_BY_USER else null
                    )
                }
                val admission = Admission.admit(
                    freeBytes = usableBytes,
                    pendingNeed = pendingOtherBytes,
                    stagingFactor = 1,
                    selectionBytes = remainingBytes
                )
                if (admission.result == Admission.Result.DoesntFit) {
                    val needMb = (admission.need + Admission.RESERVE_BYTES) / (1024L * 1024L)
                    val availMb = usableBytes / (1024L * 1024L)
                    throw IllegalStateException("Not enough storage space (need ${needMb} MB, ${availMb} MB available). Existing data preserved.")
                }
            }
        }

        val updatedItem = item.copy(
            fileName = resolvedName,
            mimeType = guessMimeType(resolvedName),
            saveFolder = resolvedFolder,
            totalBytes = totalBytes,
            supportsRange = supportsRange,
            etag = persistedEtag,
            lastModified = persistedLastModified,
            partsCount = if (existingChunks.isNotEmpty()) existingChunks.size.coerceIn(1, DownloadPartStore.MAX_TOTAL_PARTS) else effectiveParts,
            status = DownloadStatus.DOWNLOADING
        )
        downloadDao.upsert(updatedItem)

        val effectiveRetry = item.autoRetryOverride && settings.autoRetry
        val bufferBytes = (settings.chunksPerPart.coerceIn(1, 16) * 8 * 1024).coerceIn(16384, 131072)

        if (supportsRange && totalBytes > 0L && (!partFile.exists() || partFile.length() == 0L || existingChunks.isNotEmpty())) {
            try {
                downloadMultiPart(
                    downloadId = item.id,
                    url = item.url,
                    headers = headers,
                    etag = persistedEtag,
                    lastModified = persistedLastModified,
                    partsDir = partsDir,
                    assembledFile = partFile,
                    totalBytes = totalBytes,
                    partsCount = effectiveParts,
                    bufferBytes = bufferBytes,
                    wifiOnly = item.wifiOnly,
                    autoRetry = effectiveRetry,
                    httpClient = httpClient
                )
            } catch (_: RangeNotSupportedException) {
                val savedChunks = downloadDao.getChunks(item.id)
                val totalOnDisk = DownloadPartStore.totalBytesOnDisk(partsDir, savedChunks)
                val contiguousPrefix = DownloadPartStore.extractContiguousPrefixToFile(
                    partsDir = partsDir,
                    chunks = savedChunks,
                    singleStreamPartFile = partFile
                )
                if (totalOnDisk > 0L && contiguousPrefix <= 0L) {
                    throw IllegalStateException("Server does not support multipart byte ranges. Existing ${totalOnDisk / 1024} KB preserved — tap Resume or Redownload.")
                }
                downloadDao.deleteChunks(item.id)
                DownloadPartStore.deletePartsDir(activeDir, item.id)
                if (contiguousPrefix > 0L) {
                    throw IllegalStateException("Server stopped supporting byte ranges. Preserved ${contiguousPrefix / 1024} KB — tap Resume or Redownload.")
                }
                com.example.network.HttpCompatibility.logSafePartEvent(
                    url = item.url,
                    partIndex = 0,
                    totalParts = effectiveParts,
                    requestedRange = "single-stream-fallback",
                    status = 200,
                    multipartMode = false,
                    note = "switching_to_single_stream"
                )
                downloadDao.updateStatus(
                    item.id,
                    DownloadStatus.DOWNLOADING,
                    "Server does not support multipart downloads. Switching to single-stream mode."
                )
                downloadSingleStream(
                    downloadId = item.id,
                    url = item.url,
                    headers = headers,
                    etag = persistedEtag,
                    lastModified = persistedLastModified,
                    partFile = partFile,
                    knownTotal = totalBytes,
                    acceptRanges = false,
                    bufferBytes = bufferBytes,
                    wifiOnly = item.wifiOnly,
                    autoRetry = effectiveRetry,
                    httpClient = httpClient
                )
            } catch (he: DownloadHttpException) {
                val savedChunks = downloadDao.getChunks(item.id)
                val totalOnDisk = DownloadPartStore.totalBytesOnDisk(partsDir, savedChunks)
                val canFallbackSingleStream = totalOnDisk == 0L &&
                    he.httpCode == 403 &&
                    (he.accessCategory == com.example.network.HttpCompatibility.HttpAccessCategory.RANGE_NOT_ALLOWED ||
                        he.accessCategory == com.example.network.HttpCompatibility.HttpAccessCategory.CONCURRENT_LIMIT)
                if (!canFallbackSingleStream) throw he
                downloadDao.deleteChunks(item.id)
                DownloadPartStore.deletePartsDir(activeDir, item.id)
                com.example.network.HttpCompatibility.logSafePartEvent(
                    url = item.url,
                    partIndex = he.partIndex ?: 0,
                    totalParts = effectiveParts,
                    requestedRange = "single-stream-fallback",
                    status = he.httpCode,
                    multipartMode = false,
                    note = "fallback_after_${he.accessCategory}"
                )
                downloadDao.updateStatus(
                    item.id,
                    DownloadStatus.DOWNLOADING,
                    "Multipart blocked (HTTP 403). Switching to single-stream mode."
                )
                downloadSingleStream(
                    downloadId = item.id,
                    url = item.url,
                    headers = headers,
                    etag = persistedEtag,
                    lastModified = persistedLastModified,
                    partFile = partFile,
                    knownTotal = totalBytes,
                    acceptRanges = false,
                    bufferBytes = bufferBytes,
                    wifiOnly = item.wifiOnly,
                    autoRetry = effectiveRetry,
                    httpClient = httpClient
                )
            }
        } else {
            downloadSingleStream(
                downloadId = item.id,
                url = item.url,
                headers = headers,
                etag = persistedEtag,
                lastModified = persistedLastModified,
                partFile = partFile,
                knownTotal = totalBytes,
                acceptRanges = probe.acceptRanges,
                bufferBytes = bufferBytes,
                wifiOnly = item.wifiOnly,
                autoRetry = effectiveRetry,
                httpClient = httpClient
            )
        }

        coroutineContext.ensureActive()
        val latestHttpName = downloadDao.getById(updatedItem.id)?.fileName ?: updatedItem.fileName
        finalizeCompletedFile(
            updatedItem.copy(fileName = latestHttpName, mimeType = guessMimeType(latestHttpName)),
            partFile
        )
    }

    internal suspend fun downloadMultiPart(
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
    ) = transferRunner.downloadMultiPart(
        downloadId = downloadId,
        url = url,
        headers = headers,
        etag = etag,
        lastModified = lastModified,
        partsDir = partsDir,
        assembledFile = assembledFile,
        totalBytes = totalBytes,
        partsCount = partsCount,
        bufferBytes = bufferBytes,
        wifiOnly = wifiOnly,
        autoRetry = autoRetry,
        httpClient = httpClient
    )

    internal suspend fun downloadSingleStream(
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
    ) = transferRunner.downloadSingleStream(
        downloadId = downloadId,
        url = url,
        headers = headers,
        etag = etag,
        lastModified = lastModified,
        partFile = partFile,
        knownTotal = knownTotal,
        acceptRanges = acceptRanges,
        bufferBytes = bufferBytes,
        wifiOnly = wifiOnly,
        autoRetry = autoRetry,
        httpClient = httpClient
    )

    fun getTimerSnapshot(id: String): DownloadTimerStore.TimerSnapshot? = timerStore.snapshot(id)

    private suspend fun finalizeCompletedFile(
        item: DownloadEntity,
        sourcePartFile: File,
        precomputedSha256: String = ""
    ) = finalizer.finalizeCompletedFile(item, sourcePartFile, precomputedSha256)

    private fun tryMaglevStreamLinkRefresh(
        item: DownloadEntity,
        currentHeaders: Map<String, String>
    ): Pair<String, Map<String, String>>? {
        val referer = currentHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value
            ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: item.pageUrl
        val ua = currentHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty()
        val cookie = currentHeaders.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
            ?.takeIf { it.isNotBlank() }
            ?: runCatching {
                DownloadCookies.readEntries(listOf(referer), item.pageUrl)?.joinToString("; ") { it.cookie }
            }.getOrNull()?.takeIf { it.isNotBlank() }
        val result = runCatching {
            StreamLinkRefresh.resolve(
                frameUrl = referer,
                foundUrl = item.url,
                userAgent = ua,
                cookie = cookie,
                referer = item.pageUrl,
                timeoutMs = StreamLinkRefresh.MIN_READ_MS.toLong()
            )
        }.getOrNull() ?: return null
        if (result["ok"] != true) return null
        val freshUrl = (result["url"] as? String)?.trim()?.takeIf { DownloadHelpers.isSupportedDownloadUrl(it) }
            ?: return null
        val freshUa = (result["userAgent"] as? String)?.trim().orEmpty()
        val updatedHeaders = LinkedHashMap<String, String>(currentHeaders)
        if (freshUa.isNotBlank()) {
            updatedHeaders.keys.removeAll { it.equals("User-Agent", ignoreCase = true) }
            updatedHeaders["User-Agent"] = freshUa
        }
        val mergedWithCookies = com.example.network.HttpCompatibility.mergeLiveCookiesForUrl(freshUrl, updatedHeaders)
        return freshUrl to mergedWithCookies
    }

    fun isCurrentlyOnMeteredNetwork(): Boolean = DownloadNetworkProber.isCurrentlyOnMeteredNetwork(context)

    private fun syncForegroundService() {
        val hasActive = activeJobs.any { it.value.isActive }
        val intent = Intent(context, DownloadForegroundService::class.java)
        if (hasActive) {
            intent.action = DownloadForegroundService.ACTION_START
            runCatching { ContextCompat.startForegroundService(context, intent) }
        } else {
            runCatching { context.stopService(intent) }
        }
    }

    fun openFileIntent(item: DownloadEntity): Intent? = mediaStore.openFileIntent(item)

    fun shareFileIntent(item: DownloadEntity): Intent? = mediaStore.shareFileIntent(item)

    fun openFolderIntent(item: DownloadEntity): Intent = mediaStore.openFolderIntent(item)

    companion object {
        fun sanitizeFileName(name: String): String = DownloadHelpers.sanitizeFileName(name)
        fun cleanSmartFileName(raw: String): String = DownloadHelpers.cleanSmartFileName(raw)
        fun resolveCategoryForFile(fileName: String, isHls: Boolean = false): String =
            DownloadHelpers.resolveCategoryForFile(fileName, isHls)
        fun resolveCategorizedFolder(requestedFolder: String, fileName: String, isHls: Boolean = false): String =
            DownloadHelpers.resolveCategorizedFolder(requestedFolder, fileName, isHls)
        fun normalizeDisplayFolder(raw: String): String = DownloadHelpers.normalizeDisplayFolder(raw)
        fun toMediaStoreRelativeSubfolder(folder: String): String =
            DownloadHelpers.toMediaStoreRelativeSubfolder(folder)
        fun inferFileName(url: String, isHls: Boolean, pageUrl: String = "", titleHint: String = ""): String =
            DownloadHelpers.inferFileName(url, isHls, pageUrl, titleHint)
        fun guessMimeType(fileName: String): String = DownloadHelpers.guessMimeType(fileName)
        fun encodeHeaders(headers: Map<String, String>): String = DownloadHelpers.encodeHeaders(headers)
        fun decodeHeaders(json: String): Map<String, String> = DownloadHelpers.decodeHeaders(json)
    }
}
