package it.rekeep.app.index

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [IndexedMedia::class, ScanCheckpoint::class],
    version = 1,
    exportSchema = true,
)
abstract class ReKeepIndexDatabase : RoomDatabase() {
    abstract fun indexDao(): IndexDao

    companion object {
        fun open(context: Context): ReKeepIndexDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                ReKeepIndexDatabase::class.java,
                "rekeep-index.db",
            ).build()
    }
}
