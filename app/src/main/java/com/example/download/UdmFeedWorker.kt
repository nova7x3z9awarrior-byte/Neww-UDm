/*
 * Ported from Kaos599/Maglev feeds/FeedScheduler.kt and feeds/FeedWorker.kt (GPL-3.0).
 * Wired directly to UDM's DownloadEngine (HTTP/S only — no torrent/magnet queueing).
 */
package com.example.download

import android.content.Context
import android.util.Log
import android.util.Xml
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.UdmApplication
import com.maglev.engine.feeds.FeedConfig
import com.maglev.engine.feeds.FeedEpisodes
import com.maglev.engine.feeds.FeedItem
import com.maglev.engine.feeds.FeedParser
import com.maglev.engine.feeds.FeedRuleMatcher
import com.maglev.engine.feeds.FeedSource
import com.maglev.engine.feeds.FeedStore
import com.maglev.engine.feeds.PendingAdd
import com.maglev.engine.util.OwnNetwork
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit

object UdmFeedScheduler {
    const val UNIQUE_PERIODIC = "maglev-feeds"
    const val UNIQUE_NOW = "maglev-feeds-now"

    private fun constraints(c: Context): Constraints {
        val wifiOnly = runCatching {
            val app = c.applicationContext as? UdmApplication
            app?.settingsRepository?.let {
                c.getSharedPreferences("udm_feed_prefs", Context.MODE_PRIVATE).getBoolean("wifiOnly", false)
            } ?: false
        }.getOrDefault(false)
        return Constraints.Builder()
            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()
    }

