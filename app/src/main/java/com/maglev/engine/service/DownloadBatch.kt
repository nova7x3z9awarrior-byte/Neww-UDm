/*
 * Ported from Kaos599/Maglev service/DownloadNoticeModel.kt (DownloadBatch)
 * and service/DownloadNoticeText.kt (batch copy) (GPL-3.0).
 */
package com.maglev.engine.service

import java.util.Locale

object DownloadNoticeText {
    const val SEP = " · "
    const val BATCH_LINES = 5

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.1f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    /** The sound line. [stopped] and [paused] are the batch's items that didn't make it. */
    fun batchTitle(saved: List<String>, stopped: Int, paused: Int): String = when {
        stopped == 0 && paused == 0 && saved.size == 1 -> saved[0]
        stopped == 0 && paused == 0 -> "All saved$SEP${saved.size} files"
        else -> listOfNotNull(
            "${saved.size} saved",
            if (stopped > 0) "$stopped stopped" else null,
            if (paused > 0) "$paused paused" else null,
        ).joinToString(SEP)
    }

    /** "Saved · 1.4 GB" for one file, else the names, comma-separated. */
    fun batchText(saved: List<String>, sizeBytes: Long, single: Boolean): String =
        if (single) {
            val sz = formatSize(sizeBytes)
            if (sz.isNotEmpty()) "Saved$SEP$sz" else "Saved"
        } else {
            saved.joinToString(", ")
        }

    fun batchPublic(savedCount: Int, allSaved: Boolean): String = when {
        savedCount == 1 -> "1 file saved"
        allSaved -> "All saved$SEP$savedCount files"
        else -> "$savedCount files saved"
    }
}

/**
 * Counts what finishes while things are on the way, so one notification with one sound can say so when it is over.
 * A batch opens when something is on the way or a finish is seen, and ends when nothing is on the way.
 */
class DownloadBatch {
    enum class Kind { VIDEO, LINK }
    enum class Phase { DOWNLOADING, QUEUED, PAUSED, PAUSED_RULE }

    data class Item(
        val key: String,
        val name: String,
        val kind: Kind,
        val phase: Phase,
        val errored: Boolean = false,
    )

    data class Saved(val key: String, val name: String, val size: Long, val kind: Kind, val at: Long)

    data class Done(
        val saved: List<Saved>,
        val stopped: Int,
        val paused: Int,
        val stoppedKeys: Set<String> = emptySet(),
        val pausedKeys: Set<String> = emptySet(),
    ) {
        fun without(key: String): Done {
            val s = stoppedKeys - key
            val p = pausedKeys - key
            return Done(
                saved = saved.filter { it.key != key },
                stopped = if (stoppedKeys.isEmpty()) stopped else s.size,
                paused = if (pausedKeys.isEmpty()) paused else p.size,
                stoppedKeys = s,
                pausedKeys = p,
            )
        }

        fun names(key: String): Boolean = key in stoppedKeys || key in pausedKeys || saved.any { it.key == key }
    }

    private var open = false
    private val saved = ArrayList<Saved>()
    private val seen = HashSet<String>()
    private val stoppedKeys = HashSet<String>()

    @Synchronized
    fun recordSaved(key: String, name: String, size: Long, kind: Kind, nowMs: Long) {
        if (saved.any { it.key == key }) return
        open = true
        saved.add(Saved(key, name, size, kind, nowMs))
    }

    @Synchronized
    fun forget(key: String): Boolean = saved.removeAll { it.key == key }

    @Synchronized
    fun savedSnapshot(): List<Saved> = ArrayList(saved)

    @Synchronized
    fun isOpen(): Boolean = open

    private fun doneOf(items: List<Item>): Done {
        val paused = items.filter { !it.errored && it.phase == Phase.PAUSED && it.key in seen }.map { it.key }.toSet()
        return Done(ArrayList(saved), stoppedKeys.size, paused.size, HashSet(stoppedKeys), paused)
    }

    private fun reset() {
        open = false
        saved.clear()
        seen.clear()
        stoppedKeys.clear()
    }

    @Synchronized
    fun observe(items: List<Item>, nowMs: Long): Done? {
        val holding = items.filter {
            !it.errored && when (it.phase) {
                Phase.DOWNLOADING, Phase.QUEUED, Phase.PAUSED_RULE -> true
                else -> false
            }
        }
        if (holding.isNotEmpty()) {
            open = true
            holding.forEach { seen.add(it.key) }
        }
        for (i in items) if (i.errored && i.key in seen) stoppedKeys.add(i.key)
        if (!open) return null
        if (holding.isEmpty()) {
            val d = if (saved.isNotEmpty()) doneOf(items) else null
            reset()
            return d
        }
        // A stalled or waiting item holds the batch open for hours: the finished files are told after 10 minutes.
        if (saved.isNotEmpty() && nowMs - saved[0].at >= QUIET_FLUSH_MS) {
            val d = doneOf(items)
            saved.clear()
            stoppedKeys.clear()
            return d
        }
        return null
    }

    @Synchronized
    fun flush(items: List<Item> = emptyList()): Done? {
        val d = if (saved.isNotEmpty()) doneOf(items) else null
        reset()
        return d
    }

    companion object {
        const val QUIET_FLUSH_MS = 10 * 60_000L
    }
}
