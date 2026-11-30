package app.zornslemma.dayfile.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface BackupLogEventDao {
    // Returns the row id so the deletion pass (phase 4) can annotate the success row in place
    // after it runs.
    @Insert suspend fun insert(event: BackupLogEventEntity): Long

    // Phase 4: the deletion pass writes the success row's cleanup summary and detail by
    // updating the row in place after it runs - the row is inserted first (see
    // docs/BACKUP_V2_NOTES.md, "The deletion pass"), so a pass that runs long or dies loses at
    // most the annotation, never the success fact. Null on both columns means "nothing to
    // report": pass skipped, tree-check failure, or never ran.
    @Query(
        "UPDATE backup_log_event SET cleanup_summary = :summary, cleanup_detail = :detail " +
            "WHERE id = :id"
    )
    suspend fun updateCleanupResult(id: Long, summary: String?, detail: String?)

    // Newest by timestamp, with id as the tiebreak so rows written in the same millisecond still
    // give the warning banner a deterministic answer.
    @Query("SELECT * FROM backup_log_event ORDER BY timestamp DESC, id DESC LIMIT 1")
    fun observeNewestEvent(): Flow<BackupLogEventEntity?>

    // Newest successful event - the failure banner's context line ("Last successful automatic
    // backup: <date>"; null when nothing has ever succeeded). Same ordering as above.
    @Query(
        "SELECT * FROM backup_log_event WHERE success = 1 ORDER BY timestamp DESC, id DESC LIMIT 1"
    )
    fun observeNewestSuccessfulEvent(): Flow<BackupLogEventEntity?>

    @Query("SELECT * FROM backup_log_event ORDER BY timestamp DESC, id DESC")
    fun observeAllEvents(): Flow<List<BackupLogEventEntity>>
}