    fun setWifiOnly(c: Context, wifiOnly: Boolean) {
        c.getSharedPreferences("udm_feed_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("wifiOnly", wifiOnly).apply()
    }

    /** Enqueues or updates the periodic work, or cancels it when automation is off. Safe to call often. */
    fun apply(c: Context) {
        try {
            val wm = WorkManager.getInstance(c)
            val cfg = FeedStore.config(c)
            if (!cfg.enabled || cfg.feeds.isEmpty()) {
                wm.cancelUniqueWork(UNIQUE_PERIODIC)
                return
            }
            val req = PeriodicWorkRequest.Builder(
                UdmFeedWorker::class.java,
                cfg.intervalMins.toLong().coerceAtLeast(15L),
                TimeUnit.MINUTES,
            )
                .setConstraints(constraints(c))
                .build()
            wm.enqueueUniquePeriodicWork(UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
        } catch (e: Exception) {
            Log.w("UdmFeeds", "could not schedule feeds: ${e.message}")
        }
    }

    fun runNow(c: Context): Boolean = try {
        val req = OneTimeWorkRequest.Builder(UdmFeedWorker::class.java)
            .setConstraints(constraints(c))
            .build()
        WorkManager.getInstance(c).enqueueUniqueWork(UNIQUE_NOW, ExistingWorkPolicy.REPLACE, req)
        true
    } catch (_: Exception) {
        false
    }
}

class UdmFeedWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "UdmFeeds"
        private const val TIMEOUT_MS = 15_000
        private const val MAX_BYTES = 2 * 1024 * 1024

        /** Downloads at most [MAX_BYTES]. Returns null on any failure or when the cap is exceeded. */
        fun fetch(url: String): ByteArray? {
            var conn: HttpURLConnection? = null
            return try {
                conn = OwnNetwork.open(url, null, TIMEOUT_MS)
                if (conn.responseCode !in 200..299) return null
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_BYTES) return null
                    }
                }
                out.toByteArray()
            } catch (_: Exception) {
                null
            } finally {
                conn?.disconnect()
            }
        }

        fun parse(bytes: ByteArray): List<FeedItem>? = try {
            val p = Xml.newPullParser()
            p.setInput(ByteArrayInputStream(bytes), null)
            FeedParser.parse(p)
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun doWork(): Result {
        val c = applicationContext
        val cfg = FeedStore.config(c)
        if (!cfg.enabled || cfg.feeds.isEmpty()) return Result.success()

        var error: String? = null
        val queued = ArrayList<PendingAdd>()
        val queuedBefore = FeedStore.pending(c)
        val episodes = HashMap<String, MutableSet<String>>()

        for (feed in cfg.feeds) {
            try {
                val bytes = fetch(feed.url)
                val items = bytes?.let { parse(it) }
                if (items == null) {
                    error = "Could not read ${feed.name}."
                    continue
                }
                queued.addAll(process(c, cfg, feed, items, queuedBefore, episodes))
            } catch (t: Throwable) {
                Log.w(TAG, "feed ${feed.id} failed", t)
                error = "Could not read ${feed.name}."
            }
        }

        FeedStore.enqueue(c, queued)
        val pending = FeedStore.pending(c)
        val drained = drainPending(c, pending)
        FeedStore.recordRun(c, error, drained)
        return Result.success()
    }

    private fun process(
        c: Context,
        cfg: FeedConfig,
        feed: FeedSource,
        items: List<FeedItem>,
        queuedBefore: List<PendingAdd>,
        episodes: MutableMap<String, MutableSet<String>>,
    ): List<PendingAdd> {
        val seen = FeedStore.seen(c, feed.id)
        val keys = items.map { FeedStore.seenKey(feed.id, it) }
        if (seen == null) {
            // First fetch of a feed: remember everything, add nothing.
            FeedStore.saveSeen(c, feed.id, keys)
            return emptyList()
        }
        val seenSet = HashSet(seen)
        val ownFeed = OwnNetwork.isOwnLink(feed.url, true)
        val rules = cfg.rules.filter { it.enabled && (it.feedIds.isEmpty() || it.feedIds.contains(feed.id)) }
        val out = ArrayList<PendingAdd>()

        // Walk oldest first so "new_only" keeps the earliest release of an episode.
        for (i in items.indices.reversed()) {
            val item = items[i]
            val key = keys[i]
            if (seenSet.contains(key)) continue
            seen.add(key)
            val source = item.source
                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?.takeUnless { !ownFeed && OwnNetwork.isOwnLink(it, false) }
                ?: continue
            for (rule in rules) {
                val eps = episodes.getOrPut(rule.id) {
                    FeedStore.seenEpisodes(c, rule.id).apply {
                        addAll(FeedEpisodes.inFlight(queuedBefore, rule.id))
                    }
                }
                if (!FeedRuleMatcher.matches(rule, item.title, eps)) continue
                FeedRuleMatcher.episodeIdentity(item.title)?.let { eps.add(it) }
                out.add(PendingAdd(feed.id, rule.id, rule.name, item.title, source, rule.startPaused))
                break
            }
        }
        FeedStore.saveSeen(c, feed.id, seen)
        return out
    }

    private suspend fun drainPending(c: Context, pending: List<PendingAdd>): Int {
        if (pending.isEmpty()) return 0
        val app = c.applicationContext as? UdmApplication ?: return 0
        val engine = app.downloadEngine
        val settings = app.settingsRepository.getCurrent()
        val done = ArrayList<PendingAdd>()
        for (entry in pending) {
            val url = entry.source
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                done.add(entry)
                continue
            }
            val lower = url.substringBefore('?').substringBefore('#').lowercase()
            val isHls = lower.endsWith(".m3u8")
            val fileName = entry.title.takeIf { it.isNotBlank() }
                ?.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                ?.trim()
                ?.take(120)
                ?: DownloadEngine.inferFileName(url, isHls)
            engine.startNewDownload(
                url = url,
                fileName = fileName,
                isHls = isHls,
                customFolder = settings.storagePath,
            )
            done.add(entry)
        }
        if (done.isNotEmpty()) {
            FeedStore.remove(c, done)
            DownloadForegroundService.notifyFeedMatches(c, done.size, settings)
        }
        return done.size
    }
}
