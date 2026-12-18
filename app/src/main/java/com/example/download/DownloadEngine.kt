package com.example.download

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.browser.MediaExtractorEngine
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.SettingsRepository
import com.example.data.preferences.UdmSettings
import com.example.network.CloudflareDohDns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.ArrayDeque
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class DownloadRequestOptions(
    val url: String,
    val fileName: String? = null,
    val pageUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val isHls: Boolean = false,
    val customParts: Int? = null,
    val customFolder: String? = null,
    val wifiOnly: Boolean = false,
    val retry: Boolean = true,
    val useProxy: Boolean = false,
    val proxyHost: String = "",
    val proxyPort: Int = 8080,
    val hiddenFile: Boolean = false,
    val useAdvanceMethod: Boolean = true,
    val startImmediately: Boolean = true,
    val useSystemDownloadManager: Boolean = false,
    val knownSizeBytes: Long = -1L
)

data class DownloadMetadataProbe(
    val contentLength: Long,
    val acceptRanges: Boolean,
    val etag: String,
    val suggestedName: String?,
    val isHls: Boolean,
    val responseHeaders: Map<String, String> = emptyMap()
)

class PauseForGuardException(val reason: String) : CancellationException(reason)

class RangeNotSupportedException : IllegalStateException("Server did not honor byte range")

