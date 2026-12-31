package com.maglev.engine.storage

import java.io.File

/**
 * Free space for joins that run side by side. A join writes for minutes, so two that each look at the free space as they
 * start would both find room for one and fill the phone together. Each one holds what it will still write, and the next one
 * sees the free space without it.
 */
internal class JoinSpace(private val volumeOf: (folder: File) -> Volume?, private val pause: () -> Unit) {
    /** Two folders with the same [total] are on the same volume: shared and app storage report the same one. */
    data class Volume(val free: Long, val total: Long)

    /** [bytes] that will be in [file] when the join is done; what is already there is no longer free, so it isn't held. */
    private class Part(val file: File?, val bytes: Long, val total: Long) {
        fun left(): Long = maxOf(0L, bytes - (file?.length() ?: 0L))
    }

    private val held = ArrayList<Part>()

    private fun freeOf(v: Volume): Long = v.free - held.filter { it.total == v.total }.sumOf { it.left() }

    private fun hold(parts: List<Part>): AutoCloseable {
        held.addAll(parts)
        return AutoCloseable { synchronized(held) { held.removeAll(parts) } }
    }

    /** Room for the join in app storage ([work]) and its copy in the save folder ([out]), or null when there isn't. */
    fun forTwo(work: File, out: File, need: Long): AutoCloseable? = synchronized(held) {
        val w = work.parentFile?.let(volumeOf)
        val d = out.parentFile?.let(volumeOf)
        if (w == null || d == null || !StreamMuxer.roomForWork(need, freeOf(w), w.total, freeOf(d), d.total)) null
        else hold(listOf(Part(work, need, w.total), Part(out, need, d.total)))
    }

    /**
     * Room for the join in the save folder only ([out]), and for its index in [index] when that is another volume (the save
     * folder is on an SD card). Waits while another join holds space there, since that one gives back its parts when it is
     * done. Null when there isn't enough with no other join running. A folder Android can't measure is tried.
     */
    fun forOne(out: File, need: Long, index: File?): AutoCloseable? {
        var checksLeft = 0
        while (true) {
            synchronized(held) {
                val d = out.parentFile?.let(volumeOf)
                val i = index?.let(volumeOf)?.takeIf { d != null && it.total != d.total }
                val fits = StreamMuxer.roomForDirect(need, d?.let { freeOf(it) }) && (i == null || StreamMuxer.roomForIndex(need, freeOf(i)))
                if (fits) return hold(listOfNotNull(d?.let { Part(out, need + need / 100, it.total) }, i?.let { Part(null, need / 100, it.total) }))
                val others = held.any { it.total == d?.total || it.total == i?.total }
                if (!others && checksLeft == 0) return null
                // A join lets go a moment before the engine deletes its parts.
                checksLeft = if (others) CHECKS_AFTER_OTHERS else checksLeft - 1
            }
            pause()
        }
    }

    private companion object {
        const val CHECKS_AFTER_OTHERS = 3
    }
}
