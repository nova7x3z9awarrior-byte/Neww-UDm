package com.example

import com.example.data.local.DownloadChunkEntity
import com.example.download.DownloadPartStore
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadPartStoreTest {

    @Test
    fun initialPartitionIsContiguousAndGapFree() {
        val chunks = DownloadPartStore.createInitialChunks("dl_1", 10_003L, 8)
        assertEquals(8, chunks.size)
        assertTrue(DownloadPartStore.isValidPartition(chunks, 10_003L))
        assertEquals(0L, chunks.first().startByte)
        assertEquals(10_002L, chunks.last().endByte)

        val tinyChunks = DownloadPartStore.createInitialChunks("dl_tiny", 3L, 32)
        assertEquals(3, tinyChunks.size)
        assertTrue(DownloadPartStore.isValidPartition(tinyChunks, 3L))
    }

    @Test
    fun reconcileChunksRollsBackMissingAndTruncatesOverlongFiles() {
        val tmpDir = Files.createTempDirectory("udm_part_reconcile").toFile()
        try {
            val chunks = listOf(
                DownloadChunkEntity("dl_r", 0, 0L, 99L, currentByte = 100L, completed = true),
                DownloadChunkEntity("dl_r", 1, 100L, 199L, currentByte = 190L, completed = false),
                DownloadChunkEntity("dl_r", 2, 200L, 299L, currentByte = 250L, completed = false)
            )
            // Part 0 has only 40 bytes on disk (crash before flush -> rollback!)
            DownloadPartStore.partFileInDir(tmpDir, 0).writeBytes(ByteArray(40) { 1 })
            // Part 1 is overlong (130 bytes > 100 expected -> truncate!)
            DownloadPartStore.partFileInDir(tmpDir, 1).writeBytes(ByteArray(130) { 2 })
            // Part 2 is missing (rollback to startByte = 200)
            // Orphan file should be deleted
            val orphan = File(tmpDir, "part_099.bin").apply { writeBytes(ByteArray(10)) }

            val reconciled = DownloadPartStore.reconcileChunksWithDisk(tmpDir, chunks)
            assertFalse(orphan.exists())

            assertEquals(40L, reconciled[0].currentByte)
            assertFalse(reconciled[0].completed)

            assertEquals(200L, reconciled[1].currentByte)
            assertTrue(reconciled[1].completed)
            assertEquals(100L, DownloadPartStore.partFileInDir(tmpDir, 1).length())

            assertEquals(200L, reconciled[2].currentByte)
            assertFalse(reconciled[2].completed)
            assertEquals(140L, DownloadPartStore.totalBytesOnDisk(tmpDir, reconciled))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun dynamicSplitProducesValidNonOverlappingHalfSplit() {
        val total = 10L * 1024L * 1024L // 10 MB
        val chunks = listOf(
            DownloadChunkEntity("dl_s", 0, 0L, 4L * 1024L * 1024L - 1L, 4L * 1024L * 1024L, true),
            DownloadChunkEntity("dl_s", 1, 4L * 1024L * 1024L, total - 1L, 4L * 1024L * 1024L + 1024L, false)
        )
        val cursors = mapOf(0 to 4L * 1024L * 1024L, 1 to 4L * 1024L * 1024L + 1024L)
        val split = DownloadPartStore.computeDynamicSplit("dl_s", chunks, cursors, nextChunkIndex = 2)
        assertNotNull(split)
        val (updatedParent, stolen) = split!!
        val nextChunks = listOf(chunks[0], updatedParent, stolen)
        assertTrue(DownloadPartStore.isValidPartition(nextChunks, total))
        assertEquals(updatedParent.endByte + 1L, stolen.startByte)
        assertEquals(total - 1L, stolen.endByte)

        // When remaining bytes are too small (< 2 MB), no split should occur
        val tinyRemaining = listOf(
            DownloadChunkEntity("dl_s", 0, 0L, 1_500_000L, 500_000L, false)
        )
        assertNull(DownloadPartStore.computeDynamicSplit("dl_s", tinyRemaining, mapOf(0 to 500_000L), 1))
    }

    @Test
    fun assemblePartsVerifiesExactBytesAndPrefixExtractionStopsAtGap() {
        val tmpDir = Files.createTempDirectory("udm_part_assemble").toFile()
        val outFile = File(tmpDir, "final.bin")
        val prefixFile = File(tmpDir, "prefix.part")
        try {
            val expected = ByteArray(1024) { (it % 251).toByte() }
            val chunks = DownloadPartStore.createInitialChunks("dl_a", expected.size.toLong(), 4)
            chunks.forEach { c ->
                val slice = expected.copyOfRange(c.startByte.toInt(), c.endByte.toInt() + 1)
                DownloadPartStore.partFileInDir(tmpDir, c.chunkIndex).writeBytes(slice)
            }

            assertTrue(DownloadPartStore.assemblePartsToFile(tmpDir, chunks, expected.size.toLong(), outFile))
            assertArrayEquals(expected, outFile.readBytes())

            // Corrupt part 1 by truncating half; assembly must fail, prefix must stop inside part 1
            val p1 = DownloadPartStore.partFileInDir(tmpDir, 1)
            val halfP1 = p1.readBytes().copyOf(50)
            p1.writeBytes(halfP1)
            assertFalse(DownloadPartStore.assemblePartsToFile(tmpDir, chunks, expected.size.toLong(), outFile))

            val prefixLen = DownloadPartStore.extractContiguousPrefixToFile(tmpDir, chunks, prefixFile)
            val expectedPrefixLen = (chunks[0].endByte - chunks[0].startByte + 1L) + 50L
            assertEquals(expectedPrefixLen, prefixLen)
            assertArrayEquals(expected.copyOf(prefixLen.toInt()), prefixFile.readBytes())
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