class DownloadEngine(
    private val context: Context,
    private val downloadDao: DownloadDao,
    private val settingsRepository: SettingsRepository,
    private val clientProvider: () -> OkHttpClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hlsMuxer = HlsMuxer(clientProvider)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val autoPausedForNetwork = ConcurrentHashMap.newKeySet<String>()
    private val queueMutex = Mutex()
    private val downloadDispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 32
    }
    @Volatile
    private var cachedDownloadClient: OkHttpClient? = null
    @Volatile
    private var cachedBaseClientRef: OkHttpClient? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var powerReceiver: BroadcastReceiver? = null
    private var scheduleWatcherJob: Job? = null

    val downloadsFlow: Flow<List<DownloadEntity>> = downloadDao.observeAll()

    fun observeChunks(downloadId: String): Flow<List<DownloadChunkEntity>> =
        downloadDao.observeChunks(downloadId)

    init {
        scope.launch {
            recoverInterruptedDownloads()
            ensureScheduleWatcherIfNeeded()
        }
        registerNetworkCallback()
        registerPowerReceiver()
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
                        if (!isAnyNetworkConnected()) {
                            pauseActiveForNetworkLoss()
                        }
                    }
                }

                override fun onAvailable(network: Network) {
                    scope.launch {
                        delay(900L)
                        if (isAnyNetworkConnected()) {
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
                val all = runCatching { downloadDao.getAllOnce() }.getOrDefault(emptyList())
                val hasScheduledPaused = all.any {
                    it.status == DownloadStatus.PAUSED &&
                        it.errorMessage.startsWith("Scheduled for", ignoreCase = true)
                }
                if (!hasScheduledPaused) break
                val settings = settingsRepository.getCurrent()
                if (!settings.schedulingEnabled ||
                    isWithinSchedule(settings.scheduleStartTime, settings.scheduleEndTime)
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
        val all = runCatching { downloadDao.getAllOnce() }.getOrDefault(emptyList())
        var resumedAny = false
        for (item in all) {
            if (item.status != DownloadStatus.PAUSED) continue
            val isGuardPause = item.errorMessage.startsWith("Waiting for ", ignoreCase = true) ||
                item.errorMessage.startsWith("Scheduled for", ignoreCase = true) ||
                item.errorMessage.startsWith("Paused: battery below", ignoreCase = true)
            if (!isGuardPause) continue
            if (checkEnvironmentGuards(settings, item.wifiOnly) == null) {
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
    }

    private fun isAnyNetworkConnected(): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    private suspend fun pauseActiveForNetworkLoss() {
        val runningIds = activeJobs.keys.toList()
        for (id in runningIds) {
            val item = downloadDao.getById(id) ?: continue
            if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED) {
                autoPausedForNetwork.add(id)
                activeJobs.remove(id)?.cancel()
                downloadDao.updateStatus(id, DownloadStatus.PAUSED, "No internet — paused (will auto-resume)")
                flushPersistedByteProgress(id)
            }
        }
        syncForegroundService()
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

    private fun sanitizeHeaders(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val blocked = setOf(
            "host", "range", "if-range", "if-modified-since", "if-none-match",
            "accept-encoding", "content-length", "connection", "upgrade",
            "transfer-encoding", "keep-alive", "te", "trailer"
        )
        val cleaned = buildMap {
            raw.forEach { (k, v) ->
                val low = k.trim().lowercase()
                if (v.isNotBlank() && low !in blocked && !low.startsWith("sec-fetch-")) {
                    put(k.trim(), v.trim())
                }
            }
        }.toMutableMap()
        val hasOrigin = cleaned.keys.any { it.equals("Origin", ignoreCase = true) }
        if (!hasOrigin) {
            val ref = cleaned.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
            deriveOrigin(ref)?.let { cleaned["Origin"] = it }
        }
        return cleaned
    }

    private fun deriveOrigin(url: String): String? {
        if (url.isBlank()) return null
        return runCatching {
            val uri = URI(url.trim())
            val scheme = uri.scheme?.lowercase() ?: return@runCatching null
            if (scheme != "http" && scheme != "https") return@runCatching null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val portPart = if (uri.port > 0 &&
                !((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80))
            ) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        }.getOrNull()
    }

    private fun buildSystemDnsClient(base: OkHttpClient): OkHttpClient =
        base.newBuilder().dns(Dns.SYSTEM).retryOnConnectionFailure(true).build()

    private fun isConnectOrDnsFailure(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is ConnectException || cur is UnknownHostException || cur is NoRouteToHostException) {
                return true
            }
            val msg = cur.message.orEmpty()
            if (msg.contains("Failed to connect", ignoreCase = true) ||
                msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("Network is unreachable", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun bypassDohForUrl(client: OkHttpClient, url: String) {
        val doh = client.dns as? CloudflareDohDns ?: return
        val host = runCatching { URI(url).host }.getOrNull() ?: return
        doh.invalidateAndBypassHost(host)
    }

    private suspend fun recoverInterruptedDownloads() {
        // Remove orphaned temporary assembly/prefix files left by a sudden process kill
        activeDir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".assembling") || f.name.endsWith(".prefix"))) {
                runCatching { f.delete() }
            }
        }
        val all = runCatching { downloadDao.getAllOnce() }.getOrDefault(emptyList())
        var hasQueued = false
        for (item in all) {
            when (item.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.MUXING -> {
                    flushPersistedByteProgress(item.id)
                    downloadDao.updateStatus(item.id, DownloadStatus.PAUSED, "Interrupted — tap Resume")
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

    private val activeDir: File
        get() = File(context.filesDir, "udm_active").apply { if (!exists()) mkdirs() }

    private val hiddenDownloadsDir: File
        get() = File(context.filesDir, "udm_hidden").apply { if (!exists()) mkdirs() }

    private val fallbackDownloadsDir: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "UDM")
            .apply { if (!exists()) mkdirs() }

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

    fun startNewDownload(options: DownloadRequestOptions) {
        if (options.useSystemDownloadManager) {
            enqueueSystemDownloadManager(options)
            return
        }
        scope.launch {
            val settings = settingsRepository.getCurrent()
            val id = "dl_${UUID.randomUUID().toString().take(8)}"
            val hlsFlag = options.isHls || options.url.lowercase().substringBefore('?').endsWith(".m3u8")
            val rawName = options.fileName?.takeIf { it.isNotBlank() } ?: inferFileName(options.url, hlsFlag)
            val safeName = if (settings.assistantEnabled) cleanSmartFileName(rawName) else sanitizeFileName(rawName)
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
            val entity = DownloadEntity(
                id = id,
                fileName = safeName,
                url = options.url.trim(),
                pageUrl = options.pageUrl,
                headersJson = encodeHeaders(options.headers),
                mimeType = guessMimeType(safeName),
                isHls = hlsFlag,
                totalBytes = options.knownSizeBytes,
                status = if (options.startImmediately) DownloadStatus.QUEUED else DownloadStatus.PAUSED,
                saveFolder = resolvedFolder,
                partsCount = resolvedParts,
                wifiOnly = options.wifiOnly,
                autoRetryOverride = options.retry,
                hiddenFile = options.hiddenFile,
                useAdvanceMethod = options.useAdvanceMethod,
                proxyHost = if (options.useProxy) options.proxyHost.trim() else "",
                proxyPort = if (options.useProxy) options.proxyPort.coerceIn(1, 65535) else 0
            )
            downloadDao.upsert(entity)
            if (options.startImmediately) {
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
        val safeHeaders = sanitizeHeaders(headers)
        val cleanLower = url.lowercase().substringBefore('?')
        val isHlsUrl = cleanLower.endsWith(".m3u8")
        if (isHlsUrl) {
            val hlsProbe = probeHlsMetadata(url, safeHeaders, client)
                ?: if (proxyHost.isBlank() && client.dns is CloudflareDohDns) {
                    bypassDohForUrl(client, url)
                    probeHlsMetadata(url, safeHeaders, buildSystemDnsClient(client))
                } else null
            if (hlsProbe != null && hlsProbe.contentLength > 0L) {
                return@withContext hlsProbe
            }
        }
        var probe = probeServer(url, safeHeaders, client)
        if (probe.contentLength <= 0L && probe.responseHeaders.isEmpty() &&
            proxyHost.isBlank() && client.dns is CloudflareDohDns
        ) {
            bypassDohForUrl(client, url)
            probe = probeServer(url, safeHeaders, buildSystemDnsClient(client))
        }
        val ctype = probe.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value?.lowercase().orEmpty()
        val isHls = isHlsUrl || ctype.contains("mpegurl")
        if (isHls && probe.contentLength <= 0L) {
            val hlsProbe = probeHlsMetadata(url, safeHeaders, client)
            if (hlsProbe != null) {
                return@withContext hlsProbe
            }
        }
        DownloadMetadataProbe(
            contentLength = probe.contentLength,
            acceptRanges = probe.acceptRanges,
            etag = probe.etag,
            suggestedName = probe.suggestedName,
            isHls = isHls,
            responseHeaders = probe.responseHeaders
        )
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
        return runCatching {
            val raw = proxyHost.trim()
            val (creds, hostOnly) = if (raw.contains('@')) {
                raw.substringBeforeLast('@') to raw.substringAfterLast('@')
            } else {
                "" to raw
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
            builder.build()
        }.getOrDefault(pooledDownloadBase)
    }

    fun pauseDownload(id: String) {
        scope.launch {
            autoPausedForNetwork.remove(id)
            activeJobs.remove(id)?.cancel()
            val item = downloadDao.getById(id) ?: return@launch
            if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED || item.status == DownloadStatus.MUXING) {
                downloadDao.updateStatus(id, DownloadStatus.PAUSED)
                flushPersistedByteProgress(id)
            }
            scheduleNextFromQueue()
        }
    }

    fun pauseAll() {
        scope.launch {
            val all = downloadDao.getAllOnce()
            all.filter { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.MUXING }
                .forEach {
                    activeJobs.remove(it.id)?.cancel()
                    downloadDao.updateStatus(it.id, DownloadStatus.PAUSED)
                    flushPersistedByteProgress(it.id)
                }
            syncForegroundService()
        }
    }

    private suspend fun flushPersistedByteProgress(id: String) {
        val chunks = downloadDao.getChunks(id)
        val partsDir = DownloadPartStore.partsDirFor(activeDir, id)
        val best = if (chunks.isNotEmpty() && partsDir.exists()) {
            val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, chunks)
            downloadDao.upsertChunks(reconciled)
            reconciled.sumOf { (it.currentByte - it.startByte).coerceAtLeast(0L) }
        } else {
            val partBytes = File(activeDir, "$id.part").takeIf { it.exists() }?.length() ?: 0L
            if (chunks.isNotEmpty() && partBytes <= 0L) {
                chunks.sumOf { (it.currentByte - it.startByte).coerceAtLeast(0L) }
            } else {
                partBytes
            }
        }
        if (best >= 0L) {
            downloadDao.updateDownloadedBytesOnly(id, best)
        }
    }

    fun resumeDownload(id: String) {
        scope.launch {
            val item = downloadDao.getById(id) ?: return@launch
            if (item.status == DownloadStatus.FINISHED) return@launch
            downloadDao.updateStatus(id, DownloadStatus.QUEUED)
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
            activeJobs.remove(id)?.cancel()
            val existing = downloadDao.getById(id) ?: return@launch
            if (existing.status == DownloadStatus.FINISHED) {
                if (existing.localPath.isNotBlank()) {
                    runCatching { File(existing.localPath).delete() }
                }
                if (existing.contentUri.startsWith("content://")) {
                    runCatching { context.contentResolver.delete(Uri.parse(existing.contentUri), null, null) }
                }
            }
            cleanupWorkingFiles(id)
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
                status = DownloadStatus.QUEUED,
                localPath = "",
                contentUri = "",
                errorMessage = ""
            )
            downloadDao.upsert(updated)
            scheduleNextFromQueue()
        }
    }

    fun refreshUrlAndResume(id: String, newUrl: String, newHeaders: Map<String, String>) {
        scope.launch {
            autoPausedForNetwork.remove(id)
            activeJobs.remove(id)?.cancel()
            val existing = downloadDao.getById(id)
            val cleanNewUrl = newUrl.trim()
            val lowerPath = cleanNewUrl.lowercase().substringBefore('?')
            val isHls = lowerPath.endsWith(".m3u8") ||
                (existing?.isHls == true && !lowerPath.endsWith(".mp4") && !lowerPath.endsWith(".mkv") && !lowerPath.endsWith(".webm"))
            val mime = existing?.mimeType?.takeIf { it.isNotBlank() } ?: guessMimeType(inferFileName(cleanNewUrl, isHls))
            val streamTypeChanged = existing != null && existing.isHls != isHls
            if (streamTypeChanged) {
                cleanupWorkingFiles(id)
                downloadDao.deleteChunks(id)
                downloadDao.upsert(
                    existing!!.copy(
                        url = cleanNewUrl,
                        headersJson = encodeHeaders(sanitizeHeaders(newHeaders)),
                        isHls = isHls,
                        mimeType = mime,
                        downloadedBytes = 0L,
                        totalBytes = -1L,
                        speedBytesPerSec = 0L,
                        etag = "",
                        status = DownloadStatus.QUEUED,
                        errorMessage = ""
                    )
                )
            } else {
                downloadDao.refreshUrl(
                    id = id,
                    newUrl = cleanNewUrl,
                    headersJson = encodeHeaders(sanitizeHeaders(newHeaders)),
                    isHls = isHls,
                    mimeType = mime,
                    status = DownloadStatus.QUEUED
                )
            }
            scheduleNextFromQueue()
        }
    }

    fun renameDownload(id: String, newName: String) {
        scope.launch {
            val item = downloadDao.getById(id) ?: return@launch
            val sanitized = sanitizeFileName(newName)
            var updatedLocal = item.localPath
            var updatedUri = item.contentUri

            if (item.localPath.isNotBlank()) {
                val oldFile = File(item.localPath)
                if (oldFile.exists()) {
                    val dstFile = uniqueFile(oldFile.parentFile ?: fallbackDownloadsDir, sanitized)
                    if (oldFile.renameTo(dstFile)) {
                        updatedLocal = dstFile.absolutePath
                    }
                }
            }
            if (item.contentUri.startsWith("content://")) {
                runCatching {
                    val uri = Uri.parse(item.contentUri)
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, sanitized)
                    }
                    context.contentResolver.update(uri, values, null, null)
                }
            }
            downloadDao.updateFileLocation(id, sanitized, updatedLocal, updatedUri)
        }
    }

    suspend fun moveDownloadToFolder(id: String, targetFolderInput: String): Boolean = withContext(Dispatchers.IO) {
        val item = downloadDao.getById(id) ?: return@withContext false
        val normalizedTarget = normalizeDisplayFolder(targetFolderInput)
        val relSub = toMediaStoreRelativeSubfolder(normalizedTarget)
        var updatedLocal = item.localPath
        var updatedUri = item.contentUri
        var moved = false

        if (item.contentUri.startsWith("content://") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            moved = runCatching {
                val uri = Uri.parse(item.contentUri)
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$relSub")
                }
                context.contentResolver.update(uri, values, null, null) > 0
            }.getOrDefault(false)
        }

        if (item.localPath.isNotBlank()) {
            val oldFile = File(item.localPath)
            if (oldFile.exists()) {
                val targetDir = resolveLocalDirForFolder(normalizedTarget, item.hiddenFile)
                val dstFile = uniqueFile(targetDir, item.fileName)
                if (oldFile.renameTo(dstFile) || runCatching { oldFile.copyTo(dstFile, true); oldFile.delete() }.getOrDefault(false)) {
                    updatedLocal = dstFile.absolutePath
                    moved = true
                }
            }
        }

        if (moved || item.status != DownloadStatus.FINISHED) {
            downloadDao.upsert(item.copy(saveFolder = normalizedTarget, localPath = updatedLocal, contentUri = updatedUri))
            true
        } else false
    }

    suspend fun copyDownloadToFolder(id: String, targetFolderInput: String, newFileName: String? = null): Boolean = withContext(Dispatchers.IO) {
        val item = downloadDao.getById(id) ?: return@withContext false
        val normalizedTarget = normalizeDisplayFolder(targetFolderInput)
        val targetName = sanitizeFileName(newFileName?.takeIf { it.isNotBlank() } ?: item.fileName)
        val relSub = toMediaStoreRelativeSubfolder(normalizedTarget)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !item.hiddenFile) {
            val copiedUri = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, targetName)
                    put(MediaStore.Downloads.MIME_TYPE, guessMimeType(targetName))
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$relSub")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val dstUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
                val inputStream = when {
                    item.contentUri.startsWith("content://") -> resolver.openInputStream(Uri.parse(item.contentUri))
                    item.localPath.isNotBlank() && File(item.localPath).exists() -> FileInputStream(File(item.localPath))
                    else -> null
                } ?: return@runCatching null

                inputStream.use { input ->
                    resolver.openOutputStream(dstUri)?.use { output -> input.copyTo(output) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(dstUri, values, null, null)
                dstUri.toString()
            }.getOrNull()
            if (copiedUri != null) return@withContext true
        }

        if (item.localPath.isNotBlank()) {
            val srcFile = File(item.localPath)
            if (srcFile.exists()) {
                val targetDir = resolveLocalDirForFolder(normalizedTarget, item.hiddenFile)
                val dstFile = uniqueFile(targetDir, targetName)
                return@withContext runCatching { srcFile.copyTo(dstFile, overwrite = false); true }.getOrDefault(false)
            }
        }
        false
    }

    fun removeDownload(id: String, deleteLocalFile: Boolean) {
        scope.launch {
            activeJobs.remove(id)?.cancel()
            val item = downloadDao.getById(id)
            if (deleteLocalFile && item != null) {
                if (item.localPath.isNotBlank()) {
                    runCatching { File(item.localPath).delete() }
                }
                if (item.contentUri.startsWith("content://")) {
                    runCatching { context.contentResolver.delete(Uri.parse(item.contentUri), null, null) }
                }
            }
            cleanupWorkingFiles(id)
            downloadDao.deleteChunks(id)
            downloadDao.deleteById(id)
            scheduleNextFromQueue()
        }
    }

    private suspend fun scheduleNextFromQueue() = queueMutex.withLock {
        val settings = settingsRepository.getCurrent()
        val all = downloadDao.getAllOnce()
        val runningCount = activeJobs.count { it.value.isActive }
        val slotsAvailable = (settings.maxConcurrentDownloads - runningCount).coerceAtLeast(0)

        if (slotsAvailable > 0) {
            val queued = all.filter { it.status == DownloadStatus.QUEUED }.take(slotsAvailable)
            queued.forEach { entity ->
                if (!activeJobs.containsKey(entity.id)) {
                    val job = scope.launch { executeDownload(entity.id) }
                    activeJobs[entity.id] = job
                }
            }
        }
        syncForegroundService()
    }

    private suspend fun executeDownload(id: String) {
        var currentFileName = "download"
        var latestSettings = settingsRepository.getCurrent()
        try {
            val item = downloadDao.getById(id) ?: return
            currentFileName = item.fileName
            latestSettings = settingsRepository.getCurrent()

            val guardFailure = checkEnvironmentGuards(latestSettings, item.wifiOnly)
            if (guardFailure != null) {
                downloadDao.updateStatus(id, DownloadStatus.PAUSED, guardFailure)
                if (guardFailure.startsWith("Scheduled for", ignoreCase = true)) {
                    ensureScheduleWatcherIfNeeded()
                }
                return
            }

            downloadDao.updateStatus(id, DownloadStatus.DOWNLOADING)
            val headers = sanitizeHeaders(decodeHeaders(item.headersJson))
            val httpClient = buildClient(item.proxyHost, item.proxyPort)

            try {
                if (item.isHls) {
                    executeHlsDownload(item, headers, latestSettings, httpClient)
                } else {
                    executeHttpDownload(item, headers, latestSettings, httpClient)
                }
            } catch (firstErr: Throwable) {
                if (firstErr is CancellationException || firstErr is PauseForGuardException) throw firstErr
                if (item.proxyHost.isBlank() && isAnyNetworkConnected() &&
                    isConnectOrDnsFailure(firstErr) && httpClient.dns is CloudflareDohDns
                ) {
                    bypassDohForUrl(httpClient, item.url)
                    val fallbackClient = buildSystemDnsClient(httpClient)
                    if (item.isHls) {
                        executeHlsDownload(item, headers, latestSettings, fallbackClient)
                    } else {
                        executeHttpDownload(item, headers, latestSettings, fallbackClient)
                    }
                } else {
                    throw firstErr
                }
            }
        } catch (pg: PauseForGuardException) {
            downloadDao.updateStatus(id, DownloadStatus.PAUSED, pg.reason)
            if (pg.reason.startsWith("Scheduled for", ignoreCase = true)) {
                ensureScheduleWatcherIfNeeded()
            }
        } catch (_: CancellationException) {
            // Paused or cancelled cleanly
        } catch (e: Throwable) {
            if (!isAnyNetworkConnected()) {
                autoPausedForNetwork.add(id)
                downloadDao.updateStatus(id, DownloadStatus.PAUSED, "No internet — paused (will auto-resume)")
            } else {
                val rawMsg = e.message.orEmpty()
                val errMsg = if (rawMsg.contains("ENOSPC", ignoreCase = true) ||
                    rawMsg.contains("No space left", ignoreCase = true)
                ) {
                    "Not enough storage space to continue download."
                } else {
                    rawMsg.ifBlank { "Download failed" }
                }
                downloadDao.updateStatus(id, DownloadStatus.ERROR, errMsg)
                DownloadForegroundService.notifyError(context, currentFileName, errMsg, latestSettings)
            }
        } finally {
            activeJobs.remove(id)
            scheduleNextFromQueue()
        }
    }

    private suspend fun executeHlsDownload(
        item: DownloadEntity,
        headers: Map<String, String>,
        settings: UdmSettings,
        httpClient: OkHttpClient
    ) {
        val hlsWorkDir = File(activeDir, "hls_${item.id}")
        val outputPart = File(activeDir, "${item.id}_muxed.mp4")
        var lastBytes = item.downloadedBytes
        var lastTime = System.currentTimeMillis()
        var lastGuardCheckMs = System.currentTimeMillis()

        val audioOnly = settings.videoSiteMode.equals("Audio", ignoreCase = true)
        val muxResult = hlsMuxer.downloadAndMuxToMp4(
            playlistUrl = item.url,
            headers = headers,
            workDir = hlsWorkDir,
            outputFile = outputPart,
            preferredQuality = settings.videoSiteQuality,
            concurrency = if (item.useAdvanceMethod) item.partsCount.coerceIn(1, 10) else 1,
            httpClient = httpClient,
            audioOnly = audioOnly,
            onProgress = { progress ->
                val now = System.currentTimeMillis()
                if (now - lastGuardCheckMs > 2500L) {
                    lastGuardCheckMs = now
                    val liveSettings = settingsRepository.getCurrent()
                    checkEnvironmentGuards(liveSettings, item.wifiOnly)?.let { reason ->
                        throw PauseForGuardException(reason)
                    }
                }
                val elapsedMs = (now - lastTime).coerceAtLeast(1L)
                val delta = (progress.downloadedBytes - lastBytes).coerceAtLeast(0L)
                val speed = (delta * 1000L) / elapsedMs
                lastBytes = progress.downloadedBytes
                lastTime = now
                downloadDao.updateProgress(
                    id = item.id,
                    downloadedBytes = progress.downloadedBytes,
                    totalBytes = progress.estimatedTotalBytes,
                    speed = speed,
                    status = DownloadStatus.DOWNLOADING
                )
            },
            onMuxing = {
                downloadDao.updateStatus(item.id, DownloadStatus.MUXING)
            }
        )

        val adjustedItem = when {
            !muxResult.isMp4Container -> {
                val baseName = item.fileName.substringBeforeLast('.')
                val tsName = if (baseName.isNotBlank()) "$baseName.ts" else "${item.fileName}.ts"
                item.copy(fileName = tsName, mimeType = "video/mp2t")
            }
            muxResult.isAudioOnly -> {
                val baseName = item.fileName.substringBeforeLast('.')
                val m4aName = if (baseName.isNotBlank()) "$baseName.m4a" else "${item.fileName}.m4a"
                item.copy(fileName = m4aName, mimeType = "audio/mp4")
            }
            else -> item
        }
        finalizeCompletedFile(adjustedItem, muxResult.file)
        hlsWorkDir.deleteRecursively()
    }

    private suspend fun executeHttpDownload(
        item: DownloadEntity,
        headers: Map<String, String>,
        settings: UdmSettings,
        httpClient: OkHttpClient
    ) {
        val probe = probeServer(item.url, headers, httpClient)
        val totalBytes = if (probe.contentLength > 0L) probe.contentLength else item.totalBytes
        val supportsRange = probe.acceptRanges && totalBytes > 512L * 1024L && item.useAdvanceMethod
        val resolvedName = if (probe.suggestedName != null && (item.fileName.startsWith("download_") || item.fileName == "download.bin")) {
            val cleaned = if (settings.assistantEnabled) cleanSmartFileName(probe.suggestedName) else sanitizeFileName(probe.suggestedName)
            cleaned
        } else {
            item.fileName
        }

        // Only invalidate saved progress if the server explicitly reports a different total byte length.
        // CDN edge nodes frequently emit different ETags for identical files, so ETag changes alone must NOT wipe parts.
        val partsDir = DownloadPartStore.partsDirFor(activeDir, item.id)
        if (item.totalBytes > 0L && probe.contentLength > 0L && item.totalBytes != probe.contentLength) {
            downloadDao.deleteChunks(item.id)
            DownloadPartStore.deletePartsDir(activeDir, item.id)
            File(activeDir, "${item.id}.part").delete()
        }

        val resolvedFolder = resolveCategorizedFolder(item.saveFolder, resolvedName, item.isHls)
        val partFile = File(activeDir, "${item.id}.part")
        val effectiveParts = if (supportsRange) item.partsCount.coerceIn(1, DownloadPartStore.MAX_TOTAL_PARTS) else 1

        val updatedItem = item.copy(
            fileName = resolvedName,
            mimeType = guessMimeType(resolvedName),
            saveFolder = resolvedFolder,
            totalBytes = totalBytes,
            supportsRange = supportsRange,
            etag = probe.etag.ifBlank { item.etag },
            partsCount = effectiveParts,
            status = DownloadStatus.DOWNLOADING
        )
        downloadDao.upsert(updatedItem)

        val effectiveRetry = item.autoRetryOverride && settings.autoRetry
        val bufferBytes = (settings.chunksPerPart.coerceIn(1, 16) * 8 * 1024).coerceIn(16384, 131072)

        if (supportsRange && totalBytes > 0L) {
            try {
                downloadMultiPart(
                    downloadId = item.id,
                    url = item.url,
                    headers = headers,
                    etag = probe.etag,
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
                // Preserve any verified contiguous byte prefix from byte 0 across part files.
                val savedChunks = downloadDao.getChunks(item.id)
                val contiguousPrefix = DownloadPartStore.extractContiguousPrefixToFile(
                    partsDir = partsDir,
                    chunks = savedChunks,
                    singleStreamPartFile = partFile
                )
                downloadDao.deleteChunks(item.id)
                DownloadPartStore.deletePartsDir(activeDir, item.id)
                downloadSingleStream(
                    downloadId = item.id,
                    url = item.url,
                    headers = headers,
                    etag = "",
                    partFile = partFile,
                    knownTotal = totalBytes,
                    acceptRanges = contiguousPrefix > 0L,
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
                etag = probe.etag,
                partFile = partFile,
                knownTotal = totalBytes,
                acceptRanges = probe.acceptRanges,
                bufferBytes = bufferBytes,
                wifiOnly = item.wifiOnly,
                autoRetry = effectiveRetry,
                httpClient = httpClient
            )
        }

        finalizeCompletedFile(updatedItem, partFile)
    }

    private suspend fun downloadMultiPart(
        downloadId: String,
        url: String,
        headers: Map<String, String>,
        etag: String,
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

        // If a prior single-stream/legacy .part exists with no parts dir files, don't mix formats
        val existingChunks = downloadDao.getChunks(downloadId)
        val hasValidPartition = DownloadPartStore.isValidPartition(existingChunks, totalBytes)
        var chunks = if (hasValidPartition) {
            DownloadPartStore.reconcileChunksWithDisk(partsDir, existingChunks)
        } else {
            DownloadPartStore.deletePartsDir(activeDir, downloadId)
            partsDir.mkdirs()
            DownloadPartStore.createInitialChunks(downloadId, totalBytes, partsCount)
        }
        downloadDao.upsertChunks(chunks)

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
        val speedLimit = AtomicLong(settingsRepository.getCurrent().speedLimitBytesPerSec)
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
                delay(400L)
                val now = System.currentTimeMillis()
                val elapsed = (now - lastTick).coerceAtLeast(1L)
                val delta = windowBytes.getAndSet(0L)
                val speed = (delta * 1000L) / elapsed
                lastTick = now
                downloadDao.updateProgress(
                    id = downloadId,
                    downloadedBytes = totalDownloaded.get().coerceAtMost(totalBytes),
                    totalBytes = totalBytes,
                    speed = speed,
                    status = DownloadStatus.DOWNLOADING
                )
                // Batch persist all active part cursors in one SQLite transaction every ~1.5s
                if (now - lastChunkFlush >= 1500L) {
                    lastChunkFlush = now
                    runCatching { downloadDao.upsertChunks(snapshotChunksForDb()) }
                }
                if (now - lastGuardCheck > 2500L) {
                    lastGuardCheck = now
                    val liveSettings = settingsRepository.getCurrent()
                    speedLimit.set(liveSettings.speedLimitBytesPerSec)
                    checkEnvironmentGuards(liveSettings, wifiOnly)?.let { reason ->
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
                                val nextTask = splitMutex.withLock {
                                    if (pendingQueue.isNotEmpty()) {
                                        val idx = pendingQueue.removeFirst()
                                        val c = chunkState[idx] ?: return@withLock null
                                        c to endByteMap[idx]!!
                                    } else {
                                        // 1DM-style dynamic work stealing: split the largest remaining active part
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
                                        runCatching { downloadDao.upsertChunks(listOf(updatedParent, stolen)) }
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
                                            downloadDao.upsertChunks(listOf(updated))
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
            runCatching { downloadDao.upsertChunks(snapshotChunksForDb()) }
        }

        // Verify all parts on disk before entering zero-copy assembly
        val finalChunks = DownloadPartStore.reconcileChunksWithDisk(partsDir, snapshotChunksForDb())
        downloadDao.upsertChunks(finalChunks)
        val incomplete = finalChunks.filter { !it.completed }
        if (incomplete.isNotEmpty()) {
            throw IllegalStateException("Download incomplete (${incomplete.size} part(s) remaining). Tap Resume.")
        }

        downloadDao.updateStatus(downloadId, DownloadStatus.MUXING, "Assembling parts...")
        val assembledOk = DownloadPartStore.assemblePartsToFile(
            partsDir = partsDir,
            chunks = finalChunks,
            totalBytes = totalBytes,
            destinationFile = assembledFile
        )
        if (!assembledOk) {
            throw IllegalStateException("Failed to verify assembled file. Tap Resume to repair.")
        }
    }

    private suspend fun downloadChunkWithRetry(
        downloadId: String,
        url: String,
        headers: Map<String, String>,
        etag: String,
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
        var useIfRange = etag.isNotBlank() && !etag.startsWith("W/")
        var retriedWithoutIfRange = false

        // Always ground starting cursor to actual file length on disk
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
            try {
                val reqBuilder = Request.Builder().url(url)
                headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
                reqBuilder.header("Accept-Encoding", "identity")
                reqBuilder.header("Range", "bytes=$cursor-$currentEnd")
                if (useIfRange) {
                    reqBuilder.header("If-Range", etag)
                }

                var retryWithoutIfRangeNow = false
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416) {
                        val (_, rangeTotal) = DownloadHelpers.parseContentRange(resp.header("Content-Range"))
                        if (rangeTotal != null && (rangeTotal <= cursor || cursor > endByteRef.get())) {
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
                    if (resp.code == 403 || resp.code == 410 || resp.code == 401) {
                        throw IllegalStateException("Link expired (HTTP ${resp.code}). Tap Refresh link to resume.")
                    }
                    if (resp.code == 200 && (cursor > 0L || chunk.chunkIndex > 0)) {
                        if (useIfRange && !retriedWithoutIfRange) {
                            useIfRange = false
                            retriedWithoutIfRange = true
                            retryWithoutIfRangeNow = true
                            return@use
                        }
                        throw RangeNotSupportedException()
                    }
                    if (resp.code == 206) {
                        val (startByte, _) = DownloadHelpers.parseContentRange(resp.header("Content-Range"))
                        if (startByte != null && startByte != cursor) {
                            if (useIfRange && !retriedWithoutIfRange) {
                                useIfRange = false
                                retriedWithoutIfRange = true
                                retryWithoutIfRangeNow = true
                                return@use
                            }
                            throw IllegalStateException("Server returned unexpected Content-Range start $startByte (expected $cursor)")
                        }
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }
                    val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty body")
                    val buf = ByteArray(bufferBytes)
                    var throttleWindowStart = System.currentTimeMillis()
                    var throttleBytes = 0L

                    // Sequential append to this part's dedicated file guarantees zero-hole crash consistency
                    FileOutputStream(partFile, partFile.exists() && partFile.length() > 0L).use { out ->
                        stream.use { input ->
                            while (true) {
                                val allowedEnd = endByteRef.get()
                                val remaining = allowedEnd - cursor + 1L
                                if (remaining <= 0L) break

                                val maxRead = minOf(buf.size.toLong(), remaining).toInt()
                                val read = input.read(buf, 0, maxRead)
                                if (read == -1) break

                                // Re-check endByte in case a dynamic splitter narrowed this part during read()
                                val postReadEnd = endByteRef.get()
                                val allowedWrite = minOf(read.toLong(), (postReadEnd - cursor + 1L).coerceAtLeast(0L)).toInt()
                                if (allowedWrite <= 0) break

                                out.write(buf, 0, allowedWrite)
                                cursor += allowedWrite
                                cursorRef.set(cursor)
                                totalDownloaded.addAndGet(allowedWrite.toLong())
                                windowBytes.addAndGet(allowedWrite.toLong())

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
                        out.flush()
                    }
                }

                // Ensure part file never exceeds current endByte after dynamic splitting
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
                    delay(450L * attempt)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (rnse: RangeNotSupportedException) {
                throw rnse
            } catch (t: Throwable) {
                if (t.message?.contains("Link expired") == true || !isAnyNetworkConnected() || attempt >= maxAttempts) throw t
                delay((600L * attempt).coerceAtMost(4_000L))
            }
        }
    }

    private suspend fun downloadSingleStream(
        downloadId: String,
        url: String,
        headers: Map<String, String>,
        etag: String,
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
        var useIfRange = etag.isNotBlank() && !etag.startsWith("W/")
        var retriedWithoutIfRange = false

        while (true) {
            attempt++
            try {
                val existingBytes = if (acceptRanges && partFile.exists()) partFile.length() else 0L
                if (knownTotal > 0L && existingBytes >= knownTotal) {
                    downloadDao.updateProgress(downloadId, existingBytes, knownTotal, 0L, DownloadStatus.DOWNLOADING)
                    break
                }

                val reqBuilder = Request.Builder().url(url).get()
                headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }
                reqBuilder.header("Accept-Encoding", "identity")
                if (existingBytes > 0L && acceptRanges) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                    if (useIfRange) {
                        reqBuilder.header("If-Range", etag)
                    }
                }

                var retryWithoutIfRangeNow = false
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416 && existingBytes > 0L) {
                        val (_, rangeTotal) = DownloadHelpers.parseContentRange(resp.header("Content-Range"))
                        val confirmedComplete = (rangeTotal != null && rangeTotal == existingBytes) ||
                            (rangeTotal == null && knownTotal > 0L && existingBytes >= knownTotal)
                        if (confirmedComplete) {
                            downloadDao.updateProgress(downloadId, existingBytes, existingBytes, 0L, DownloadStatus.DOWNLOADING)
                            return@withContext
                        }
                        if (useIfRange && !retriedWithoutIfRange) {
                            useIfRange = false
                            retriedWithoutIfRange = true
                            retryWithoutIfRangeNow = true
                            return@use
                        }
                        throw IllegalStateException("Server rejected resume offset (HTTP 416 at $existingBytes bytes)")
                    }
                    if (resp.code == 403 || resp.code == 410 || resp.code == 401) {
                        throw IllegalStateException("Link expired (HTTP ${resp.code}). Tap Refresh link to resume.")
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }

                    if (existingBytes > 0L && acceptRanges && resp.code == 200) {
                        if (useIfRange && !retriedWithoutIfRange) {
                            useIfRange = false
                            retriedWithoutIfRange = true
                            retryWithoutIfRangeNow = true
                            return@use
                        }
                        // Refuse to silently truncate already-downloaded bytes on a transient HTTP 200 when server supports Range
                        if (attempt < maxAttempts) {
                            throw IllegalStateException("Server returned HTTP 200 instead of 206 on resume attempt")
                        }
                    }

                    val contentRange = if (resp.code == 206) DownloadHelpers.parseContentRange(resp.header("Content-Range")) else (null to null)
                    if (resp.code == 206 && existingBytes > 0L && contentRange.first != null && contentRange.first != existingBytes) {
                        if (useIfRange && !retriedWithoutIfRange) {
                            useIfRange = false
                            retriedWithoutIfRange = true
                            retryWithoutIfRangeNow = true
                            return@use
                        }
                        throw IllegalStateException("Unexpected Content-Range start ${contentRange.first} (expected $existingBytes)")
                    }

                    val isResumingAppend = (resp.code == 206 && existingBytes > 0L)
                    var downloaded = if (isResumingAppend) existingBytes else 0L
                    val bodyLen = resp.body?.contentLength()?.takeIf { it > 0L } ?: -1L
                    val total = when {
                        contentRange.second != null && contentRange.second!! > 0L -> contentRange.second!!
                        isResumingAppend && bodyLen > 0L -> existingBytes + bodyLen
                        bodyLen > 0L -> bodyLen
                        else -> knownTotal
                    }
                    val input = resp.body?.byteStream() ?: throw IllegalStateException("Empty stream")
                    val buf = ByteArray(bufferBytes)
                    var lastTick = System.currentTimeMillis()
                    var lastGuardCheck = System.currentTimeMillis()
                    var window = 0L
                    var throttleWindowStart = System.currentTimeMillis()
                    var throttleBytes = 0L
                    var speedLimit = settingsRepository.getCurrent().speedLimitBytesPerSec

                    FileOutputStream(partFile, isResumingAppend).use { out ->
                        input.use { stream ->
                            while (true) {
                                val read = stream.read(buf)
                                if (read == -1) break
                                out.write(buf, 0, read)
                                downloaded += read
                                window += read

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
                                if (now - lastTick >= 350L) {
                                    val speed = (window * 1000L) / (now - lastTick).coerceAtLeast(1L)
                                    window = 0L
                                    lastTick = now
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
                                    speedLimit = liveSettings.speedLimitBytesPerSec
                                    checkEnvironmentGuards(liveSettings, wifiOnly)?.let { reason ->
                                        throw PauseForGuardException(reason)
                                    }
                                }
                            }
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
                if (retryWithoutIfRangeNow) {
                    continue
                }
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (t.message?.contains("Link expired") == true || !isAnyNetworkConnected() || attempt >= maxAttempts) throw t
                delay(600L * attempt)
            }
        }
    }

    private suspend fun finalizeCompletedFile(item: DownloadEntity, sourcePartFile: File) {
        val finalSize = sourcePartFile.length()
        val categorizedFolder = resolveCategorizedFolder(item.saveFolder, item.fileName, item.isHls)
        var finalLocalPath = ""
        var exportedContentUri = ""
        var savedName = item.fileName

        if (!item.hiddenFile && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val exported = exportToMediaStoreDownloads(sourcePartFile, item.fileName, item.mimeType, categorizedFolder)
            if (exported != null) {
                exportedContentUri = exported.first
                savedName = exported.second
                sourcePartFile.delete()
            }
        }

        // Only keep an app/local file if hidden or MediaStore export wasn't applicable
        if (exportedContentUri.isBlank()) {
            val destDir = resolveLocalDirForFolder(categorizedFolder, item.hiddenFile)
            val finalAppFile = uniqueFile(destDir, item.fileName)
            if (!sourcePartFile.renameTo(finalAppFile)) {
                sourcePartFile.inputStream().use { input ->
                    finalAppFile.outputStream().use { output ->
                        input.copyTo(output, bufferSize = 65536)
                    }
                }
                sourcePartFile.delete()
            }
            finalLocalPath = finalAppFile.absolutePath
            savedName = finalAppFile.name
        }

        downloadDao.upsert(
            item.copy(
                fileName = savedName,
                saveFolder = categorizedFolder,
                localPath = finalLocalPath,
                contentUri = exportedContentUri,
                downloadedBytes = finalSize,
                totalBytes = finalSize,
                speedBytesPerSec = 0L,
                status = DownloadStatus.FINISHED,
                errorMessage = ""
            )
        )
        downloadDao.deleteChunks(item.id)
        DownloadPartStore.deletePartsDir(activeDir, item.id)

        settingsRepository.update { s ->
            s.copy(
                totalDownloadedBytes = s.totalDownloadedBytes + finalSize,
                completedCount = s.completedCount + 1
            )
        }
        DownloadForegroundService.notifyCompletion(context, savedName, settingsRepository.getCurrent())
    }

    private fun resolveLocalDirForFolder(folder: String, hiddenFile: Boolean): File {
        if (hiddenFile) return hiddenDownloadsDir
        val sub = toMediaStoreRelativeSubfolder(folder)
        return File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, sub)
            .apply { if (!exists()) mkdirs() }
    }

    private fun exportToMediaStoreDownloads(
        srcFile: File,
        fileName: String,
        mimeType: String,
        saveFolder: String
    ): Pair<String, String>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val resolver = context.contentResolver
        val subFolder = toMediaStoreRelativeSubfolder(saveFolder)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$subFolder")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull()
            ?: return null
        return try {
            val outStream = resolver.openOutputStream(uri)
                ?: throw java.io.IOException("Failed to open MediaStore output stream")
            outStream.use { out ->
                FileInputStream(srcFile).use { input -> input.copyTo(out, bufferSize = 65536) }
                out.flush()
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            // Query actual display name in case MediaStore auto-numbered a duplicate
            val actualName = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: fileName
            uri.toString() to actualName
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private data class ProbeResult(
        val contentLength: Long,
        val acceptRanges: Boolean,
        val etag: String,
        val suggestedName: String?,
        val responseHeaders: Map<String, String> = emptyMap()
    )

    private fun probeHlsMetadata(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient
    ): DownloadMetadataProbe? {
        return runCatching {
            val req = Request.Builder().url(url).get().apply {
                headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }.build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = readBoundedUtf8(resp.body, maxBytes = 2 * 1024 * 1024) ?: return null
                if (!body.contains("#EXTM3U")) return null

                var totalDuration = 0.0
                var bandwidth = 1_600_000L

                val variantBandwidthMatch = Regex("BANDWIDTH=(\\d+)").find(body)
                if (variantBandwidthMatch != null) {
                    bandwidth = variantBandwidthMatch.groupValues[1].toLongOrNull() ?: bandwidth
                }

                val extinfRegex = Regex("#EXTINF:([0-9.]+)")
                for (match in extinfRegex.findAll(body)) {
                    val dur = match.groupValues[1].toDoubleOrNull() ?: 0.0
                    totalDuration += dur
                }

                if (totalDuration == 0.0 && body.contains("#EXT-X-STREAM-INF")) {
                    val mediaPath = body.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    if (mediaPath != null) {
                        val resolvedMediaUrl = runCatching { URI(url).resolve(mediaPath).toString() }.getOrNull() ?: mediaPath
                        val subReq = Request.Builder().url(resolvedMediaUrl).get().apply {
                            headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
                        }.build()
                        client.newCall(subReq).execute().use { subResp ->
                            if (subResp.isSuccessful) {
                                val subBody = readBoundedUtf8(subResp.body, maxBytes = 2 * 1024 * 1024).orEmpty()
                                for (match in extinfRegex.findAll(subBody)) {
                                    val dur = match.groupValues[1].toDoubleOrNull() ?: 0.0
                                    totalDuration += dur
                                }
                            }
                        }
                    }
                }

                val estimatedSize = if (totalDuration > 0.0) {
                    (totalDuration * (bandwidth / 8.0)).toLong().coerceAtLeast(512L * 1024L)
                } else -1L

                DownloadMetadataProbe(
                    contentLength = estimatedSize,
                    acceptRanges = true,
                    etag = resp.header("ETag") ?: "",
                    suggestedName = null,
                    isHls = true,
                    responseHeaders = buildMap {
                        for (i in 0 until resp.headers.size) {
                            put(resp.headers.name(i), resp.headers.value(i))
                        }
                    }
                )
            }
        }.getOrNull()
    }

    private fun readBoundedUtf8(body: okhttp3.ResponseBody?, maxBytes: Int): String? {
        val stream = body?.byteStream() ?: return null
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        stream.use { input ->
            while (total < maxBytes) {
                val read = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (read == -1) break
                out.write(buf, 0, read)
                total += read
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun probeServer(
        url: String,
        headers: Map<String, String>,
        httpClient: OkHttpClient = clientProvider()
    ): ProbeResult {
        val safeHeaders = sanitizeHeaders(headers)
        val headReq = Request.Builder().url(url).head().apply {
            safeHeaders.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            header("Accept-Encoding", "identity")
        }.build()

        runCatching {
            httpClient.newCall(headReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val ranges = resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                    val etag = resp.header("ETag") ?: ""
                    val disp = resp.header("Content-Disposition")
                    val name = parseContentDispositionFileName(disp)
                    val respMap = buildMap {
                        for (i in 0 until resp.headers.size) {
                            put(resp.headers.name(i), resp.headers.value(i))
                        }
                    }
                    // Only return early if HEAD confirms both Content-Length and Accept-Ranges: bytes.
                    // Otherwise fall through to Range: bytes=0-0 GET probe so CDNs omitting Accept-Ranges on HEAD aren't marked non-resumable.
                    if (len > 0L && ranges) return ProbeResult(len, true, etag, name, respMap)
                }
            }
        }

        // Range 0-0 fallback with identity encoding for servers rejecting HEAD or omitting Content-Length
        val rangeReq = Request.Builder().url(url)
            .apply {
                safeHeaders.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }
            .header("Range", "bytes=0-0")
            .header("Accept-Encoding", "identity")
            .build()

        return runCatching {
            httpClient.newCall(rangeReq).execute().use { resp ->
                val cr = resp.header("Content-Range") // e.g., bytes 0-0/123456
                val total = cr?.substringAfter('/')?.toLongOrNull()
                    ?: resp.header("Content-Length")?.toLongOrNull()
                    ?: -1L
                val acceptRanges = resp.code == 206 || resp.header("Accept-Ranges")?.contains("bytes", true) == true
                val disp = resp.header("Content-Disposition")
                val name = parseContentDispositionFileName(disp)
                val respMap = buildMap {
                    for (i in 0 until resp.headers.size) {
                        put(resp.headers.name(i), resp.headers.value(i))
                    }
                }
                ProbeResult(total, acceptRanges, resp.header("ETag") ?: "", name, respMap)
            }
        }.getOrDefault(ProbeResult(-1L, false, "", null))
    }

    private fun parseContentDispositionFileName(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val rfc5987 = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(disposition)?.groupValues?.getOrNull(1)
        if (!rfc5987.isNullOrBlank()) {
            return runCatching { URLDecoder.decode(rfc5987.trim(), "UTF-8") }.getOrDefault(rfc5987.trim())
        }
        return Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(disposition)?.groupValues?.getOrNull(1)?.trim()
    }

    fun isCurrentlyOnMeteredNetwork(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun checkEnvironmentGuards(settings: UdmSettings, itemWifiOnly: Boolean = false): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val isUnmetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true

        if ((itemWifiOnly || settings.networkMode == "Wi-Fi only") && !isWifi) {
            return "Waiting for Wi-Fi"
        }
        if (settings.networkMode == "Unmetered only" && !isUnmetered) {
            return "Waiting for unmetered network"
        }

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        val charging = bm?.isCharging == true
        if (settings.onlyWhenCharging && !charging) {
            return "Waiting for charger"
        }
        if (pct in 1 until settings.pauseBelowBatteryPct && !charging) {
            return "Paused: battery below ${settings.pauseBelowBatteryPct}%"
        }

        if (settings.schedulingEnabled && !isWithinSchedule(settings.scheduleStartTime, settings.scheduleEndTime)) {
            return "Scheduled for ${settings.scheduleStartTime}–${settings.scheduleEndTime}"
        }
        return null
    }

    private fun isWithinSchedule(start: String, end: String): Boolean {
        val now = Calendar.getInstance()
        val curMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val sMin = parseMinutes(start) ?: return true
        val eMin = parseMinutes(end) ?: return true
        return if (sMin <= eMin) curMin in sMin..eMin else (curMin >= sMin || curMin <= eMin)
    }

    private fun parseMinutes(hhmm: String): Int? {
        val parts = hhmm.split(':')
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        return h * 60 + m
    }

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

    fun openFileIntent(item: DownloadEntity): Intent? {
        val uri = resolvePlayableOrShareUri(item) ?: return null
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun shareFileIntent(item: DownloadEntity): Intent? {
        val uri = resolvePlayableOrShareUri(item) ?: return null
        return Intent(Intent.ACTION_SEND).apply {
            type = item.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun openFolderIntent(item: DownloadEntity): Intent {
        val sub = toMediaStoreRelativeSubfolder(item.saveFolder)
        val docId = "primary:Download/$sub"
        val docTreeUri = Uri.parse(
            "content://com.android.externalstorage.documents/document/${Uri.encode(docId)}"
        )
        val viewDirIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docTreeUri, "vnd.android.document/directory")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (viewDirIntent.resolveActivity(context.packageManager) != null) {
            return viewDirIntent
        }
        return Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun resolvePlayableOrShareUri(item: DownloadEntity): Uri? {
        if (item.contentUri.startsWith("content://")) {
            return Uri.parse(item.contentUri)
        }
        if (item.localPath.isNotBlank()) {
            val file = File(item.localPath)
            if (file.exists()) {
                return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }
        }
        return null
    }

    private fun cleanupWorkingFiles(id: String) {
        DownloadPartStore.deletePartsDir(activeDir, id)
        runCatching { File(activeDir, "$id.part").delete() }
        runCatching { File(activeDir, "$id.part.assembling").delete() }
        runCatching { File(activeDir, "$id.part.prefix").delete() }
        runCatching { File(activeDir, "${id}_muxed.mp4").delete() }
        runCatching { File(activeDir, "hls_$id").deleteRecursively() }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$i$ext")
            i++
        }
        return candidate
    }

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
