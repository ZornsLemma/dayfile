package app.zornslemma.dayfile.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// The phase-4 retention machinery's registry (docs/BACKUP_V2_NOTES.md, "The
// tracked-backup-files table"): one row per backup document the app CREATED, recorded at the
// moment createDocument returns, for every directory backup - manual "Backup now" included.
// Retention deletes against these rows, keyed on the document's exact URI, which is what makes
// deletion safe: a user-renamed file escapes it, and nothing the app did not create is ever
// touched. The document URI is the primary key rather than a synthetic id because it is the
// upsert key: a createDocument returning a URI already tracked (a deleted backup re-created
// into the same path-derived id on local storage) updates that row instead of adding a
// duplicate. fileName is the document's ACTUAL display name, queried best-effort after the
// create and falling back to the requested name - the provider may uniquify (see the B write
// path, "Backup execution"). createdAt is epoch millis, the table's single time representation:
// retention is duration-based (age = (now - createdAt) / day length; day length supplied as an
// input, so BackupDebugFlags.dayCompression reaches it without a separate flag), and no code
// ever re-derives a calendar date from it.
//
// Lifecycle: rows are dropped only on confirmed removal - a complete children listing that
// omits the document, a FileNotFoundException from a delete, or deleteDocument returning true.
// A false return or any other throw keeps the row.
// Rows are never forgotten at a location change: they are a record of what the app created,
// not a lease on the current location, and forgetting them would strand their files from
// retention forever. Rows for trees other than the stored location are inert in steady state -
// never counted by the retention warning and never deleted - and exist so a re-selection of
// the same folder (path-derived ids on local storage) resumes managing the files it still
// tracks. The one query of a non-stored tree is the location-change warning, which sweeps the
// newly selected folder before it becomes the stored location (so the user is warned about the
// old backups it would delete).
//
// Recording is best-effort, in both directions fail-safe: a failed insert leaves the file
// untracked (never deleted); a failed row-drop after a confirmed delete self-heals via the
// FileNotFoundException drop on the next pass.
@Entity(
    tableName = "tracked_backup_file",
    // Both DAO queries work on one tree's rows, so this is the table's main access path.
    indices = [Index(value = ["tree_uri"])],
)
data class TrackedBackupFileEntity(
    // The raw tree URI string of the location this document was created in.
    @ColumnInfo(name = "tree_uri") val treeUri: String,
    // The exact URI createDocument returned, tree-scoped under the persisted grant.
    @PrimaryKey @ColumnInfo(name = "document_uri") val documentUri: String,
    // The document's actual display name (see above).
    @ColumnInfo(name = "file_name") val fileName: String,
    // The creation instant (epoch millis) observed once by the caller, from which the write
    // path derives both the per-day filename and this record - they cannot disagree.
    @ColumnInfo(name = "created_at") val createdAt: Long,
)
