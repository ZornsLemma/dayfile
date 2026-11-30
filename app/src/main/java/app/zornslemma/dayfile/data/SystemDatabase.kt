package app.zornslemma.dayfile.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

// A separate tiny database rather than a second entity in HistoryDatabase: adding there would
// have forced the project's first Room migration (1→2) and would mix the undo safety net with
// operational telemetry. Three small databases is slightly unusual, but each has a distinct
// purpose and lifetime. The container was named generically for anticipated log-like growth,
// and the anticipated table (phase 4's tracked-backup-files registry) arrived — but it is not
// a log, so the container is SystemDatabase/system.db rather than a "log" name; both tables it
// holds are backup machinery. Keeping them out of HistoryDatabase also avoids coupling
// machinery schema evolution to a released user-data schema, and keeps machinery problems away
// from the undo safety net's container. Where "log" means the act of logging or the event-log
// table itself, that name survives.
@Database(
    entities = [BackupLogEventEntity::class, TrackedBackupFileEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class SystemDatabase : RoomDatabase() {
    abstract fun backupLogEventDao(): BackupLogEventDao

    abstract fun trackedBackupFileDao(): TrackedBackupFileDao

    companion object {
        const val DATABASE_NAME = "system.db"

        @Volatile private var INSTANCE: SystemDatabase? = null

        fun getDatabase(context: Context): SystemDatabase {
            return INSTANCE
                ?: synchronized(this) {
                    val instance =
                        Room.databaseBuilder(
                                context.applicationContext,
                                SystemDatabase::class.java,
                                DATABASE_NAME,
                            )
                            .build()
                    INSTANCE = instance
                    instance
                }
        }
    }
}
