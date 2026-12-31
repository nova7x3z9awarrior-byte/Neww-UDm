package com.maglev.engine.storage

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Util
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.AnnexBToAvccConverter
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.ByteBufferAllocator
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel
import java.util.IllformedLocaleException
import java.util.Locale
import java.util.MissingResourceException

/**
 * Writes pictures and sound into one plain MP4 with the same small amount of memory however long the video is.
 *
 * An MP4 ends with an index: the size, time and place of every sample. Media3's `Mp4Muxer` keeps that index as Java
 * objects until the end and builds it several times over, so a 12 hour video at 60 frames a second (4.5 million
 * samples) fills the 192 to 256 MB Android gives an app. The next thing any thread of the app allocates then fails,
 * and Android closes the app. Here the index goes to unnamed temp files as it grows, and is copied behind the media
 * at the end.
 *
 * The file holds what `Mp4Muxer` would write: the same samples, times and formats in the same order. Only where a track has
 * more than 4 MB in a second (about 34 Mbps) is that second written in several pieces instead of one, so it never has to be
 * in memory whole; below that the two files are the same bytes (Mp4FileWriterTest compares them). `Mp4Muxer` still
 * describes the formats: the first sample of each track goes through it in memory, and only the parts that count samples
 * are written here.
 * Times are 64-bit where a video is too long for the 32-bit field, which `Mp4Muxer` lets wrap around.
 *
 * Not for several threads. [finish] writes the index; without it the file is not a video. [close] frees everything.
 */
internal class Mp4FileWriter(private val out: SeekableMuxerOutput) : AutoCloseable {
    /** Rotation in degrees for players to apply. Set it before the first sample. */
    var rotation = 0

    private val tracks = ArrayList<Track>()

    /** Bytes written so far; the media box is open from [mediaStart] to here. */
    private var position = 0L
    private var mediaStart = 0L

    /** Media3 packs the audio language into mdhd. A rendition can identify it even when its samples do not. */
    fun addTrack(format: Format, audioLanguage: String? = null): Int {
        val tagged = if (MimeTypes.isAudio(format.sampleMimeType)) {
            val language = primaryLanguage(audioLanguage) ?: primaryLanguage(format.language) ?: "und"
            format.buildUpon().setLanguage(language).build()
        } else format
        tracks.add(Track(tagged))
        return tracks.size - 1
    }

    /** Copies the sample, so the caller can use [data] again. A video track starts at its first key frame. */
    fun writeSampleData(track: Int, data: ByteBuffer, info: BufferInfo) {
        val t = tracks[track]
        if (!data.hasRemaining()) return
        val key = info.flags and C.BUFFER_FLAG_KEY_FRAME != 0
        if (t.video && !key && t.head == null) return
        if (t.head == null) t.head = Head.of(t.format, rotation, data.duplicate())
        t.add(data, info.presentationTimeUs, key)
        for (x in tracks) if (x.chunkIsFull()) writeChunk(x)
    }

    private fun writeChunk(t: Track) {
        if (t.chunk.position() == 0) return
        if (position == 0L) {
            val ftyp = t.head!!.ftyp
            write(ByteBuffer.wrap(ftyp))
            mediaStart = position
            // Size 1 means the real size follows in 64 bits; finish() fills it in.
            write(ByteBuffer.allocate(16).putInt(1).put(MDAT).putLong(16).also { it.flip() })
        }
        t.chunkStarts(position)
        t.chunk.flip()
        write(t.chunk)
        t.chunk.clear()
    }

    private fun write(b: ByteBuffer) {
        position += b.remaining()
        while (b.hasRemaining()) out.write(b)
    }

    /** Writes what is left and the index. A writer that got no samples leaves the file empty. */
    fun finish() {
        for (t in tracks) writeChunk(t)
        val used = tracks.filter { it.head != null }
        if (used.isEmpty()) return
        val index = index(used)
        out.setPosition(mediaStart + 8)
        out.write(ByteBuffer.allocate(8).putLong(position - mediaStart).also { it.flip() })
        out.setPosition(position)
        index.writeTo(out)
    }

