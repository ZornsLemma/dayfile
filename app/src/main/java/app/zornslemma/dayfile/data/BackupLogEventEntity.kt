package app.zornslemma.dayfile.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// One row per automatic backup attempt, success or failure; manual "Backup now" runs never log.
// directoryUri + fileName record the attempt's TARGET on every row (what it was aimed at and
// what it was writing): failures need it for provider correlation - exceptions rarely name the
// SAF directory - and successes to tie the row to the file in the folder. fileName is the
// document's actual display name whenever a document existed (createDocument may alter the
// requested name - uniquified collisions yield "dayfile_... (1).db"), and the requested name
// when the attempt failed before any document was created; the timestamp is deliberately not
// paired with a re-derivable filename (a run crossing midnight disagrees with its own file's
// name), and a future user-configurable filename template (SPEC already allows for one) would
// make it configuration-dependent, like the directory already is. Failures carry two
// diagnostic columns (October 2026 - see docs/BACKUP_V2_NOTES.md, "Event log") plus the
// cleanup-failed fact; successes may carry the deletion pass's cleanup summary and detail
// (phase 4, written by updating the row in place after the pass - null means nothing to
// report). The columns are kept
// apart rather than concatenated so the warning banner can show the localized sentence only -
// the technical detail is the log screen's business (the user reaches it from the banner's
// "View log" action, and forcing them into logcat instead is not acceptable). message
// is the UserVisibleException's resId resolved to the then-current locale at write time (the
// locale is baked in - see the notes, "Event log"), null for unclassified throwables;
// technicalDetail is the exception's verbatim text or a factual fragment, and stays technical
// English (class + message) for unclassified throwables. A manufactured fragment the user can
// act on may be localized. Resource IDs are never stored: aapt2 renumbers them per build, and
// this log is meant to outlive many app updates.
// Success/failure is a boolean rather than a separate "kind" column because there are exactly
// two kinds and the warning banner's failure condition is "the newest row is a failure".
@Entity(
    tableName = "backup_log_event",
    // Serves the newest-row and reverse-chronological list queries.
    indices = [Index(value = ["timestamp"])],
)
// Constructor defaults are deliberately limited to the two kinds of field where a default is
// harmless: id = 0 is Room's insert convention for autoGenerate, and the nullable diagnostics
// default to null because null is their truthful "absent" value (and the schema's nullable
// columns must stay nullable to read rows written by the pre-split dev schema). cleanupFailed
// deliberately has no default: false is not absence there but an assertion that no corpse was
// left in the backup folder, so every caller states it explicitly.
data class BackupLogEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "timestamp") val timestamp: Long,
    @ColumnInfo(name = "success") val success: Boolean,
    // The raw tree URI string of the configured backup location, as this attempt used it.
    @ColumnInfo(name = "directory_uri") val directoryUri: String? = null,
    // The instantiated filename (dayfile_YYYY_MM_DD.db today), as this attempt used it.
    @ColumnInfo(name = "file_name") val fileName: String? = null,
    // Failure diagnostics only; both null for success rows. The column is message, not
    // localized_message (phase 4 in-place schema revision): "localized" stopped being the
    // distinctive property once technical details could also be localized - the durable axis is
    // the coarse status sentence (message) versus the specific fact beneath it
    // (technical_detail). See docs/BACKUP_V2_NOTES.md, "Log integration".
    @ColumnInfo(name = "message") val message: String? = null,
    @ColumnInfo(name = "technical_detail") val technicalDetail: String? = null,
    // Failure-only fact: the write path created a document, the write failed, and the
    // best-effort delete of that partially written document failed too - a partial file
    // remains in the backup folder (see BackupWriteException). False on success rows,
    // create-failure rows (nothing to clean up), and failures whose cleanup succeeded.
    @ColumnInfo(name = "cleanup_failed") val cleanupFailed: Boolean,
    // Success-only, written by updating the row in place after the deletion pass (phase 4 -
    // see docs/BACKUP_V2_NOTES.md, "Log integration" and "The deletion pass"): the pass must
    // not hold the success fact hostage, so the row is inserted first and annotated later.
    // Null on both columns means "nothing to report" - pass skipped, tree-check failure, or
    // never ran (manual backups record documents but never trigger a pass).
    @ColumnInfo(name = "cleanup_summary") val cleanupSummary: String? = null,
    // Newline-separated: bare filenames for confirmed deletions; "name - <fragment>" for
    // failures. Never rendered on the banner; the log screen is its home.
    @ColumnInfo(name = "cleanup_detail") val cleanupDetail: String? = null,
)
