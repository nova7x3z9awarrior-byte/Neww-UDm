package com.maglev.engine.storage

import androidx.media3.common.ParserException
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SniffFailure
import java.io.EOFException
import java.io.IOException

/**
 * Notices that Media3 stopped reading a file before its end.
 *
 * `MediaExtractorCompat` treats whatever goes wrong while it reads samples as the end of the file, also memory that ran out
 * and a place the storage can't read (`MediaExtractorCompatInternal.advanceToSampleOrEndOfInput`, 1.11.1). Near the end of a
 * long video that looks like a video that is whole, so it would be saved cut short and its parts deleted. This stands
 * between Media3 and the extractors it reads with, and remembers. Ask [check] before the output counts as whole.
 *
 * A file that ends in the middle of a sample (`EOFException`), or in bytes that are no sample (`ParserException`), was read as
 * far as it goes, as with Android's own extractor. It still plays, so that stays the end of the file.
 */
internal class ReadWatch {
    private var outOfMemory = false
    private var stopped = false

    /** What the extractor read from when it asked to go on somewhere else in the file; null once it did. */
    private var left: ExtractorInput? = null

    fun over(extractor: Extractor): Extractor = Watched(extractor)

    /** Throws when the file wasn't read to its end; [otherwise] is the message when memory was not seen to be the reason. */
    fun check(otherwise: String) {
        if (outOfMemory) throw StreamMuxer.NoMemory()
        // The move to that other place failed. Media3 opens the file again there, outside the extractor.
        if (stopped || left != null) throw StreamMuxer.MuxException(otherwise)
    }

    /**
     * What to throw when working with what was read ended in [t]. After memory ran out Media3 goes on with a sample it holds only
     * half of, and what goes wrong with that says nothing about the video.
     */
    fun reasonFor(t: Throwable): Throwable = if (outOfMemory) StreamMuxer.NoMemory() else t

    /** Every function is passed on by hand: `by` would leave out those the Java interface has a default for. */
    private inner class Watched(private val extractor: Extractor) : Extractor {
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            if (left === input) stopped = true
            left = null
            val result = try {
                extractor.read(input, seekPosition)
            } catch (e: OutOfMemoryError) {
                outOfMemory = true
                throw e
            } catch (e: IOException) {
                if (e !is EOFException && e !is ParserException) stopped = true
                throw e
            }
            if (result == Extractor.RESULT_SEEK) left = input
            return result
        }

        override fun sniff(input: ExtractorInput): Boolean = extractor.sniff(input)
        override fun getSniffFailureDetails(): List<SniffFailure> = extractor.sniffFailureDetails
        override fun init(output: ExtractorOutput) = extractor.init(output)
        override fun seek(position: Long, timeUs: Long) = extractor.seek(position, timeUs)
        override fun release() = extractor.release()
        override fun getUnderlyingImplementation(): Extractor = extractor.underlyingImplementation
    }
}