    private fun index(used: List<Track>): Piece {
        for (t in used) t.settleAll()
        val start = used.minOf { it.firstUs }
        val traks = used.mapIndexed { i, t -> t.trak(i + 1, start) }
        val mvhd = used[0].head!!.mvhd
        ByteBuffer.wrap(mvhd).putInt(mvhd.size - 4, used.size + 1) // the next free track number
        val moov = Box("moov", listOf(Bytes(withDuration(mvhd, 4, used.maxOf { it.movieDuration() }))) + traks)
        if (moov.size > Int.MAX_VALUE) throw IOException("The index is too large for an mp4")
        return moov
    }

    override fun close() {
        for (t in tracks) t.close()
        out.close()
    }

    /** One track: the samples not written yet, and its part of the index. */
    private class Track(val format: Format) : AutoCloseable {
        val video = MimeTypes.isVideo(format.sampleMimeType)

        /** H.264 and H.265 arrive with start codes; an mp4 holds a length in front of each piece instead. */
        private val startCodes = format.sampleMimeType == MimeTypes.VIDEO_H264 || format.sampleMimeType == MimeTypes.VIDEO_H265

        /** Set with the first sample. */
        var head: Head? = null

        var chunk: ByteBuffer = ByteBuffer.allocate(CHUNK_START)
        private var chunkSamples = 0
        private var chunkFirstUs = 0L
        private var chunkLastUs = 0L
        private var chunks = 0
        private var lastChunkSamples = -1
        private var chunkRuns = 0

        private val sizes = Table()
        private val places = Table()
        private val perChunk = Table()
        private val keyFrames = Table()
        private var samples = 0
        private var keys = 0

        // Decode order has no times of its own, so sample n is decoded at the n-th smallest picture time, as in Media3.
        // Pictures are only shuffled within a few frames, so sorting a window of them gives the same as sorting all.
        private val times = LongArray(WINDOW * 2)
        private val sorted = LongArray(WINDOW * 2)
        private var waiting = 0
        private var settled = 0L
        var firstUs = 0L
            private set
        private var lastUs = 0L
        private var shuffled = false
        private var firstDecode = 0L
        private var lastDecode = Long.MIN_VALUE
        private var lastDuration = 0
        private var duration = 0L
        private val durations = Runs()
        private val shifts = Runs()

        private var converted: ByteBuffer = ByteBuffer.allocate(0)
        private val convertInto = ByteBufferAllocator { n ->
            if (converted.capacity() < n) converted = ByteBuffer.allocate(maxOf(n, converted.capacity() * 2))
            converted.clear()
            converted.limit(n)
            converted
        }

        fun add(data: ByteBuffer, timeUs: Long, key: Boolean) {
            val b = if (startCodes) AnnexBToAvccConverter.DEFAULT.process(data, convertInto) else data
            val size = b.remaining()
            if (chunk.remaining() < size) {
                val larger = ByteBuffer.allocate(maxOf(chunk.position() + size, chunk.capacity() * 2))
                chunk.flip()
                chunk = larger.put(chunk)
            }
            chunk.put(b)
            if (chunkSamples++ == 0) chunkFirstUs = timeUs
            chunkLastUs = timeUs
            samples++
            sizes.int(size)
            if (video && key) {
                keyFrames.int(samples)
                keys++
            }
            time(timeUs)
        }

        /** About a second of each track at a time, so players read both without jumping around the file. */
        fun chunkIsFull(): Boolean =
            (chunkSamples > 2 && chunkLastUs - chunkFirstUs > CHUNK_US) || chunk.position() >= CHUNK_BYTES

        fun chunkStarts(position: Long) {
            places.long(position)
            chunks++
            if (chunkSamples != lastChunkSamples) {
                perChunk.int(chunks)
                perChunk.int(chunkSamples)
                perChunk.int(1) // the only sample description
                chunkRuns++
                lastChunkSamples = chunkSamples
            }
            chunkSamples = 0
        }

        private fun time(us: Long) {
            if (samples == 1) firstUs = us else if (us < lastUs) shuffled = true
            lastUs = us
            times[waiting] = us
            var i = waiting++
            while (i > 0 && sorted[i - 1] > us) {
                sorted[i] = sorted[i - 1]
                i--
            }
            sorted[i] = us
            if (waiting == times.size) settle(WINDOW)
        }

