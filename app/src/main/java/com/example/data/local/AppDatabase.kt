package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        DownloadEntity::class,
        DownloadChunkEntity::class,
        BookmarkFolderEntity::class,
        BookmarkEntity::class,
        HistoryEntity::class,
        SavedCredentialEntity::class
    ],
    version = 5,
    exportSchema = true
)
@TypeConverters(UdmTypeConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao
    abstract fun browserDao(): BrowserDao

    companion object {
        private fun tableColumns(db: SupportSQLiteDatabase, table: String): Set<String> {
            val cols = mutableSetOf<String>()
            db.query("PRAGMA table_info(`$table`)").use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIdx >= 0) {
                        cols.add(cursor.getString(nameIdx))
                    }
                }
            }
            return cols
        }

        private fun addColumnIfMissing(
            db: SupportSQLiteDatabase,
            table: String,
            existing: Set<String>,
            column: String,
            definition: String
        ) {
            if (!existing.contains(column)) {
                db.execSQL("ALTER TABLE `$table` ADD COLUMN `$column` $definition")
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `downloads` (`id` TEXT NOT NULL, `fileName` TEXT NOT NULL, `url` TEXT NOT NULL, `pageUrl` TEXT NOT NULL, `headersJson` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `isHls` INTEGER NOT NULL, `downloadedBytes` INTEGER NOT NULL, `totalBytes` INTEGER NOT NULL, `speedBytesPerSec` INTEGER NOT NULL, `status` TEXT NOT NULL, `localPath` TEXT NOT NULL, `contentUri` TEXT NOT NULL, `saveFolder` TEXT NOT NULL, `etag` TEXT NOT NULL, `partsCount` INTEGER NOT NULL, `supportsRange` INTEGER NOT NULL, `wifiOnly` INTEGER NOT NULL, `autoRetryOverride` INTEGER NOT NULL, `hiddenFile` INTEGER NOT NULL, `useAdvanceMethod` INTEGER NOT NULL, `proxyHost` TEXT NOT NULL, `proxyPort` INTEGER NOT NULL, `errorMessage` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                val dlCols = tableColumns(db, "downloads")
                addColumnIfMissing(db, "downloads", dlCols, "pageUrl", "TEXT NOT NULL DEFAULT ''")
                addColumnIfMissing(db, "downloads", dlCols, "headersJson", "TEXT NOT NULL DEFAULT '{}'")
                addColumnIfMissing(db, "downloads", dlCols, "mimeType", "TEXT NOT NULL DEFAULT 'application/octet-stream'")
                addColumnIfMissing(db, "downloads", dlCols, "isHls", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "downloads", dlCols, "downloadedBytes", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "downloads", dlCols, "totalBytes", "INTEGER NOT NULL DEFAULT -1")
                addColumnIfMissing(db, "downloads", dlCols, "speedBytesPerSec", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "downloads", dlCols, "status", "TEXT NOT NULL DEFAULT 'PAUSED'")
                addColumnIfMissing(db, "downloads", dlCols, "localPath", "TEXT NOT NULL DEFAULT ''")
                addColumnIfMissing(db, "downloads", dlCols, "contentUri", "TEXT NOT NULL DEFAULT ''")
                addColumnIfMissing(db, "downloads", dlCols, "saveFolder", "TEXT NOT NULL DEFAULT ''")
                addColumnIfMissing(db, "downloads", dlCols, "etag", "TEXT NOT NULL DEFAULT ''")
                addColumnIfMissing(db, "downloads", dlCols, "partsCount", "INTEGER NOT NULL DEFAULT 4")
                addColumnIfMissing(db, "downloads", dlCols, "supportsRange", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "downloads", dlCols, "wifiOnly", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "downloads", dlCols, "autoRetryOverride", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "downloads", dlCols, "hiddenFile", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "downloads", dlCols, "useAdvanceMethod", "INTEGER NOT NULL DEFAULT 1")
                addColumnIfMissing(db, "downloads", dlCols, "proxyHost", "TEXT NOT NULL DEFAULT ''")
                addColumnIfMissing(db, "downloads", dlCols, "proxyPort", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "downloads", dlCols, "errorMessage", "TEXT NOT NULL DEFAULT ''")
                addColumnIfMissing(db, "downloads", dlCols, "createdAt", "INTEGER NOT NULL DEFAULT 0")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `download_chunks` (`downloadId` TEXT NOT NULL, `chunkIndex` INTEGER NOT NULL, `startByte` INTEGER NOT NULL, `endByte` INTEGER NOT NULL, `currentByte` INTEGER NOT NULL, `completed` INTEGER NOT NULL, PRIMARY KEY(`downloadId`, `chunkIndex`), FOREIGN KEY(`downloadId`) REFERENCES `downloads`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_download_chunks_downloadId` ON `download_chunks` (`downloadId`)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `bookmarks` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `url` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `url` TEXT NOT NULL, `visitedAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `saved_credentials` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `host` TEXT NOT NULL, `username` TEXT NOT NULL, `encryptedPassword` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL)"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN lastModified TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE downloads ADD COLUMN expectedChecksum TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE downloads ADD COLUMN retryCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE download_chunks ADD COLUMN retryCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN queuePriority INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE downloads ADD COLUMN perItemSpeedLimitBytesPerSec INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE downloads ADD COLUMN outputContainer TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `bookmark_folders` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)"
                )
                db.execSQL("ALTER TABLE `bookmarks` ADD COLUMN `folderId` INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "udm_database.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
