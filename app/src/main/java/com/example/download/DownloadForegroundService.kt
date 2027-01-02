package com.example.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.UdmApplication
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.UdmSettings
import com.maglev.engine.RestartEntryPolicy
import com.maglev.engine.RestartPrefs
import com.maglev.engine.service.DownloadBatch
import com.maglev.engine.service.DownloadNoticeText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DownloadForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val notifLock = Any()
    private var appLogoBitmap: Bitmap? = null
    private val activeNotificationIds = mutableSetOf<Int>()
    private val lastItemSignature = mutableMapOf<Int, String>()
    private var lastSummarySignature = ""
    @Volatile private var lastNotifyAtMs = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockAcquiredAtMs = 0L
    private var cachedOpenMainIntent: PendingIntent? = null
    private var cachedPauseAllIntent: PendingIntent? = null
    private val cachedItemIntents = mutableMapOf<Int, Triple<PendingIntent, PendingIntent, PendingIntent>>()
    private var lastActiveCount = 1
    private var lastTotalSpeed = 0L
    private var lastSummaryPct = -1
    @Volatile private var lastSettings: UdmSettings? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannels(this)
        appLogoBitmap = runCatching {
            BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
        }.getOrNull()
        val app = application as UdmApplication
        scope.launch {
            combine(
                app.downloadEngine.downloadsFlow,
                app.downloadEngine.totalNetworkSpeedBps,
                app.downloadEngine.telemetryById
            ) { items, totalNetworkSpeed, telemetryMap ->
                Triple(items, totalNetworkSpeed, telemetryMap)
            }.collectLatest { (items, totalNetworkSpeed, telemetryMap) ->
                val active = items.filter {
                    it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.MUXING
                }
                val batchItems = items.map { it.toBatchItem() }
                RestartPrefs.recordTick(this@DownloadForegroundService, active.size)
                val done = completionBatch.observe(batchItems, System.currentTimeMillis())
                if (done != null) {
                    val settings = runCatching { app.settingsRepository.getCurrent() }.getOrNull()
                    if (settings != null) {
                        lastSettings = settings
                        postBatchDone(this@DownloadForegroundService, done, settings)
                    }
                } else if (lastSettings == null) {
                    lastSettings = runCatching { app.settingsRepository.getCurrent() }.getOrNull()
                }
                if (active.isEmpty()) {
                    RestartPrefs.setWanted(this@DownloadForegroundService, false)
                    releaseWakeLock()
                    clearItemNotifications()
                    withContext(Dispatchers.Main.immediate) {
                        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                        runCatching { stopSelf() }
                    }
                } else {
                    RestartPrefs.setWanted(this@DownloadForegroundService, true)
                    ensureWakeLock()
                    updateGroupedNotifications(active, totalNetworkSpeed, telemetryMap)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val engine = (application as UdmApplication).downloadEngine
        when (intent?.action) {
            ACTION_STOP -> {
                RestartPrefs.setUserShutdown(this, true)
                RestartPrefs.setWanted(this, false)
                releaseWakeLock()
                clearItemNotifications()
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                runCatching { stopSelf() }
                return START_NOT_STICKY
            }
            ACTION_PAUSE_ALL -> {
                RestartPrefs.setUserPausedAll(this, true)
                RestartPrefs.setWanted(this, false)
                engine.pauseAll()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_ONE -> {
                val id = intent.getStringExtra(EXTRA_DOWNLOAD_ID).orEmpty()
                if (id.isNotBlank()) engine.pauseDownload(id)
                return START_NOT_STICKY
            }
            ACTION_CANCEL_ONE -> {
                val id = intent.getStringExtra(EXTRA_DOWNLOAD_ID).orEmpty()
                if (id.isNotBlank()) {
                    completionBatch.forget("d:$id")
                    engine.removeDownload(id, deleteLocalFile = true)
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    val nid = stableNotificationIdFor(id)
                    nm.cancel(nid)
                    synchronized(notifLock) {
                        activeNotificationIds.remove(nid)
                        cachedItemIntents.remove(nid)
                    }
                    downloadIdToNotificationId.remove(id)
                }
                return START_NOT_STICKY
            }
            else -> {
                RestartPrefs.setUserShutdown(this, false)
                RestartPrefs.setWanted(this, true)
                startForegroundWithSummary(lastActiveCount, lastTotalSpeed, lastSummaryPct)
                if (intent == null) {
                    // Android restarted this sticky service after a background kill.
                    engine.resumeAllPaused()
                }
                return START_STICKY
            }
        }
    }

    private fun hasNotificationPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureWakeLock() {
        val now = System.currentTimeMillis()
        val existing = wakeLock
        if (existing != null && existing.isHeld && (now - wakeLockAcquiredAtMs) < 20L * 60_000L) {
            return
        }
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = existing ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "udm:download_wakelock").apply {
                setReferenceCounted(false)
            }.also { wakeLock = it }
            wl.acquire(30L * 60_000L)
            wakeLockAcquiredAtMs = now
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLockAcquiredAtMs = 0L
    }

    private fun clearItemNotifications() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val toCancel: List<Int>
        synchronized(notifLock) {
            toCancel = activeNotificationIds.toList()
            activeNotificationIds.clear()
            lastItemSignature.clear()
            cachedItemIntents.clear()
            lastSummarySignature = ""
        }
        toCancel.forEach { nm.cancel(it) }
    }

    private fun startForegroundWithSummary(count: Int, speedBytes: Long, progressPct: Int) {
        val notification = buildSummaryNotification(count, speedBytes, progressPct)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else 0
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        }.onFailure {
            runCatching { stopSelf() }
        }
    }

    private fun updateGroupedNotifications(
        active: List<DownloadEntity>,
        totalNetworkSpeed: Long,
        telemetryMap: Map<String, DownloadLiveTelemetry>
    ) {
        if (!hasNotificationPermission()) {
            releaseWakeLock()
            clearItemNotifications()
            scope.launch(Dispatchers.Main.immediate) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                runCatching { stopSelf() }
            }
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val totalSpeed = totalNetworkSpeed.coerceAtLeast(0L)
        val totalBytes = active.sumOf { it.totalBytes.coerceAtLeast(0L) }
        val doneBytes = active.sumOf { it.downloadedBytes }
        val summaryPct = if (totalBytes > 0L) ((doneBytes * 100L) / totalBytes).toInt().coerceIn(0, 99) else -1
        lastActiveCount = active.size
        lastTotalSpeed = totalSpeed
        lastSummaryPct = summaryPct

        val currentIds = active.mapTo(mutableSetOf()) { stableNotificationIdFor(it.id) }
        val setChanged = synchronized(notifLock) { currentIds != activeNotificationIds }
        val now = System.currentTimeMillis()
        if (!setChanged && (now - lastNotifyAtMs) < 1500L) {
            return
        }
        lastNotifyAtMs = now

        val notificationsToPost = ArrayList<Pair<Int, Notification>>(active.size)
        active.forEachIndexed { index, item ->
            val nid = stableNotificationIdFor(item.id)
            val telemetry = telemetryMap[item.id]
            val pct = when {
                item.status == DownloadStatus.MUXING -> telemetry?.percent ?: -1
                telemetry?.percent != null -> telemetry.percent.coerceIn(0, 99)
                item.totalBytes > 0L -> ((item.downloadedBytes * 100L) / item.totalBytes).toInt().coerceIn(0, 99)
                else -> -1
            }
            val detailLine = formatProgressLine(item, pct, telemetry)
            val sig = "${item.status}|${item.fileName}|$pct|$detailLine"
            val shouldPost = synchronized(notifLock) {
                if (setChanged || lastItemSignature[nid] != sig) {
                    lastItemSignature[nid] = sig
                    true
                } else {
                    false
                }
            }
            if (shouldPost) {
                notificationsToPost.add(nid to buildItemNotification(item, nid, index, pct, detailLine))
            }
        }
        notificationsToPost.forEach { (nid, notif) -> nm.notify(nid, notif) }

        val stale: List<Int>
        synchronized(notifLock) {
            stale = activeNotificationIds.filterNot { it in currentIds }
            stale.forEach {
                lastItemSignature.remove(it)
                cachedItemIntents.remove(it)
            }
            activeNotificationIds.clear()
            activeNotificationIds.addAll(currentIds)
        }
        stale.forEach {
            nm.cancel(it)
            downloadIdToNotificationId.entries.removeIf { e -> e.value == it }
        }

        val anyNetworkActive = active.any { it.status == DownloadStatus.DOWNLOADING }
        val speedSummary = when {
            totalSpeed > 0L -> formatSpeed(totalSpeed)
            !anyNetworkActive && active.any { it.status == DownloadStatus.MUXING } -> "Merging..."
            else -> "0 B/s"
        }
        val summarySig = "${active.size}|$summaryPct|$speedSummary"
        val postSummary = synchronized(notifLock) {
            if (setChanged || lastSummarySignature != summarySig) {
                lastSummarySignature = summarySig
                true
            } else {
                false
            }
        }
        if (postSummary) {
            nm.notify(NOTIFICATION_ID, buildSummaryNotification(active.size, totalSpeed, summaryPct, speedSummary))
        }
    }

    private fun buildSummaryNotification(
        count: Int,
        speedBytes: Long,
        progressPct: Int,
        speedTextOverride: String? = null
    ): Notification {
        val openIntent = cachedOpenMainIntent ?: PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        ).also { cachedOpenMainIntent = it }
        val pauseAllIntent = cachedPauseAllIntent ?: PendingIntent.getService(
            this, 1,
            Intent(this, DownloadForegroundService::class.java).apply { action = ACTION_PAUSE_ALL },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        ).also { cachedPauseAllIntent = it }
        val speedText = speedTextOverride ?: formatSpeed(speedBytes)
        val title = if (count == 1) "1 active download" else "$count active downloads"
        return NotificationCompat.Builder(this, CHANNEL_ACTIVE)
            .setSmallIcon(R.drawable.ic_stat_download)
            .apply { appLogoBitmap?.let { setLargeIcon(it) } }
            .setContentTitle(title)
            .setContentText(if (progressPct >= 0) "$progressPct% • $speedText" else speedText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setGroup(GROUP_KEY_ACTIVE)
            .setGroupSummary(true)
            .setContentIntent(openIntent)
            .setProgress(100, progressPct.coerceAtLeast(0), progressPct < 0)
            .addAction(0, "Pause all", pauseAllIntent)
            .build()
    }

    private fun buildItemNotification(
        item: DownloadEntity,
        nid: Int,
        orderIndex: Int,
        pct: Int,
        detailLine: String
    ): Notification {
        val (openIntent, pauseIntent, cancelIntent) = synchronized(notifLock) {
            cachedItemIntents.getOrPut(nid) {
                Triple(
                    PendingIntent.getActivity(
                        this, nid,
                        Intent(this, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    ),
                    PendingIntent.getService(
                        this, nid * 2,
                        Intent(this, DownloadForegroundService::class.java).apply {
                            action = ACTION_PAUSE_ONE
                            putExtra(EXTRA_DOWNLOAD_ID, item.id)
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    ),
                    PendingIntent.getService(
                        this, nid * 2 + 1,
                        Intent(this, DownloadForegroundService::class.java).apply {
                            action = ACTION_CANCEL_ONE
                            putExtra(EXTRA_DOWNLOAD_ID, item.id)
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            }
        }
        val indeterminate = pct < 0

        return NotificationCompat.Builder(this, CHANNEL_ACTIVE)
            .setSmallIcon(R.drawable.ic_stat_download)
            .apply { appLogoBitmap?.let { setLargeIcon(it) } }
            .setContentTitle(item.fileName)
            .setContentText(detailLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setGroup(GROUP_KEY_ACTIVE)
            .setSortKey(orderIndex.toString().padStart(4, '0'))
            .setContentIntent(openIntent)
            .setProgress(100, pct.coerceAtLeast(0), indeterminate)
            .addAction(0, "Pause", pauseIntent)
            .addAction(0, "Cancel", cancelIntent)
            .build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ (API 35) enforces time limits on dataSync foreground services.
        // Pause active downloads gracefully instead of letting the system crash the app.
        runCatching {
            val engine = (application as? UdmApplication)?.downloadEngine
            engine?.pauseAll()
        }
        releaseWakeLock()
        clearItemNotifications()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf(startId) }
    }

    override fun onDestroy() {
        isRunning = false
        val flushed = completionBatch.flush()
        if (flushed != null) {
            lastSettings?.let { settings ->
                postBatchDone(this, flushed, settings)
            }
        }
        releaseWakeLock()
        clearItemNotifications()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.example.udm.ACTION_START"
        const val ACTION_STOP = "com.example.udm.ACTION_STOP"
        const val ACTION_PAUSE_ALL = "com.example.udm.ACTION_PAUSE_ALL"
        const val ACTION_PAUSE_ONE = "com.example.udm.ACTION_PAUSE_ONE"
        const val ACTION_CANCEL_ONE = "com.example.udm.ACTION_CANCEL_ONE"
        const val EXTRA_DOWNLOAD_ID = "extra_download_id"

        private const val CHANNEL_ACTIVE = "udm_downloads_active"
        private const val CHANNEL_COMPLETE = "udm_downloads_complete"
        private const val GROUP_KEY_ACTIVE = "com.example.udm.ACTIVE_DOWNLOADS"
        private const val NOTIFICATION_ID = 4101

        @Volatile
        var isRunning: Boolean = false
            private set

        private val completionBatch = DownloadBatch()
        private val downloadIdToNotificationId = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private val nextItemNotificationId = java.util.concurrent.atomic.AtomicInteger(4200)
        private val nextEventNotificationId = java.util.concurrent.atomic.AtomicInteger(55000)

        private fun DownloadEntity.toBatchItem(): DownloadBatch.Item = DownloadBatch.Item(
            key = "d:$id",
            name = fileName,
            kind = if (isHls) DownloadBatch.Kind.VIDEO else DownloadBatch.Kind.LINK,
            phase = when (status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.MUXING -> DownloadBatch.Phase.DOWNLOADING
                DownloadStatus.QUEUED -> DownloadBatch.Phase.QUEUED
                DownloadStatus.PAUSED -> if (wifiOnly) DownloadBatch.Phase.PAUSED_RULE else DownloadBatch.Phase.PAUSED
                else -> DownloadBatch.Phase.PAUSED
            },
            errored = status == DownloadStatus.ERROR,
        )

        private fun stableNotificationIdFor(downloadId: String): Int =
            downloadIdToNotificationId.getOrPut(downloadId) {
                val next = nextItemNotificationId.getAndIncrement()
                if (next >= 54999) {
                    nextItemNotificationId.set(4200)
                }
                next
            }

        private fun completionNotificationIdFor(key: String): Int =
            55000 + (nextEventNotificationId.getAndIncrement() % 30000)

        private fun errorNotificationIdFor(key: String): Int =
            85000 + (nextEventNotificationId.getAndIncrement() % 30000)

        @Volatile
        private var cachedLogoRef: java.lang.ref.WeakReference<Bitmap>? = null

        private fun getCachedLogo(context: Context): Bitmap? {
            cachedLogoRef?.get()?.takeIf { !it.isRecycled }?.let { return it }
            val decoded = runCatching {
                BitmapFactory.decodeResource(context.applicationContext.resources, R.mipmap.ic_launcher)
            }.getOrNull()
            if (decoded != null) {
                cachedLogoRef = java.lang.ref.WeakReference(decoded)
            }
            return decoded
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ACTIVE, "Active Downloads", NotificationManager.IMPORTANCE_LOW)
                )
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_COMPLETE, "Completed Downloads", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
        }

        fun recordBatchCompletion(
            context: Context,
            downloadId: String,
            fileName: String,
            sizeBytes: Long,
            isVideo: Boolean,
            settings: UdmSettings,
        ) {
            if (!settings.notificationsEnabled || !settings.notifyOnComplete) return
            completionBatch.recordSaved(
                key = "d:$downloadId",
                name = fileName,
                size = sizeBytes,
                kind = if (isVideo) DownloadBatch.Kind.VIDEO else DownloadBatch.Kind.LINK,
                nowMs = System.currentTimeMillis(),
            )
            // If foreground service isn't running to observe idle edge, flush right away.
            if (!isRunning) {
                completionBatch.flush()?.let { postBatchDone(context, it, settings) }
            }
        }

        private fun postBatchDone(context: Context, done: DownloadBatch.Done, settings: UdmSettings) {
            if (!settings.notificationsEnabled || !settings.notifyOnComplete || done.saved.isEmpty()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            ensureChannels(context)
            val names = done.saved.map { it.name }
            val single = done.saved.size == 1 && done.stopped == 0 && done.paused == 0
            val title = DownloadNoticeText.batchTitle(names, done.stopped, done.paused)
            val text = DownloadNoticeText.batchText(
                saved = names,
                sizeBytes = if (single) done.saved[0].size else 0L,
                single = single,
            )
            val openIntent = PendingIntent.getActivity(
                context, 54997,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val logo = getCachedLogo(context)
            val notif = NotificationCompat.Builder(context, CHANNEL_COMPLETE)
                .setSmallIcon(R.drawable.ic_stat_download)
                .apply { logo?.let { setLargeIcon(it) } }
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .build()
            nm.notify(completionNotificationIdFor(names.joinToString("|")), notif)
        }

        fun notifyContinueAfterRestart(context: Context, activeCount: Int) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            ensureChannels(context)
            val openIntent = PendingIntent.getActivity(
                context, 54995,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val logo = getCachedLogo(context)
            val notif = NotificationCompat.Builder(context, CHANNEL_COMPLETE)
                .setSmallIcon(R.drawable.ic_stat_download)
                .apply { logo?.let { setLargeIcon(it) } }
                .setContentTitle(RestartEntryPolicy.reminderTitle(activeCount))
                .setContentText("Android paused background work after restart.")
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .build()
            nm.notify(54995, notif)
        }

        fun notifyFeedMatches(context: Context, count: Int, settings: UdmSettings) {
            if (!settings.notificationsEnabled || count <= 0) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            ensureChannels(context)
            val openIntent = PendingIntent.getActivity(
                context, 54994,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val logo = getCachedLogo(context)
            val title = if (count == 1) "1 new feed download queued" else "$count new feed downloads queued"
            val notif = NotificationCompat.Builder(context, CHANNEL_COMPLETE)
                .setSmallIcon(R.drawable.ic_stat_download)
                .apply { logo?.let { setLargeIcon(it) } }
                .setContentTitle(title)
                .setContentText("Matched your RSS auto-download rule.")
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .build()
            nm.notify(54994, notif)
        }

        fun notifyCompletion(context: Context, fileName: String, settings: UdmSettings) {
            if (!settings.notificationsEnabled || !settings.notifyOnComplete) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return

            ensureChannels(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val logo = getCachedLogo(context)
            val notif = NotificationCompat.Builder(context, CHANNEL_COMPLETE)
                .setSmallIcon(R.drawable.ic_stat_download)
                .apply { logo?.let { setLargeIcon(it) } }
                .setContentTitle("Download finished")
                .setContentText(fileName)
                .setAutoCancel(true)
                .build()
            nm.notify(completionNotificationIdFor("$fileName|${System.currentTimeMillis() / 2000}"), notif)
        }

        fun notifyError(context: Context, fileName: String, errorMsg: String, settings: UdmSettings) {
            if (!settings.notificationsEnabled || !settings.notifyOnError) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return

            ensureChannels(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val logo = getCachedLogo(context)
            val notif = NotificationCompat.Builder(context, CHANNEL_COMPLETE)
                .setSmallIcon(R.drawable.ic_stat_download)
                .apply { logo?.let { setLargeIcon(it) } }
                .setContentTitle("Download failed: $fileName")
                .setContentText(errorMsg.ifBlank { "Tap Transfers to retry or refresh link" })
                .setAutoCancel(true)
                .build()
            nm.notify(errorNotificationIdFor("$fileName|$errorMsg"), notif)
        }

        fun notifyQueueComplete(context: Context, completedCount: Int, settings: UdmSettings) {
            if (!settings.notificationsEnabled) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return

            ensureChannels(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val logo = getCachedLogo(context)
            val body = if (completedCount == 1) {
                "1 queued download finished."
            } else {
                "$completedCount queued downloads finished."
            }
            val notif = NotificationCompat.Builder(context, CHANNEL_COMPLETE)
                .setSmallIcon(R.drawable.ic_stat_download)
                .apply { logo?.let { setLargeIcon(it) } }
                .setContentTitle("Queue complete")
                .setContentText(body)
                .setAutoCancel(true)
                .build()
            nm.notify(54998, notif)
        }

        private fun formatProgressLine(
            item: DownloadEntity,
            pct: Int,
            telemetry: DownloadLiveTelemetry? = null
        ): String {
            if (item.status == DownloadStatus.MUXING) {
                val stageLabel = telemetry?.stage?.label
                    ?: item.errorMessage.takeIf { it.isNotBlank() }
                    ?: "Merging"
                val processed = telemetry?.processedBytes ?: 0L
                val total = telemetry?.totalBytes ?: -1L
                return buildString {
                    append(stageLabel)
                    if (pct >= 0) append(" • $pct%")
                    if (total > 0L && processed > 0L) {
                        append(" • ${formatBytes(processed)} / ${formatBytes(total)}")
                    } else if (processed > 0L) {
                        append(" • ${formatBytes(processed)}")
                    }
                }
            }
            val doneBytes = telemetry?.processedBytes?.takeIf { it > 0L } ?: item.downloadedBytes
            val totalBytes = telemetry?.totalBytes?.takeIf { it > 0L } ?: item.totalBytes
            val liveSpeed = telemetry?.networkSpeedBps?.takeIf { telemetry.isNetworkActive } ?: item.speedBytesPerSec
            val done = formatBytes(doneBytes)
            val sizePart = if (totalBytes > 0L && pct >= 0) "$done / ${formatBytes(totalBytes)} ($pct%)" else done
            val speedPart = formatSpeed(liveSpeed)
            val etaPart = formatEta(doneBytes, totalBytes, liveSpeed)
            return if (etaPart != null) "$sizePart • $speedPart • $etaPart" else "$sizePart • $speedPart"
        }

        private fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "0 B"
            val kb = bytes / 1024.0
            val mb = kb / 1024.0
            val gb = mb / 1024.0
            return when {
                gb >= 1.0 -> "%.2f GB".format(gb)
                mb >= 1.0 -> "%.1f MB".format(mb)
                kb >= 1.0 -> "%.0f KB".format(kb)
                else -> "$bytes B"
            }
        }

        private fun formatEta(downloadedBytes: Long, totalBytes: Long, speedBytesPerSec: Long): String? {
            if (speedBytesPerSec <= 0L || totalBytes <= 0L) return null
            val rem = (totalBytes - downloadedBytes).coerceAtLeast(0L)
            val sec = (rem / speedBytesPerSec).coerceAtLeast(1L)
            val m = sec / 60L
            val s = sec % 60L
            return if (m > 0L) "${m}m ${s}s" else "${s}s"
        }

        private fun formatSpeed(bytesPerSec: Long): String =
            DownloadProgressTracker.formatSpeed(bytesPerSec)
    }
}