        private fun settle(n: Int) {
            for (i in 0 until n) {
                // A time from before the window (a clock that restarts) can't be decoded in the past: it is decoded now
                // and its shift below still puts the picture at its own time.
                val decode = maxOf(ticks(sorted[i]), lastDecode)
                if (settled++ == 0L) {
                    firstDecode = decode
                } else {
                    lastDuration = fits32(decode - lastDecode)
                    addDuration(lastDuration)
                }
                if (video) shifts.add(fits32(ticks(times[i] - firstUs) - (decode - firstDecode)))
                lastDecode = decode
            }
            System.arraycopy(times, n, times, 0, waiting - n)
            System.arraycopy(sorted, n, sorted, 0, waiting - n)
            waiting -= n
        }

        fun settleAll() {
            settle(waiting)
            // Nothing says how long the last sample lasts: as long as the one before. With fewer than 3 that would
            // stretch the track, so it is 0.
            addDuration(if (settled < 3) 0 else lastDuration)
        }

        private fun addDuration(d: Int) {
            durations.add(d)
            duration += d
        }

        private fun fits32(ticks: Long): Int {
            if (ticks < Int.MIN_VALUE || ticks > Int.MAX_VALUE) throw IOException("A gap in the video is too long for an mp4")
            return ticks.toInt()
        }

        private fun ticks(us: Long): Long = scale(us, head!!.timescale, C.MICROS_PER_SECOND)

        private fun durationUs(): Long = scale(duration, C.MICROS_PER_SECOND, head!!.timescale)

        /** In the movie's own clock. */
        fun movieDuration(): Long = scale(durationUs(), head!!.movieTimescale, C.MICROS_PER_SECOND)

        /** This track's box as track [number], in a movie that starts at [startUs]. */
        fun trak(number: Int, startUs: Long): Piece {
            val h = head!!
            ByteBuffer.wrap(h.tkhd).putInt(20, number)
            val index = ArrayList<Piece>()
            index += Bytes(h.stsd)
            index += Box("stts", listOf(ints(0, durations.end()), durations.table))
            if (video && shuffled) index += Box("ctts", listOf(ints(1 shl 24, shifts.end()), shifts.table))
            index += Box("stsz", listOf(ints(0, 0, samples), sizes))
            index += Box("stsc", listOf(ints(0, chunkRuns), perChunk))
            index += Box("co64", listOf(ints(0, chunks), places))
            if (video) index += Box("stss", listOf(ints(0, keys), keyFrames))
            val minf = Box("minf", h.minfStart.map { Bytes(it) } + Box("stbl", index))
            val mdia = Box("mdia", listOf(Bytes(withDuration(h.mdhd, 4, duration)), Bytes(h.hdlr), minf))
            return Box("trak", listOf(Bytes(withDuration(h.tkhd, 8, movieDuration()))) + delay(startUs) + mdia)
        }

        /** An empty edit in front of a track that starts later than the other one. */
        private fun delay(startUs: Long): List<Piece> {
            if (firstUs == startUs) return emptyList()
            val edits = ByteBuffer.allocate(48).putInt(1 shl 24).putInt(2)
                .putLong(scale(firstUs - startUs, head!!.movieTimescale, C.MICROS_PER_SECOND)).putLong(-1).putInt(1 shl 16)
                .putLong(movieDuration()).putLong(0).putInt(1 shl 16)
            return listOf(Box("edts", listOf(Box("elst", listOf(Bytes(edits.array()))))))
        }

        override fun close() {
            for (t in listOf(sizes, places, perChunk, keyFrames, durations.table, shifts.table)) t.close()
        }
    }

