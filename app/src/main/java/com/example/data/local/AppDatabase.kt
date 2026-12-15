package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [
        DownloadEntity::class,
        DownloadChunkEntity::class,
        BookmarkEntity::class,
        HistoryEntity::class,
        SavedCredentialEntity::class
    ],
    version = 2,
    exportSchema = false
)
@TypeConverters(UdmTypeConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao
    abstract fun browserDao(): BrowserDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "udm_database.db"
                ).fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true).build().also { INSTANCE = it }
            }
    }
}
