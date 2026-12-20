package com.example.download

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PartStoreRecoveryTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = Files.createTempDirectory("udm_part_recovery_test").toFile()
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun `room upsert preserves download chunks under foreign key cascade`() = runBlocking {
        // Confirm SQLite foreign keys are enabled so ON DELETE CASCADE would fire on DELETE+INSERT
        db.openHelper.writableDatabase.query("PRAGMA foreign_keys").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1, cursor.getInt(0))
        }

        val dao = db.downloadDao()
        val id = "dl_resume_fk_test"
        val initial = DownloadEntity(
            id = id,
            fileName = "movie.mp4",
            url = "https://example.com/movie.mp4",
            totalBytes = 4000L,
            partsCount = 4,
            status = DownloadStatus.PAUSED
        )
        dao.upsert(initial)

        val chunks = listOf(
            DownloadChunkEntity(id, 0, 0L, 999L, 1000L, completed = true, retryCount = 1),
            DownloadChunkEntity(id, 1, 1000L, 1999L, 1500L, completed = false, retryCount = 2),
            DownloadChunkEntity(id, 2, 2000L, 2999L, 2200L, completed = false, retryCount = 0),
            DownloadChunkEntity(id, 3, 3000L, 3999L, 3000L, completed = false, retryCount = 0)
        )
        dao.upsertChunks(chunks)

        // Simulate resume updating parent row metadata — previously REPLACE wiped download_chunks via CASCADE
        dao.upsert(
            initial.copy(
                status = DownloadStatus.DOWNLOADING,
                supportsRange = true,
                etag = "\"abc123\"",
                downloadedBytes = 1700L
            )
        )

        val afterParentUpsert = dao.getChunks(id)
        assertEquals(4, afterParentUpsert.size)
        assertEquals(chunks, afterParentUpsert)

        // Upserting a single updated chunk preserves sibling chunks
        val updatedChunk1 = chunks[1].copy(currentByte = 1900L, retryCount = 3)
        dao.upsertChunks(listOf(updatedChunk1))
        val afterPartialUpsert = dao.getChunks(id)
        assertEquals(4, afterPartialUpsert.size)
        assertEquals(1900L, afterPartialUpsert[1].currentByte)
        assertEquals(3, afterPartialUpsert[1].retryCount)

        // Explicit parent deletion must still cascade and clean up chunks
        dao.deleteById(id)
        assertTrue(dao.getChunks(id).isEmpty())
    }

    @Test
    fun `manifest save and load round trip preserves chunks and retry counts`() {
        val partsDir = File(tempDir, "parts_ok")
        val id = "dl_manifest_1"
        val total = 4096L
        val chunks = listOf(
            DownloadChunkEntity(id, 0, 0L, 1023L, 1024L, completed = true, retryCount = 1),
            DownloadChunkEntity(id, 1, 1024L, 2047L, 1500L, completed = false, retryCount = 2),
            DownloadChunkEntity(id, 2, 2048L, 4095L, 3000L, completed = false, retryCount = 0)
        )

        assertTrue(DownloadPartStore.saveManifest(partsDir, id, total, chunks))
        assertTrue(File(partsDir, DownloadPartStore.MANIFEST_FILE_NAME).exists())

        val loaded = DownloadPartStore.loadManifest(partsDir, id, total)
        assertNotNull(loaded)
        assertEquals(chunks, loaded)

        // Also loads when expectedTotalBytes is unknown (<= 0)
        val loadedUnknownTotal = DownloadPartStore.loadManifest(partsDir, id, -1L)
        assertEquals(chunks, loadedUnknownTotal)
    }

    @Test
    fun `manifest load rejects mismatched id total corrupt json and invalid partitions`() {
        val partsDir = File(tempDir, "parts_bad")
        val id = "dl_manifest_bad"
        val total = 2000L
        val valid = listOf(
            DownloadChunkEntity(id, 0, 0L, 999L, 500L, completed = false),
            DownloadChunkEntity(id, 1, 1000L, 1999L, 1000L, completed = false)
        )

        assertTrue(DownloadPartStore.saveManifest(partsDir, id, total, valid))
        assertNull(DownloadPartStore.loadManifest(partsDir, "wrong_id", total))
        assertNull(DownloadPartStore.loadManifest(partsDir, id, 9999L))

        // Invalid partition cannot overwrite an existing valid manifest
        val gapped = listOf(
            DownloadChunkEntity(id, 0, 0L, 500L, 100L),
            DownloadChunkEntity(id, 1, 700L, 1999L, 700L)
        )
        assertFalse(DownloadPartStore.saveManifest(partsDir, id, total, gapped))
        assertEquals(valid, DownloadPartStore.loadManifest(partsDir, id, total))

        // Negative chunk index rejected
        File(partsDir, DownloadPartStore.MANIFEST_FILE_NAME).writeText(
            """{"version":1,"downloadId":"$id","totalBytes":$total,"chunks":[{"chunkIndex":-1,"startByte":0,"endByte":1999,"currentByte":0,"completed":false,"retryCount":0}]}"""
        )
        assertNull(DownloadPartStore.loadManifest(partsDir, id, total))

        // Corrupt JSON rejected safely
        File(partsDir, DownloadPartStore.MANIFEST_FILE_NAME).writeText("{not valid json")
        assertNull(DownloadPartStore.loadManifest(partsDir, id, total))
    }

    @Test
    fun `reconcile preserves manifest files while removing orphaned bin files`() {
        val partsDir = File(tempDir, "parts_reconcile")
        partsDir.mkdirs()
        val id = "dl_reconcile"
        val chunks = DownloadPartStore.createInitialChunks(id, 2000L, 2)
        val part0 = DownloadPartStore.partFileInDir(partsDir, 0).apply { writeBytes(ByteArray(400)) }
        val part1 = DownloadPartStore.partFileInDir(partsDir, 1).apply { writeBytes(ByteArray(250)) }
        val orphan = File(partsDir, "part_099.bin").apply { writeBytes(ByteArray(123)) }
        assertTrue(DownloadPartStore.saveManifest(partsDir, id, 2000L, chunks))
        val tmpManifest = File(partsDir, "parts.json.tmp").apply { writeText("{}") }

        val reconciled = DownloadPartStore.reconcileChunksWithDisk(partsDir, chunks)
        assertEquals(400L, reconciled[0].currentByte)
        assertEquals(1250L, reconciled[1].currentByte)
        assertTrue(part0.exists())
        assertTrue(part1.exists())
        assertFalse(orphan.exists())
        assertTrue(File(partsDir, DownloadPartStore.MANIFEST_FILE_NAME).exists())
        assertTrue(tmpManifest.exists())
    }
}
