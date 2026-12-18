package com.example.download

import android.app.DownloadManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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

class DownloadEngine(
    private val context: Context,
    private val downloadDao: DownloadDao,
    private val settingsRepository: SettingsRepository,
    private val clientProvider: () -> OkHttpClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hlsMuxer = HlsMuxer(clientProvider)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val queueMutex = Mutex()

    val downloadsFlow: Flow<List<DownloadEntity>> = downloadDao.observeAll()

    init {
        scope.launch { recoverInterruptedDownloads() }
    }

    private suspend fun recoverInterruptedDownloads() {
        val all = runCatching { downloadDao.getAllOnce() }.getOrDefault(emptyList())
        var hasQueued = false
        for (item in all) {
            when (item.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.MUXING -> {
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
        val probe = probeServer(url, headers, client)
        val ctype = probe.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value?.lowercase().orEmpty()
        val isHls = url.lowercase().substringBefore('?').endsWith(".m3u8") ||
            ctype.contains("mpegurl")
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
        if (proxyHost.isBlank() || proxyPort <= 0) return base
        return runCatching {
            base.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost.trim(), proxyPort)))
                .build()
        }.getOrDefault(base)
    }

    fun pauseDownload(id: String) {
        scope.launch {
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
        val chunkBytes = chunks.sumOf { (it.currentByte - it.startByte).coerceAtLeast(0L) }
        val partBytes = File(activeDir, "$id.part").takeIf { it.exists() }?.length() ?: 0L
        val best = if (chunks.isNotEmpty()) chunkBytes else partBytes
        if (best > 0L) {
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
            activeJobs.remove(id)?.cancel()
            val existing = downloadDao.getById(id)
            val isHls = newUrl.lowercase().substringBefore('?').endsWith(".m3u8") ||
                (existing?.isHls == true && !newUrl.lowercase().substringBefore('?').endsWith(".mp4"))
            val mime = existing?.mimeType?.takeIf { it.isNotBlank() } ?: guessMimeType(inferFileName(newUrl, isHls))
            downloadDao.refreshUrl(
                id = id,
                newUrl = newUrl,
                headersJson = encodeHeaders(newHeaders),
                isHls = isHls,
                mimeType = mime,
                status = DownloadStatus.QUEUED
            )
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
                return
            }

            downloadDao.updateStatus(id, DownloadStatus.DOWNLOADING)
            val headers = decodeHeaders(item.headersJson)
            val httpClient = buildClient(item.proxyHost, item.proxyPort)

            if (item.isHls) {
                executeHlsDownload(item, headers, latestSettings, httpClient)
            } else {
                executeHttpDownload(item, headers, latestSettings, httpClient)
            }
        } catch (pg: PauseForGuardException) {
            downloadDao.updateStatus(id, DownloadStatus.PAUSED, pg.reason)
        } catch (_: CancellationException) {
            // Paused or cancelled cleanly
        } catch (e: Throwable) {
            val errMsg = e.message ?: "Download failed"
            downloadDao.updateStatus(id, DownloadStatus.ERROR, errMsg)
            DownloadForegroundService.notifyError(context, currentFileName, errMsg, latestSettings)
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
            concurrency = if (item.useAdvanceMethod) item.partsCount.coerceIn(1, 32) else 1,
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
        val totalBytes = probe.contentLength
        val supportsRange = probe.acceptRanges && totalBytes > 512L * 1024L && item.useAdvanceMethod
        val resolvedName = if (probe.suggestedName != null && (item.fileName.startsWith("download_") || item.fileName == "download.bin")) {
            val cleaned = if (settings.assistantEnabled) cleanSmartFileName(probe.suggestedName) else sanitizeFileName(probe.suggestedName)
            cleaned
        } else {
            item.fileName
        }

        // Invalidate old chunks if server ETag changed since last session
        if (item.etag.isNotBlank() && probe.etag.isNotBlank() && item.etag != probe.etag) {
            downloadDao.deleteChunks(item.id)
            File(activeDir, "${item.id}.part").delete()
        }

        val resolvedFolder = resolveCategorizedFolder(item.saveFolder, resolvedName, item.isHls)
        val partFile = File(activeDir, "${item.id}.part")
        val effectiveParts = if (supportsRange) item.partsCount.coerceIn(1, 32) else 1

        val updatedItem = item.copy(
            fileName = resolvedName,
            mimeType = guessMimeType(resolvedName),
            saveFolder = resolvedFolder,
            totalBytes = totalBytes,
            supportsRange = supportsRange,
            etag = probe.etag,
            partsCount = effectiveParts,
            status = DownloadStatus.DOWNLOADING
        )
        downloadDao.upsert(updatedItem)

        val effectiveRetry = item.autoRetryOverride && settings.autoRetry
        val bufferBytes = (settings.chunksPerPart.coerceIn(1, 16) * 8 * 1024).coerceIn(8192, 131072)

        if (supportsRange && totalBytes > 0L) {
            downloadMultiPart(
                downloadId = item.id,
                url = item.url,
                headers = headers,
                etag = probe.etag,
                partFile = partFile,
                totalBytes = totalBytes,
                partsCount = effectiveParts,
                bufferBytes = bufferBytes,
                wifiOnly = item.wifiOnly,
                autoRetry = effectiveRetry,
                httpClient = httpClient
            )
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
        partFile: File,
        totalBytes: Long,
        partsCount: Int,
        bufferBytes: Int,
        wifiOnly: Boolean,
        autoRetry: Boolean,
        httpClient: OkHttpClient
    ) = withContext(Dispatchers.IO) {
        RandomAccessFile(partFile, "rw").use { raf ->
            if (raf.length() != totalBytes) raf.setLength(totalBytes)
        }

        var chunks = downloadDao.getChunks(downloadId)
        if (chunks.isEmpty() || chunks.last().endByte != totalBytes - 1L) {
            val chunkSize = totalBytes / partsCount
            chunks = (0 until partsCount).map { idx ->
                val start = idx * chunkSize
                val end = if (idx == partsCount - 1) totalBytes - 1L else (start + chunkSize - 1L)
                DownloadChunkEntity(
                    downloadId = downloadId,
                    chunkIndex = idx,
                    startByte = start,
                    endByte = end,
                    currentByte = start,
                    completed = false
                )
            }
            downloadDao.upsertChunks(chunks)
        }

        val totalDownloaded = AtomicLong(chunks.sumOf { (it.currentByte - it.startByte).coerceAtLeast(0L) })
        val windowBytes = AtomicLong(0L)
        val speedLimit = AtomicLong(settingsRepository.getCurrent().speedLimitBytesPerSec)

        val progressJob = launch {
            var lastTick = System.currentTimeMillis()
            var lastGuardCheck = System.currentTimeMillis()
            while (true) {
                delay(350L)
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
            FileChannel.open(partFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
                coroutineScope {
                    val workers = chunks.filter { !it.completed }.map { chunk ->
                        async {
                                downloadChunkWithRetry(
                                downloadId = downloadId,
                                url = url,
                                headers = headers,
                                etag = etag,
                                chunk = chunk,
                                channel = channel,
                                totalDownloaded = totalDownloaded,
                                windowBytes = windowBytes,
                                bufferBytes = bufferBytes,
                                speedCapProvider = {
                                    val cap = speedLimit.get()
                                    if (cap > 0L) (cap / partsCount).coerceAtLeast(8192L) else 0L
                                },
                                autoRetry = autoRetry,
                                httpClient = httpClient
                            )
                        }
                    }
                    workers.awaitAll()
                }
            }
        } finally {
            progressJob.cancel()
        }
    }

    private suspend fun downloadChunkWithRetry(
        downloadId: String,
        url: String,
        headers: Map<String, String>,
        etag: String,
        chunk: DownloadChunkEntity,
        channel: FileChannel,
        totalDownloaded: AtomicLong,
        windowBytes: AtomicLong,
        bufferBytes: Int,
        speedCapProvider: () -> Long,
        autoRetry: Boolean,
        httpClient: OkHttpClient
    ) {
        var cursor = chunk.currentByte
        val maxAttempts = if (autoRetry) 4 else 1
        var attempt = 0

        while (cursor <= chunk.endByte) {
            attempt++
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("Range", "bytes=$cursor-${chunk.endByte}")
                if (etag.isNotBlank() && !etag.startsWith("W/")) {
                    reqBuilder.header("If-Range", etag)
                }
                headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }

                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 403 || resp.code == 410 || resp.code == 401) {
                        throw IllegalStateException("Link expired (HTTP ${resp.code}). Tap Refresh link to resume.")
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }
                    val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty body")
                    val buf = ByteArray(bufferBytes)
                    var lastDbSync = System.currentTimeMillis()
                    var throttleWindowStart = System.currentTimeMillis()
                    var throttleBytes = 0L

                    stream.use { input ->
                        while (cursor <= chunk.endByte) {
                            val maxRead = minOf(buf.size.toLong(), (chunk.endByte - cursor + 1L)).toInt()
                            val read = input.read(buf, 0, maxRead)
                            if (read == -1) break

                            val byteBuffer = ByteBuffer.wrap(buf, 0, read)
                            var writePos = cursor
                            while (byteBuffer.hasRemaining()) {
                                val written = channel.write(byteBuffer, writePos)
                                writePos += written
                            }

                            cursor += read
                            totalDownloaded.addAndGet(read.toLong())
                            windowBytes.addAndGet(read.toLong())

                            val perWorkerSpeedCap = speedCapProvider()
                            if (perWorkerSpeedCap > 0L) {
                                throttleBytes += read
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

                            val now = System.currentTimeMillis()
                            if (now - lastDbSync > 1200L) {
                                lastDbSync = now
                                downloadDao.updateChunk(downloadId, chunk.chunkIndex, cursor, false)
                            }
                        }
                    }
                }

                if (cursor > chunk.endByte) {
                    downloadDao.updateChunk(downloadId, chunk.chunkIndex, cursor, true)
                    break
                } else {
                    downloadDao.updateChunk(downloadId, chunk.chunkIndex, cursor, false)
                    if (attempt >= maxAttempts) throw IllegalStateException("Stream ended early")
                }
            } catch (ce: CancellationException) {
                downloadDao.updateChunk(downloadId, chunk.chunkIndex, cursor, false)
                throw ce
            } catch (t: Throwable) {
                downloadDao.updateChunk(downloadId, chunk.chunkIndex, cursor, false)
                if (t.message?.contains("Link expired") == true || attempt >= maxAttempts) throw t
                delay(600L * attempt)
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
        val maxAttempts = if (autoRetry) 4 else 1
        var attempt = 0

        while (true) {
            attempt++
            try {
                val existingBytes = if (acceptRanges && partFile.exists()) partFile.length() else 0L
                if (knownTotal > 0L && existingBytes >= knownTotal) {
                    downloadDao.updateProgress(downloadId, existingBytes, knownTotal, 0L, DownloadStatus.DOWNLOADING)
                    break
                }

                val reqBuilder = Request.Builder().url(url).get()
                if (existingBytes > 0L && acceptRanges) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                    if (etag.isNotBlank() && !etag.startsWith("W/")) {
                        reqBuilder.header("If-Range", etag)
                    }
                }
                headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }

                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 403 || resp.code == 410 || resp.code == 401) {
                        throw IllegalStateException("Link expired (HTTP ${resp.code}). Tap Refresh link to resume.")
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }

                    val isResumingAppend = (resp.code == 206 && existingBytes > 0L)
                    var downloaded = if (isResumingAppend) existingBytes else 0L
                    val bodyLen = resp.body?.contentLength()?.takeIf { it > 0L } ?: -1L
                    val total = when {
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
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (t.message?.contains("Link expired") == true || attempt >= maxAttempts) throw t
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
            sourcePartFile.copyTo(finalAppFile, overwrite = true)
            sourcePartFile.delete()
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
        return runCatching {
            val subFolder = toMediaStoreRelativeSubfolder(saveFolder)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$subFolder")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(srcFile).use { input -> input.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            // Query actual display name in case MediaStore auto-numbered a duplicate
            val actualName = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: fileName
            uri.toString() to actualName
        }.getOrNull()
    }

    private data class ProbeResult(
        val contentLength: Long,
        val acceptRanges: Boolean,
        val etag: String,
        val suggestedName: String?,
        val responseHeaders: Map<String, String> = emptyMap()
    )

    private fun probeServer(
        url: String,
        headers: Map<String, String>,
        httpClient: OkHttpClient = clientProvider()
    ): ProbeResult {
        val headReq = Request.Builder().url(url).head().apply {
            headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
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
                    if (len > 0L || ranges) return ProbeResult(len, ranges, etag, name, respMap)
                }
            }
        }

        // Range 0-0 fallback for servers rejecting HEAD
        val rangeReq = Request.Builder().url(url).header("Range", "bytes=0-0").apply {
            headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
        }.build()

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
        runCatching { File(activeDir, "$id.part").delete() }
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
        fun sanitizeFileName(name: String): String =
            name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "download_${System.currentTimeMillis()}.bin" }

        fun cleanSmartFileName(raw: String): String {
            val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            val dot = decoded.lastIndexOf('.')
            val baseRaw = if (dot > 0) decoded.substring(0, dot) else decoded
            val extRaw = if (dot > 0) decoded.substring(dot) else ""
            val cleanedBase = baseRaw
                .replace('+', ' ')
                .replace(Regex("\\s{2,}"), " ")
                .trim()
                .ifBlank { "download_${System.currentTimeMillis() % 10000}" }
            return sanitizeFileName("$cleanedBase$extRaw")
        }

        fun resolveCategoryForFile(fileName: String, isHls: Boolean = false): String {
            if (isHls) return "Video"
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "3gp", "wmv", "ts", "m2ts", "ogv", "mpeg", "mpg", "m3u8", "mpd" -> "Video"
                "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav", "wma" -> "Audio"
                "jpg", "jpeg", "png", "webp", "gif", "bmp", "svg", "heic" -> "Images"
                "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "epub", "srt", "vtt" -> "Documents"
                "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> "Compressed"
                "apk", "xapk", "apkm", "aab" -> "Apps"
                else -> "Others"
            }
        }

        fun resolveCategorizedFolder(
            requestedFolder: String,
            fileName: String,
            isHls: Boolean = false
        ): String {
            val trimmed = normalizeDisplayFolder(requestedFolder)
            val category = resolveCategoryForFile(fileName, isHls)
            return if (
                trimmed.equals("Download/UDM", ignoreCase = true) ||
                trimmed.equals("UDM", ignoreCase = true) ||
                trimmed.isBlank()
            ) {
                "Download/UDM/$category"
            } else {
                trimmed
            }
        }

        fun normalizeDisplayFolder(raw: String): String {
            val cleaned = raw.trim()
                .removePrefix("/storage/emulated/0/")
                .removePrefix("SDCard/")
                .trim('/')
            return when {
                cleaned.isBlank() -> "Download/UDM"
                cleaned.equals("Download", ignoreCase = true) -> "Download/UDM"
                cleaned.startsWith("Download/", ignoreCase = true) -> "Download/" + cleaned.substringAfter('/')
                else -> "Download/UDM/$cleaned"
            }
        }

        fun toMediaStoreRelativeSubfolder(folder: String): String {
            val stripped = folder.trim()
                .removePrefix("/storage/emulated/0/")
                .removePrefix("SDCard/")
                .removePrefix("Download/")
                .removePrefix("Downloads/")
                .trim('/')
            return when {
                stripped.isBlank() -> "UDM"
                stripped.equals("UDM", ignoreCase = true) || stripped.startsWith("UDM/", ignoreCase = true) -> stripped
                else -> "UDM/$stripped"
            }
        }

        fun inferFileName(
            url: String,
            isHls: Boolean,
            pageUrl: String = "",
            titleHint: String = ""
        ): String {
            val fromQuery = runCatching {
                val q = URI(url).rawQuery ?: return@runCatching null
                val keys = setOf("filename", "file", "name", "title", "dl", "response-content-disposition")
                for (pair in q.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    val k = pair.substring(0, eq).lowercase()
                    if (k !in keys) continue
                    val rawVal = URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim()
                    val dispMatch = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";]+)", RegexOption.IGNORE_CASE).find(rawVal)
                    val candidate = (dispMatch?.groupValues?.getOrNull(1) ?: rawVal)
                        .substringAfterLast('/')
                        .trim('"', '\'', ' ')
                    if (candidate.isNotBlank() && candidate.contains('.')) {
                        return@runCatching candidate
                    }
                }
                null
            }.getOrNull()

            val fromPath = runCatching {
                val seg = URI(url).path?.substringAfterLast('/') ?: ""
                val decoded = runCatching { URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)
                decoded.takeIf { it.isNotBlank() && it.contains('.') }
            }.getOrNull()

            val chosen = fromQuery ?: fromPath
            if (!chosen.isNullOrBlank() && !MediaExtractorEngine.isGenericOrRandomFileName(chosen)) {
                return if (isHls && (chosen.endsWith(".m3u8", true) || chosen.endsWith(".mpd", true))) {
                    chosen.replace(Regex("\\.(m3u8|mpd)$", RegexOption.IGNORE_CASE), ".mp4")
                } else chosen
            }

            if (titleHint.isNotBlank() || pageUrl.isNotBlank() || !chosen.isNullOrBlank()) {
                val smart = MediaExtractorEngine.resolveSmartMediaFileName(
                    mediaUrl = url,
                    pageUrl = pageUrl,
                    titleHint = titleHint,
                    format = if (isHls) "HLS" else chosen?.substringAfterLast('.', "")?.uppercase().orEmpty()
                )
                if (!MediaExtractorEngine.isGenericOrRandomFileName(smart)) return smart
            }

            return if (isHls) "stream_${System.currentTimeMillis() % 100000}.mp4"
            else "download_${System.currentTimeMillis() % 100000}.bin"
        }

        fun guessMimeType(fileName: String): String {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }.getOrNull() ?: when (ext) {
                "mp4", "m4v" -> "video/mp4"
                "ts", "m2ts" -> "video/mp2t"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "mov" -> "video/quicktime"
                "avi" -> "video/x-msvideo"
                "flv" -> "video/x-flv"
                "3gp" -> "video/3gpp"
                "wmv" -> "video/x-ms-wmv"
                "ogv" -> "video/ogg"
                "mpeg", "mpg" -> "video/mpeg"
                "mp3" -> "audio/mpeg"
                "aac" -> "audio/aac"
                "m4a" -> "audio/mp4"
                "pdf" -> "application/pdf"
                "zip" -> "application/zip"
                "apk" -> "application/vnd.android.package-archive"
                else -> "application/octet-stream"
            }
        }

        fun encodeHeaders(headers: Map<String, String>): String =
            JSONObject().apply { headers.forEach { (k, v) -> put(k, v) } }.toString()

        fun decodeHeaders(json: String): Map<String, String> = runCatching {
            val o = JSONObject(json)
            buildMap {
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, o.optString(k))
                }
            }
        }.getOrDefault(emptyMap())
    }
}
