package com.maglev.engine.storage

import android.util.Log
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Whether the index of a plain MP4 fits in memory, looked up before Media3 opens the file.
 *
 * Media3's `Mp4Extractor` reads the whole index at once and turns it into arrays with an entry for every picture and piece of
 * sound. 12 hours at 60 frames a second and their sound keep 142 MB that way, and Android gives an app 96 to 512 MB for
 * everything. Running out there is not only the join's problem: whatever any other thread of Maglev allocates next fails
 * too, and Android closes the app. The sizes below are what Media3 1.11.1 allocates in `BoxParser.parseStbl` and
 * `Mp4Extractor.calculateAccumulatedSampleSizes`; LongPartTest compares them with what it really keeps.
 *
 * Fragmented MP4, WebM and MPEG-TS are read a piece at a time. Their index lists nothing or is absent, so they always fit. Only a
 * file made to do harm has a large index that lists nothing, and that one is held against the free memory too.
 */
internal object Mp4IndexMemory {
    /** Bytes of memory: [opening] at most while Media3 reads the index, of which [open] stay until the file is closed. */
    class Need(val opening: Long, val open: Long)

    private const val TAG = "Mp4IndexMemory"

    /** Place (8), size (4), time (8) and flags (4) of a sample, and the bytes to read before it (8). */
    private const val PER_SAMPLE = 32L

    /**
     * With an edit list Media3 writes the times into a new array, or changes them in place. Only a list that cuts samples out
     * makes it copy the other tables too. Which one it is takes every sample's time to tell, so that copy is not counted: it
     * is smaller than what [fits] keeps free.
     */
    private const val EDITED_TIME = 8L

    /** The number of a key frame, in the array that stays. */
    private const val PER_KEY = 4L

    /** The same number while it is collected in a growing list of objects, twice when the track has edits. */
    private const val KEY_SCRATCH = 64L

    /** The index of a file that is read a piece at a time is a few KB. Up to this much is opened without a look at the memory. */
    private const val SMALL = 1024 * 1024L

    /** More boxes than any video has in front of its index and in it. A file made to be read forever has more. */
    private const val MAX_BOXES = 50_000

    /** For a file with more boxes than that: it never fits. */
    private val ENDLESS = Need(Long.MAX_VALUE / 2, Long.MAX_VALUE / 2)

    private class TooManyBoxes : Exception()

    /**
     * Runs [read], which opens [file], or throws [StreamMuxer.NoMemory] when its index would leave the rest of Maglev too
     * little memory. Files with an index open one at a time: two that look at the same free memory would both take it.
     */
    fun whenItFits(file: FileChannel, read: () -> Unit) {
        val need = need(file)
        if (need == null || (need.open == 0L && need.opening <= SMALL)) return read()
        synchronized(this) {
            if (!fits(need)) {
                Log.w(TAG, "The index of a part doesn't fit in memory")
                throw StreamMuxer.NoMemory()
            }
            read()
        }
    }

    /**
     * True when a quarter of the heap stays free beside [need], or as much as the index itself when that is less, so a short
     * video is never refused.
     */
    fun fits(need: Need): Boolean {
        val wanted = need.opening + minOf(need.opening, Runtime.getRuntime().maxMemory() / 4)
        if (wanted <= free()) return true
        // What nobody uses any more still counts as taken until it is collected.
        Runtime.getRuntime().gc()
        return wanted <= free()
    }

    private fun free(): Long = Runtime.getRuntime().let { it.maxMemory() - (it.totalMemory() - it.freeMemory()) }

    /** Null when [file] is not an MP4 or can't be read: opening it says what is wrong. The position in it doesn't move. */
    fun need(file: FileChannel): Need? = try {
        Walk(file).need()
    } catch (_: IOException) {
        null
    } catch (_: TooManyBoxes) {
        ENDLESS
    }

    private class Box(val name: String, val start: Long, val body: Long, val end: Long)

    /** One look through the headers of the boxes in [file]. */
    private class Walk(private val file: FileChannel) {
        private var seen = 0

        /**
         * Any file is looked through, whatever it starts with. In one that isn't an MP4 the first bytes read as a size lead to
         * its end or to a place that says nothing, and no index is found.
         */
        fun need(): Need? {
            val moov = boxes(0, file.size()).firstOrNull { it.name == "moov" } ?: return null
            var open = 0L
            var scratch = 0L
            for (trak in inside(moov).filter { it.name == "trak" }) {
                val table = listOf("mdia", "minf", "stbl").fold<String, Box?>(trak) { box, name -> box?.let { child(it, name) } } ?: continue
                var samples = 0L
                var keys = 0L
                for (box in inside(table)) {
                    // Both forms of the size table have the count behind the version and one more field.
                    if (box.name == "stsz" || box.name == "stz2") samples = maxOf(samples, number(box.body + 8))
                    if (box.name == "stss") keys = maxOf(keys, number(box.body + 4))
                }
                keys = minOf(keys, samples)
                open += samples * PER_SAMPLE + keys * PER_KEY
                val edited = if (child(trak, "edts") != null) samples * EDITED_TIME else 0L
                scratch = maxOf(scratch, edited + keys * KEY_SCRATCH)
            }
            // The boxes themselves stay in memory until every table is made from them.
            return Need(moov.end - moov.start + open + scratch, open)
        }

        private fun inside(box: Box): Sequence<Box> = boxes(box.body, box.end)

        private fun child(box: Box, name: String): Box? = inside(box).firstOrNull { it.name == name }

        /**
         * The boxes between [from] and [to]. Only their headers are read. A box that claims to go on behind [to] ends there:
         * with many of those, each would otherwise be searched through all that follow it.
         */
        private fun boxes(from: Long, to: Long): Sequence<Box> = sequence {
            var at = from
            while (to - at >= 8) {
                if (++seen > MAX_BOXES) throw TooManyBoxes()
                val head = bytes(at, 8) ?: break
                val name = String(head.array(), 4, 4, Charsets.ISO_8859_1)
                val short = head.getInt(0).toLong() and 0xFFFFFFFFL
                // 1 means the size follows in 64 bits, 0 that the box goes on to the end.
                val long = if (short == 1L) bytes(at + 8, 8) ?: break else null
                val header = if (long == null) 8 else 16
                var size = long?.getLong(0) ?: if (short == 0L) to - at else short
                if (size < header) {
                    // Some writers leave a "free" box that is smaller than its own header. Media3 reads it as an empty one.
                    if (name != "free" || long != null) break
                    size = 8
                }
                val end = at + minOf(size, to - at)
                yield(Box(name, at, at + header, end))
                at = end
            }
        }

        private fun number(at: Long): Long = (bytes(at, 4)?.getInt(0) ?: 0).toLong() and 0xFFFFFFFFL

        private fun bytes(at: Long, n: Int): ByteBuffer? {
            val b = ByteBuffer.allocate(n)
            while (b.hasRemaining()) if (file.read(b, at + b.position()) < 0) return null
            return b
        }
    }
}
