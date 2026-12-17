package com.example.download

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.UdmApplication
import com.example.data.local.DownloadStatus
import com.example.data.preferences.UdmSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class DownloadForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
        val app = application as UdmApplication
        scope.launch {
            app.downloadEngine.downloadsFlow.collectLatest { items ->
                val active = items.filter {
                    it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.MUXING
                }
                if (active.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    val totalSpeed = active.sumOf { it.speedBytesPerSec }
                    val totalBytes = active.sumOf { it.totalBytes.coerceAtLeast(0L) }
                    val doneBytes = active.sumOf { it.downloadedBytes }
                    val pct = if (totalBytes > 0L) ((doneBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else -1
                    updateNotification(active.size, totalSpeed, pct)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_ALL -> {
                (application as UdmApplication).downloadEngine.pauseAll()
                return START_NOT_STICKY
            }
            else -> {
                startForegroundWithSummary(1, 0L, -1)
                return START_NOT_STICKY
            }
        }
    }

    private fun startForegroundWithSummary(count: Int, speedBytes: Long, progressPct: Int) {
        val notification = buildNotification(count, speedBytes, progressPct)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun updateNotification(count: Int, speedBytes: Long, progressPct: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(count, speedBytes, progressPct))
    }

    private fun buildNotification(count: Int, speedBytes: Long, progressPct: Int): android.app.Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this, 1,
            Intent(this, DownloadForegroundService::class.java).apply { action = ACTION_PAUSE_ALL },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val speedText = if (speedBytes > 0L) formatSpeed(speedBytes) else "Starting..."
        return NotificationCompat.Builder(this, CHANNEL_ACTIVE)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("Downloading $count file${if (count > 1) "s" else ""}")
            .setContentText(speedText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setProgress(100, progressPct.coerceAtLeast(0), progressPct < 0)
            .addAction(0, "Pause all", pauseIntent)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.example.udm.ACTION_START"
        const val ACTION_STOP = "com.example.udm.ACTION_STOP"
        const val ACTION_PAUSE_ALL = "com.example.udm.ACTION_PAUSE_ALL"
        private const val CHANNEL_ACTIVE = "udm_downloads_active"
        private const val CHANNEL_COMPLETE = "udm_downloads_complete"
        private const val NOTIFICATION_ID = 4101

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

        fun notifyCompletion(context: Context, fileName: String, settings: UdmSettings) {
            if (!settings.notificationsEnabled || !settings.notifyOnComplete) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return

            ensureChannels(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notif = NotificationCompat.Builder(context, CHANNEL_COMPLETE)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setContentTitle("Download finished")
                .setContentText(fileName)
                .setAutoCancel(true)
                .build()
            nm.notify(fileName.hashCode(), notif)
        }

        fun notifyError(context: Context, fileName: String, errorMsg: String, settings: UdmSettings) {
            if (!settings.notificationsEnabled || !settings.notifyOnError) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return

            ensureChannels(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notif = NotificationCompat.Builder(context, CHANNEL_COMPLETE)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setContentTitle("Download failed: $fileName")
                .setContentText(errorMsg.ifBlank { "Tap Transfers to retry or refresh link" })
                .setAutoCancel(true)
                .build()
            nm.notify(("err_$fileName").hashCode(), notif)
        }

        private fun formatSpeed(bytesPerSec: Long): String {
            val mb = bytesPerSec / (1024.0 * 1024.0)
            return if (mb >= 1.0) "%.1f MB/s".format(mb) else "${bytesPerSec / 1024} KB/s"
        }
    }
}