    /** The boxes that say what a file and one of its tracks are, taken from an mp4 Media3 writes with one sample. */
    private class Head(
        val ftyp: ByteArray,
        val mvhd: ByteArray,
        val tkhd: ByteArray,
        val mdhd: ByteArray,
        val hdlr: ByteArray,
        /** What stands before the sample table: the media header and where the data is (this file). */
        val minfStart: List<ByteArray>,
        val stsd: ByteArray,
    ) {
        val movieTimescale = ByteBuffer.wrap(mvhd).getInt(20).toLong()
        val timescale = ByteBuffer.wrap(mdhd).getInt(20).toLong()

        companion object {
            fun of(format: Format, rotation: Int, sample: ByteBuffer): Head {
                val mp4 = InMemory()
                val muxer = Mp4Muxer.Builder(mp4).setSampleBatchingEnabled(true).setSampleCopyingEnabled(true)
                    .setAttemptStreamableOutputEnabled(false).build()
                if (rotation != 0) muxer.addMetadataEntry(Mp4OrientationData(rotation))
                muxer.writeSampleData(muxer.addTrack(format), sample, BufferInfo(0L, sample.remaining(), C.BUFFER_FLAG_KEY_FRAME))
                muxer.close()
                val file = boxes(mp4.bytes, 0, mp4.length)
                val moov = file.getValue("moov").inside()
                val trak = moov.getValue("trak").inside()
                val mdia = trak.getValue("mdia").inside()
                val minf = mdia.getValue("minf").inside()
                return Head(
                    file.getValue("ftyp").copy(), moov.getValue("mvhd").copy(), trak.getValue("tkhd").copy(),
                    mdia.getValue("mdhd").copy(), mdia.getValue("hdlr").copy(),
                    minf.filterKeys { it != "stbl" }.values.map { it.copy() },
                    minf.getValue("stbl").inside().getValue("stsd").copy(),
                )
            }

            private class Span(val bytes: ByteArray, val from: Int, val to: Int) {
                fun copy() = bytes.copyOfRange(from, to)
                fun inside() = boxes(bytes, from + 8, to)
            }

            /** The boxes between [from] and [to], by name and in order. */
            private fun boxes(bytes: ByteArray, from: Int, to: Int): Map<String, Span> {
                val b = ByteBuffer.wrap(bytes)
                val found = LinkedHashMap<String, Span>()
                var at = from
                while (to - at >= 8) {
                    val short = b.getInt(at)
                    val size = if (short == 1) b.getLong(at + 8) else short.toLong()
                    if (size < 8 || size > to - at) throw IOException("Unexpected mp4 layout")
                    found[String(bytes, at + 4, 4, Charsets.ISO_8859_1)] = Span(bytes, at, at + size.toInt())
                    at += size.toInt()
                }
                return found
            }
        }
    }

    /** A small file in memory. */
    private class InMemory : SeekableMuxerOutput {
        var bytes = ByteArray(0)
            private set
        var length = 0
            private set
        private var at = 0

        override fun write(src: ByteBuffer): Int {
            val n = src.remaining()
            if (at + n > bytes.size) bytes = bytes.copyOf(maxOf(at + n, bytes.size * 2))
            src.get(bytes, at, n)
            at += n
            length = maxOf(length, at)
            return n
        }

        override fun getPosition() = at.toLong()
        override fun setPosition(position: Long) { at = Math.toIntExact(position) }
        override fun getSize() = length.toLong()
        override fun truncate(size: Long) { length = minOf(length, Math.toIntExact(size)) }
        override fun isOpen() = true
        override fun close() {}
    }

    private interface Piece {
        val size: Long
        fun writeTo(out: WritableByteChannel)
    }

    private class Bytes(private val bytes: ByteArray) : Piece {
        override val size = bytes.size.toLong()
        override fun writeTo(out: WritableByteChannel) = writeAll(out, ByteBuffer.wrap(bytes))
    }

    private class Box(private val name: String, private val inside: List<Piece>) : Piece {
        override val size: Long get() = 8 + inside.sumOf { it.size }
        override fun writeTo(out: WritableByteChannel) {
            // index() has checked that the outermost box, and so every box in it, fits.
            writeAll(out, ByteBuffer.wrap(ByteBuffer.allocate(8).putInt(size.toInt()).put(name.toByteArray(Charsets.ISO_8859_1)).array()))
            for (p in inside) p.writeTo(out)
        }
    }

    /** Equal numbers in a row, kept as "how many, which". */
    private class Runs {
        val table = Table()
        private var runs = 0
        private var count = 0
        private var value = 0

        fun add(v: Int) {
            if (count > 0 && v != value) push()
            value = v
            count++
        }

        /** Writes the last run and answers how many there are. */
        fun end(): Int {
            if (count > 0) push()
            return runs
        }

