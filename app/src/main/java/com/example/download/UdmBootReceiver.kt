/*
 * Ported from Kaos599/Maglev BootReceiver.kt and RestartEntry.kt (GPL-3.0).
 * Intentionally NOT directBootAware so WorkManager initializes cleanly after unlock.
 */
package com.example.download

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.maglev.engine.RestartEntryKind
import com.maglev.engine.RestartEntryPolicy
import com.maglev.engine.RestartPrefs

class UdmBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val kind = when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED -> RestartEntryKind.BootCompleted
            Intent.ACTION_MY_PACKAGE_REPLACED -> RestartEntryKind.PackageReplaced
            else -> return
        }
        val appContext = context.applicationContext
        try {
            UdmFeedScheduler.apply(appContext)
            val input = RestartPrefs.input(appContext)
            val plan = RestartEntryPolicy.plan(
                kind = kind,
                input = input,
                resumeAfterRestart = RestartPrefs.resumeAfterRestart(appContext),
                useSpecialUse = false, // UDM uses dataSync FGS (Play-compliant)
                sdk = Build.VERSION.SDK_INT,
            )
            var started = false
            if (plan.start) {
                started = runCatching {
                    ContextCompat.startForegroundService(
                        appContext,
                        Intent(appContext, DownloadForegroundService::class.java).apply {
                            action = DownloadForegroundService.ACTION_START
                        },
                    )
                    true
                }.getOrDefault(false)
            }
            if (plan.remind && !started) {
                DownloadForegroundService.notifyContinueAfterRestart(appContext, input.activeTorrents)
            }
        } catch (t: Throwable) {
            Log.w("UdmBootReceiver", "restart entry $kind failed", t)
        }
    }
}
