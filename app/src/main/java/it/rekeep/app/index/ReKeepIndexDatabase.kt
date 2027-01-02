package it.rekeep.app.index

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [IndexedMedia::class, ScanCheckpoint::class, PhotoFingerprint::class],
    version = 2,
    // Version 2 only adds the table of the fingerprints.
    autoMigrations = [AutoMigration(from = 1, to = 2)],
    exportSchema = true,
)
abstract class ReKeepIndexDatabase : RoomDatabase() {
    abstract fun indexDao(): IndexDao

    companion object {
        private const val NAME = "rekeep-index.db"

        fun exists(context: Context): Boolean = context.getDatabasePath(NAME).exists()

        fun open(context: Context): ReKeepIndexDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                ReKeepIndexDatabase::class.java,
                NAME,
            ).build()
    }
}
