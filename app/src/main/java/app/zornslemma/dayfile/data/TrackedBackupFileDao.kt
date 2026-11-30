package app.zornslemma.dayfile.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface TrackedBackupFileDao {
    // Insert-or-update keyed on the document URI (the primary key): a re-created document
    // updates the row's timestamps rather than adding a duplicate.
    @Upsert suspend fun upsert(file: TrackedBackupFileEntity)

    // Row-drop on confirmed removal only: the deletion pass calls this after the document is
    // confirmed gone (a delete returning true, or FileNotFoundException). Dropping on anything
    // else would strand a still-existing file from retention, so no other call site exists.
    @Query("DELETE FROM tracked_backup_file WHERE document_uri = :documentUri")
    suspend fun drop(documentUri: String)

    // Every tracked row for one location. The deletion pass and the retention-warning sweep
    // work on the stored tree's rows; the location-change warning sweeps the newly selected
    // tree before it becomes stored. Rows for other trees are inert in steady state.
    @Query("SELECT * FROM tracked_backup_file WHERE tree_uri = :treeUri")
    suspend fun rowsForTreeUri(treeUri: String): List<TrackedBackupFileEntity>
}