        private fun push() {
            table.int(count)
            table.int(value)
            runs++
            count = 0
        }
    }

    /**
     * A list of numbers that only grows. What doesn't fit in a small buffer goes to a temp file in the app's cache folder
     * whose name is removed as soon as it is open, so Android frees it with the process, however that ends.
     */
    private class Table : Piece, AutoCloseable {
        private val recent = ByteBuffer.allocate(BUFFER)
        private var file: RandomAccessFile? = null
        private var saved = 0L

        override val size: Long get() = saved + recent.position()

        fun int(v: Int) {
            if (recent.remaining() < 4) save()
            recent.putInt(v)
        }

        fun long(v: Long) {
            if (recent.remaining() < 8) save()
            recent.putLong(v)
        }

        private fun save() {
            val f = file ?: open().also { file = it }
            recent.flip()
            saved += recent.remaining()
            writeAll(f.channel, recent)
            recent.clear()
        }

        private fun open(): RandomAccessFile {
            val f = File.createTempFile("join", null)
            try {
                return RandomAccessFile(f, "rw")
            } finally {
                f.delete()
            }
        }

        override fun writeTo(out: WritableByteChannel) {
            file?.channel?.let { from ->
                from.position(0)
                val b = ByteBuffer.allocate(BUFFER)
                while (from.read(b) >= 0) {
                    b.flip()
                    writeAll(out, b)
                    b.clear()
                }
            }
            writeAll(out, ByteBuffer.wrap(recent.array(), 0, recent.position()))
        }

        override fun close() {
            file?.close()
        }
    }

    private companion object {
        val MDAT = "mdat".toByteArray(Charsets.ISO_8859_1)
        const val CHUNK_US = 1_000_000L
        const val CHUNK_START = 256 * 1024

        /** A second of very high bitrate video is written in several pieces, so it never has to fit in memory. */
        const val CHUNK_BYTES = 4 * 1024 * 1024
        const val BUFFER = 32 * 1024

        /** Far more pictures than any encoder shuffles (H.264 and H.265 allow 16). */
        const val WINDOW = 512

        fun ints(vararg v: Int) = Bytes(ByteBuffer.allocate(v.size * 4).also { b -> v.forEach { b.putInt(it) } }.array())

        fun scale(v: Long, by: Long, over: Long): Long = Util.scaleLargeValue(v, by, over, RoundingMode.HALF_UP)

        fun writeAll(out: WritableByteChannel, b: ByteBuffer) {
            while (b.hasRemaining()) out.write(b)
        }

        /**
         * The header [box] (`mvhd`, `mdhd` with [gap] 4, `tkhd` with 8: the bytes between its dates and its duration) with
         * [duration] in it. The field has 32 bits, which a video's 90,000 ticks a second fill after 13 hours 15 minutes; a
         * longer one gets the box's 64-bit form.
         */
        fun withDuration(box: ByteArray, gap: Int, duration: Long): ByteArray {
            val b = ByteBuffer.wrap(box)
            val at = 20 + gap
            if (duration <= 0xFFFFFFFFL) return box.copyOf().also { ByteBuffer.wrap(it).putInt(at, duration.toInt()) }
            return ByteBuffer.allocate(box.size + 12).putInt(box.size + 12).put(box, 4, 4).putInt(b.getInt(8) or (1 shl 24))
                .putLong(b.getInt(12).toLong() and 0xFFFFFFFFL).putLong(b.getInt(16).toLong() and 0xFFFFFFFFL)
                .put(box, 20, gap).putLong(duration).put(box, at + 4, box.size - at - 4).array()
        }
    }
}

/** Use Media3's ISO aliases, but reject malformed tags and languages it cannot turn into three letters. */
internal fun primaryLanguage(tag: String?): String? {
    val normalized = Util.normalizeLanguageCode(tag?.trim() ?: return null)
    return try {
        val locale = Locale.Builder().setLanguageTag(normalized).build()
        val code = locale.language
        // A valid three-letter code can lack a translated name on older Android versions.
        code.takeIf { it != "und" && (it.length == 3 || (it.length == 2 && locale.isO3Language.length == 3)) }
    } catch (_: IllformedLocaleException) {
        null
    } catch (_: MissingResourceException) {
        null
    }
}
