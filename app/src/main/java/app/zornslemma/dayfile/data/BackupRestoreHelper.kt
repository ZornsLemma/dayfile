package app.zornslemma.dayfile.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.util.Log
import app.zornslemma.dayfile.R
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Local backup and restore of the main Room database, using SQLite's VACUUM INTO for a consistent
 * snapshot and a validation step before restore replaces the live file.
 *
 * [backupToDirectory] writes a fresh snapshot document into a pre-granted directory under a per-day
 * filename; it backs both "Backup now" and the automated-backup worker. [restore] validates a
 * user-selected document, then swaps it in atomically.
 *
 * Error text is carried by [UserVisibleException] (@StringRes plus args) and resolved by the UI.
 * Where an exception is caught, its verbatim text becomes the technicalDetail; a manufactured fact
 * the user can act on may be a localized string, while a no-information breadcrumb stays English.
 * The technicalDetail is shown beneath the localized sentence in error dialogs and stored in the
 * backup log.
 *
 * This object does not restart the process after a restore; the caller must. A successful restore
 * needs a restart so Room reopens against the new file. A restore that fails after closing the live
 * database throws [RestoreClosedDatabaseException] and also needs a restart. Ordinary pre-close
 * failures throw the usual [UserVisibleException].
 *
 * Scope: only `main.db` (categories and entries). `history.db` and the two DataStore preference
 * files are left untouched, so the device's current settings and history survive a restore. That
 * makes a manual backup narrower than Android's auto-backup (which covers everything): it is not a
 * complete portable copy of the app. One consequence is that the restored category IDs may not
 * match `history.db`'s; history denormalises category names, so it keeps displaying against the
 * archived names rather than breaking.
 */
object BackupRestoreHelper {

    private const val TEMP_BACKUP_FILE = "backup_temp.db"

    // The MIME type requested from createDocument for backup snapshots. Using the generic
    // application/octet-stream keeps the requested ".db" extension verbatim rather than letting
    // the provider re-derive it from a more specific type.
    private const val MIME_TYPE_BACKUP_FILE = "application/octet-stream"

    // Internal rather than private only so the instrumented failure-path test can place its
    // blocker at exactly this path instead of hardcoding a copy of the name (a rename of this
    // constant would otherwise silently stop testing anything). Nothing in production varies it.
    internal const val TEMP_RESTORE_FILE = "restore_temp.db"

    private val EXPECTED_TABLES = setOf("category", "entry")

    // One lock serializes every operation in this object. Backups are read-only snapshots and
    // could in principle coexist, but working out which pairs are safe is error-prone:
    // concurrent copies can target the same user-chosen destination, a backup's VACUUM INTO
    // holding a read on the live database can disrupt restore's db.close() (turning an
    // otherwise successful restore into a restart-demanding failure), and future callers (the
    // automated-backup worker) should not have to know the rules. Critical sections are
    // blocking I/O with nothing suspending inside, so plain synchronized is used rather than
    // a coroutine Mutex.
    private val lock = Any()

    private val BACKUP_FILE_NAME_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy_MM_dd")

    /**
     * Exports the current database to [uri]: a VACUUM INTO snapshot, copied to the Storage Access
     * Framework output stream.
     */
    fun backup(context: Context, db: MainDatabase, uri: Uri) {
        synchronized(lock) {
            val tempFile = File(context.cacheDir, TEMP_BACKUP_FILE)
            try {
                createDatabaseSnapshot(db, tempFile)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tempFile).use { it.copyTo(out) }
                }
                    ?: throw UserVisibleException(
                        R.string.message_an_error_occurred_backing_up,
                        technicalDetail = "openOutputStream returned null",
                    )
            } finally {
                tempFile.delete()
            }
        }
    }

    /** VACUUM INTO requires the destination file not to exist. */
    private fun createDatabaseSnapshot(db: MainDatabase, tempFile: File) {
        tempFile.delete()
        val vacuumPath = tempFile.absolutePath.replace("'", "''")
        db.openHelper.writableDatabase.execSQL("VACUUM INTO '$vacuumPath'")
    }

    /**
     * Writes a backup into a directory granted via the Storage Access Framework, creating a fresh
     * document named from the single clock observation [nowMillis] (e.g. "dayfile_2026_10_26.db").
     * The filename and the tracked-file record both derive from that one observation, so a run
     * crossing midnight cannot log a row whose timestamp disagrees with its own file's name.
     *
     * The new document is recorded in the tracked-backup-files table as soon as createDocument
     * returns, and removed again when a failed attempt's cleanup confirms the document gone. Both
     * registry touches are best-effort and never fail the backup; an untracked file is never
     * deleted.
     *
     * Returns the document's actual display name: providers may alter the requested name, so the
     * caller must log the name that was really written.
     *
     * The snapshot is built in app-private storage first so the slow step never touches SAF, then
     * streamed to the new document. Every attempt creates a new document and never reopens or
     * truncates an earlier one, so a backup can never destroy an earlier backup. If the write
     * fails, the document this call created is deleted; if that delete also fails, the partial file
     * stays (a [BackupWriteException] records the fact) and its tracked row stays with it, so
     * retention eventually removes it. Repeated attempts accumulate provider-uniquified documents
     * rather than overwriting, pruned later by retention.
     */
    fun backupToDirectory(
        context: Context,
        db: MainDatabase,
        treeUri: Uri,
        trackedFiles: TrackedBackupFileDao,
        nowMillis: Long,
    ): String {
        synchronized(lock) {
            val tempFile = File(context.cacheDir, TEMP_BACKUP_FILE)
            try {
                createDatabaseSnapshot(db, tempFile)
                return writeSnapshotToDirectory(
                    context,
                    treeUri,
                    backupFileNameForInstant(nowMillis),
                    trackedFiles,
                    nowMillis,
                    tempFile,
                )
            } catch (e: CancellationException) {
                // Nothing here suspends, so this cannot happen today; the catch keeps the
                // never-treat-cancellation-as-failure invariant intact if that changes.
                throw e
            } catch (e: SecurityException) {
                // A missing or revoked grant surfaces here from createDocument, before any
                // document exists. Report it as the situation it almost certainly is - the
                // location is no longer accessible - rather than an unknown error. Once a
                // document exists, writeSnapshotToDirectory classifies the same exception and
                // wraps it in BackupWriteException.
                throw UserVisibleException(
                    R.string.backup_location_no_longer_accessible,
                    technicalDetail = e.toString(),
                )
            } finally {
                tempFile.delete()
            }
        }
    }

    private fun writeSnapshotToDirectory(
        context: Context,
        treeUri: Uri,
        fileName: String,
        trackedFiles: TrackedBackupFileDao,
        createdAtMillis: Long,
        tempFile: File,
    ): String {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)

        // Every attempt creates a fresh document and never reuses or truncates an existing one,
        // so this path can never destroy an earlier backup. Name collisions are left to the
        // provider:
        // * Local/USB storage (the common case): FileSystemProvider checks uniqueness before
        //   creating, yielding "dayfile_YYYY_MM_DD (1).db" and so on up to 32 suffixes, then
        //   FileNotFoundException. The final createNewFile() is atomic (O_CREAT|O_EXCL), so a
        //   racing writer loses cleanly rather than clobbering.
        // * Third-party providers may uniquify, throw, or (conceivably) replace. If one
        //   replaces, this path falls back to truncate-in-place on that provider only - no
        //   worse than the path it replaced.
        val docUri =
            DocumentsContract.createDocument(resolver, rootDocUri, MIME_TYPE_BACKUP_FILE, fileName)
                ?: throw UserVisibleException(
                    R.string.message_an_error_occurred_backing_up,
                    technicalDetail = "createDocument returned null",
                )

        // The provider may alter the requested name; the document's actual DISPLAY_NAME is what
        // the success log row and the retention table must record. Best effort: if this query
        // fails, the requested name is the least-wrong thing to log.
        val actualFileName = queryDocumentDisplayName(resolver, docUri) ?: fileName

        // Record the document before writing: the tracked row is what makes the file - and any
        // corpse a failed cleanup leaves - visible to retention. This is the one choke point
        // every directory backup (worker and "Backup now" alike) passes through, so it is the
        // right place to record.
        recordTrackedBackupFile(
            trackedFiles,
            treeUri,
            docUri,
            actualFileName,
            recordedCreatedAt(createdAtMillis),
        )

        // From here a document exists in the user's folder: every failure must run best-effort
        // cleanup of exactly this document before unwinding.
        //
        // Stream lifetime: openOutputStream's stream is closed by use(), whose finally runs
        // before the catch blocks below - so the cleanup delete never races a still-open write
        // stream. A close() that throws (a flush failure at close is possible on SAF streams)
        // propagates into the same catch and gets the same cleanup treatment.
        try {
            resolver.openOutputStream(docUri, "wt")?.use { out ->
                // Debug-only QA aid: inject a provider dying mid-write, after the "wt" open, so
                // the real catch, cleanup delete, cleanup-failed flag, failure log row, banner
                // branch and "Backup now" dialog all run underneath.
                if (BackupDebugFlags.writeFailure) {
                    throw IOException(
                        "BackupDebugFlags.writeFailure: simulated mid-write SAF failure"
                    )
                }
                FileInputStream(tempFile).use { it.copyTo(out) }
            }
                ?: throw UserVisibleException(
                    R.string.message_an_error_occurred_backing_up,
                    technicalDetail = "openOutputStream returned null",
                )
        } catch (e: CancellationException) {
            // A cancellation is not a write failure: clean up the document this call created so
            // a cancelled attempt leaves no corpse, then rethrow it bare - no log row is
            // written. Unreachable today (nothing in the try block suspends), but without this
            // catch the generic catch below would turn a future cancellation into a failure row.
            // The tracked row is dropped when the cleanup delete confirms the document gone, as
            // on the ordinary failure paths below.
            if (deleteDocumentBestEffort(resolver, docUri)) {
                dropTrackedBackupFileBestEffort(trackedFiles, docUri)
            }
            throw e
        } catch (e: SecurityException) {
            // Narrow: with a dead grant createDocument normally fails first, before any document
            // exists. This covers the grant dying between create and open, or a provider
            // refusing at open time (cloud session expiry, unmounted volume). Treat it as the
            // situation it almost certainly is - the location is no longer accessible - and wrap
            // it so the caller sees one consistent failure shape with the write-path facts.
            val cleanupSucceeded = deleteDocumentBestEffort(resolver, docUri)
            if (cleanupSucceeded) dropTrackedBackupFileBestEffort(trackedFiles, docUri)
            throw BackupWriteException(
                actualFileName,
                cleanupSucceeded,
                UserVisibleException(
                    R.string.backup_location_no_longer_accessible,
                    technicalDetail = e.toString(),
                ),
            )
        } catch (e: Exception) {
            // A document exists and the write failed. Best-effort delete of the exact URI
            // createDocument handed us - never a fresh lookup by name - so cleanup can only
            // touch a file this call created, even if the provider altered its name. The
            // delete's result is recorded, not assumed: if it fails, the partial document stays
            // and retention eventually removes it.
            val cleanupSucceeded = deleteDocumentBestEffort(resolver, docUri)
            if (cleanupSucceeded) dropTrackedBackupFileBestEffort(trackedFiles, docUri)
            throw BackupWriteException(actualFileName, cleanupSucceeded, e)
        }
        return actualFileName
    }

    // Best-effort deletion of a document this write path created. The DocumentsContract
    // wrapper returns false and swallows the cause for anything it does not rethrow, so a
    // Boolean is the honest report; the underlying reason reaches logcat through the wrapper's
    // own Log.w.
    //
    // Deliberately narrow: post-write-failure cleanup only, always called from inside a catch
    // where a throw would replace the primary write failure (Kotlin does not auto-suppress), so
    // it must never throw. The retention deletion pass is a different consumer - its failures
    // are primary and need per-file reasons - and must not reuse this. This function's own
    // catch forwards its exception to logcat like the wrapper's swallowed causes.
    private fun deleteDocumentBestEffort(resolver: ContentResolver, docUri: Uri): Boolean {
        // Debug-only QA aid: simulate the best-effort delete failing, so the corpse paths are
        // exercisable on demand - the cleanup_failed log column, the log screen's corpse line,
        // and "Backup now"'s appended technical detail. Only matters alongside a failed write;
        // cleanup runs only on failure paths.
        if (BackupDebugFlags.writeCleanupDeleteFailure) {
            return false
        }
        return try {
            DocumentsContract.deleteDocument(resolver, docUri)
        } catch (e: Exception) {
            Log.w(TAG, "Best-effort delete of the created document failed: $docUri", e)
            false
        }
    }

    // Records a created document in the tracked-backup-files registry. Best-effort in the
    // fail-safe direction: a failed record leaves the file untracked, and untracked files are
    // never deleted - the backup itself proceeds.
    //
    // The tracked DAO is suspend and this path is deliberately blocking (it runs inside the
    // helper's lock), so the registry touch bridges with runBlocking: a Room one-shot is
    // sub-millisecond bookkeeping, the same accepted blocking-I/O as everything else here.
    private fun recordTrackedBackupFile(
        trackedFiles: TrackedBackupFileDao,
        treeUri: Uri,
        docUri: Uri,
        fileName: String,
        createdAt: Long,
    ) {
        try {
            runBlocking {
                trackedFiles.upsert(
                    TrackedBackupFileEntity(
                        treeUri = treeUri.toString(),
                        documentUri = docUri.toString(),
                        fileName = fileName,
                        createdAt = createdAt,
                    )
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Recording the created backup document failed: $docUri", e)
        }
    }

    // Counterpart to recordTrackedBackupFile, called only when the cleanup delete confirmed the
    // document gone. A failed drop is fail-safe: the row then claims a file that may not
    // exist, and a later pass re-attempts the delete, sees FileNotFoundException, and drops
    // the row then.
    private fun dropTrackedBackupFileBestEffort(trackedFiles: TrackedBackupFileDao, docUri: Uri) {
        try {
            runBlocking { trackedFiles.drop(docUri.toString()) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Dropping the tracked row for the deleted document failed: $docUri", e)
        }
    }

    // The backdating QA aid distorts the recorded creation timestamp only - the filename stays
    // honest, because the file really was created now - so real files become genuinely old to
    // retention and the warning-dialog count, catch-up batches and real deletes can be
    // exercised on demand.
    private fun recordedCreatedAt(nowMillis: Long): Long =
        if (BackupDebugFlags.backdate) {
            nowMillis - BackupDebugFlags.backdateOffsetMillis
        } else {
            nowMillis
        }

    /**
     * One retention deletion pass over the current backup location's tracked rows: deletes tracked
     * documents older than [retentionDays] days and drops their rows. Runs only after a successful
     * automatic backup (the worker's business); manual "Backup now" records documents but never
     * triggers a pass, and with automation off no pass runs.
     *
     * Lock-free: the [lock] above protects live-database mechanics - the shared temp file, the
     * VACUUM INTO read against restore's close - none of which the pass touches, and deleting
     * documents older than the cutoff cannot collide with a backup creating documents of roughly
     * zero age. The tracked table is serialized by Room. A large catch-up batch must not queue
     * manual backups and restores behind it.
     *
     * Best-effort, never throws beyond cancellation: a pass failing partway leaves the untouched
     * rows for the next pass, and process death mid-pass self-heals (a delete that landed without
     * its row update is re-attempted next time and dropped as already gone).
     *
     * Existence is classified from one children listing of the tree. A complete listing proves an
     * absent document gone (row dropped, not counted); an incomplete or unavailable listing is
     * "unknown", so those rows are still attempted - a provider that never completes a listing
     * cannot stop deletion. A delete that throws keeps the row for the next pass.
     *
     * Returns what the pass did, carried programmatically so the caller resolves the localized
     * strings at write time. Null means it did not run (retention off, or the tree check failed);
     * an all-empty result means it ran and found nothing expired - both are nothing to report.
     *
     * [millisPerDay] is the age comparison's day length: 24h in production, the compressed scale
     * under the dayCompression QA aid. [nowMillis] is the caller's clock observation; passing the
     * same instant the backup attempt used keeps the run on one clock.
     */
    suspend fun runRetentionDeletionPass(
        resolver: ContentResolver,
        treeUri: Uri,
        trackedFiles: TrackedBackupFileDao,
        retentionDays: Int,
        nowMillis: Long,
        millisPerDay: Long = MILLIS_PER_DAY,
    ): BackupRetentionPassResult? {
        if (retentionDays <= 0) {
            return null
        }
        // Tree check first: the tree's root document must answer a query. If it does not, keep
        // every row and skip the pass - on a dead tree the children listing is unavailable and
        // delete attempts would only produce failures, so the safe direction is to keep rows
        // until access returns. Unlike queryBackupTreeDocument, this probe has no time budget:
        // any non-answer means skip, and a signal-honouring provider aborts promptly on its own.
        if (!backupTreeAnswers(resolver, treeUri)) {
            Log.i(TAG, "Retention pass skipped: tree did not answer: $treeUri")
            return null
        }
        // The expiry cutoff, logged for QA correlation: a file is expired exactly when its
        // recorded creation timestamp is older than this instant. The raw epoch is what the
        // table stores; the local reading beside it helps a compressed-day QA session tell
        // which files the pass will attempt.
        val cutoffMillis = nowMillis - retentionDays.toLong() * millisPerDay
        Log.i(
            TAG,
            "Retention pass cutoff: $cutoffMillis " +
                "(" +
                LocalDateTime.ofInstant(
                    Instant.ofEpochMilli(cutoffMillis),
                    ZoneId.systemDefault(),
                ) +
                ") retentionDays=$retentionDays millisPerDay=$millisPerDay",
        )
        val rows = trackedFiles.rowsForTreeUri(treeUri.toString())
        val expired = expiredTrackedBackupFiles(rows, nowMillis, retentionDays, millisPerDay)
        // One children listing classifies the rows. Only a complete listing proves a document
        // is gone; an incomplete listing (provider still loading, or reported an error) or an
        // unavailable listing means "unknown", so those rows are still attempted. That way a
        // provider that never completes a listing cannot stop deletion entirely.
        val listing = queryChildListing(resolver, treeUri)
        Log.i(
            TAG,
            "Retention pass: tree=$treeUri listing=${describeListing(listing)} " +
                "rows=${rows.size} expired=${expired.size}",
        )
        val deleted = mutableListOf<String>()
        val failed = mutableListOf<BackupRetentionPassResult.FailedRetentionDeletion>()
        var alreadyGone = 0
        for (row in expired) {
            val documentId =
                runCatching { DocumentsContract.getDocumentId(Uri.parse(row.documentUri)) }
                    .getOrNull()
            if (retentionRowAction(listing, documentId) == RetentionRowAction.ALREADY_GONE) {
                // A complete listing proves the document is gone: drop the stale row without
                // calling delete and without counting it as removed. The tracked table is an
                // implementation detail and the cleanup summary reports only what this pass
                // actually deleted.
                dropExpiredTrackedRow(trackedFiles, row)
                alreadyGone++
                Log.i(
                    TAG,
                    "Retention pass found already gone: ${row.fileName} (${row.documentUri})",
                )
                continue
            }
            val outcome =
                classifyRetentionDeleteAttempt(deleteDocument(resolver, Uri.parse(row.documentUri)))
            when (outcome) {
                RetentionDeleteOutcome.Deleted -> {
                    dropExpiredTrackedRow(trackedFiles, row)
                    Log.i(TAG, "Retention pass deleted: ${row.fileName} (${row.documentUri})")
                    deleted.add(row.fileName)
                }
                RetentionDeleteOutcome.AlreadyGone -> {
                    // Direct FileNotFoundException from the delete (a provider that does not
                    // wrap it): drop the stale row, but do not count it as removed.
                    dropExpiredTrackedRow(trackedFiles, row)
                    alreadyGone++
                    Log.i(
                        TAG,
                        "Retention pass found already gone: ${row.fileName} (${row.documentUri})",
                    )
                }
                RetentionDeleteOutcome.Refused -> {
                    Log.w(TAG, "Retention pass delete refused by the provider: ${row.documentUri}")
                    failed.add(
                        BackupRetentionPassResult.FailedRetentionDeletion(row.fileName, outcome)
                    )
                }
                is RetentionDeleteOutcome.Failed -> {
                    Log.w(
                        TAG,
                        "Retention pass delete failed: ${row.documentUri}: ${outcome.verbatim}",
                    )
                    failed.add(
                        BackupRetentionPassResult.FailedRetentionDeletion(row.fileName, outcome)
                    )
                }
            }
        }
        Log.i(
            TAG,
            "Retention pass result: tree=$treeUri deleted=${deleted.size} " +
                "alreadyGone=$alreadyGone failed=${failed.size}",
        )
        return BackupRetentionPassResult(deleted, failed)
    }

    // Drops an expired row after the pass has dealt with its document. Best-effort: a failed
    // drop is fail-safe - the row then claims a file that may not exist, and the next pass
    // re-attempts it and drops it as already gone.
    private suspend fun dropExpiredTrackedRow(
        trackedFiles: TrackedBackupFileDao,
        row: TrackedBackupFileEntity,
    ) {
        try {
            trackedFiles.drop(row.documentUri)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Dropping expired tracked row failed: ${row.documentUri}", e)
        }
    }

    // The deletion pass's tree probe: true when the tree's root document answers a query. No
    // budget, unlike queryBackupTreeDocument (see runRetentionDeletionPass).
    private fun backupTreeAnswers(resolver: ContentResolver, treeUri: Uri): Boolean =
        try {
            val documentUri =
                DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri),
                )
            resolver
                .query(
                    documentUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )
                ?.use { it.moveToFirst() } ?: false
        } catch (e: Exception) {
            // Unreachable cancellation case (nothing here suspends); kept so a future
            // suspension point cannot turn a cancellation into a "dead tree" verdict.
            if (e is CancellationException) throw e
            Log.w(TAG, "Retention pass tree probe failed: $treeUri", e)
            false
        }

    // One per-file deletion attempt, classified by classifyRetentionDeleteAttempt (pure,
    // JVM-tested). The delete targets the exact recorded URI - never a fresh lookup by name -
    // so a provider that altered the name cannot cause the wrong file to be deleted, and a
    // user-renamed file (whose row went stale) fails harmlessly at its old identity.
    private fun deleteDocument(resolver: ContentResolver, docUri: Uri): RetentionDeleteAttempt {
        // Debug-only QA aid: make the pass's per-file deletes fail as provider refusals,
        // exercising the refusal fragment, the summary counts and the rows-kept behaviour.
        // Separate from deleteFailure, which is post-write cleanup only - the pass's deletes
        // are primary operations with their own reporting path.
        if (BackupDebugFlags.retentionPassDeleteFailure) {
            return RetentionDeleteAttempt.Refused
        }
        return try {
            if (DocumentsContract.deleteDocument(resolver, docUri)) {
                RetentionDeleteAttempt.Deleted
            } else {
                RetentionDeleteAttempt.Refused
            }
        } catch (e: FileNotFoundException) {
            // The gone-confirmation (verified for local storage, where the provider's file
            // lookup throws): the row is dropped, and the pass records it as AlreadyGone
            // rather than as a deletion this pass performed.
            RetentionDeleteAttempt.NotFound
        } catch (e: Exception) {
            // Unreachable cancellation case (nothing here suspends); kept for the same reason
            // as everywhere else in this object.
            if (e is CancellationException) throw e
            Log.w(TAG, "Retention delete threw: $docUri", e)
            RetentionDeleteAttempt.Threw(e)
        }
    }

    // Best-effort lookup of a document's actual display name (providers may alter the name
    // requested from createDocument). null means the query failed or the name is absent;
    // callers fall back to the requested name.
    //
    // Best-effort rather than fatal: a failed name query says nothing about whether the
    // provider can write - the document exists, and openOutputStream is the real test. Failing
    // the backup here would turn good backups into failures over a bookkeeping read; pressing
    // on costs at most a stale name in the log's diagnostics.
    private fun queryDocumentDisplayName(resolver: ContentResolver, docUri: Uri): String? =
        try {
            resolver
                .query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameColumn =
                            cursor.getColumnIndexOrThrow(
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME
                            )
                        cursor.getString(nameColumn)
                    } else {
                        null
                    }
                }
        } catch (ignored: Exception) {
            null
        }

    /**
     * The retention warning's read-only existence sweep: every tracked row of [treeUri] paired with
     * whether its document still exists. The warning dialog starts it when it opens, independently
     * of the values the user goes on to choose, and the prospective deletion count is computed from
     * the result at OK.
     *
     * Read-only: nothing here deletes or writes, so the sweep cannot change what a later deletion
     * pass would do. Rows for other trees are untouched.
     *
     * Existence is decided from one children listing of the tree (the standard `DocumentsProvider`
     * enumeration), not from per-document queries: for a tree-scoped document URI, a missing file
     * makes `DocumentsProvider.query` throw `IllegalArgumentException` (from its `isChildDocument`
     * wrapper), not `FileNotFoundException` or null, so per-document probes cannot reliably tell
     * "gone" from "failed". The listing is conclusive only when the provider reports it complete;
     * an incomplete or unavailable listing keeps every row as present, because the warning must
     * never undercount a destructive change.
     */
    suspend fun sweepTrackedFilesForRetentionWarning(
        resolver: ContentResolver,
        treeUri: Uri,
        trackedFiles: TrackedBackupFileDao,
    ): List<SweptTrackedBackupFile> {
        val rows = trackedFiles.rowsForTreeUri(treeUri.toString())
        val listing = queryChildListing(resolver, treeUri)
        val swept =
            sweptTrackedBackupFiles(
                rows,
                listing,
                documentIdOf = { uriString ->
                    runCatching { DocumentsContract.getDocumentId(Uri.parse(uriString)) }
                        .getOrNull()
                },
            )
        Log.i(
            TAG,
            "Retention warning sweep: tree=$treeUri listing=${describeListing(listing)} " +
                "rows=${rows.size} present=${swept.count { it.exists }} " +
                "absent=${swept.count { !it.exists }}",
        )
        return swept
    }

    /**
     * Reads the current immediate children of [treeUri] in one query. Returns null when the listing
     * could not be read at all (dead tree, provider refusal, malformed URI); callers treat that as
     * "unknown", not as "everything is gone". A non-null listing carries the provider's
     * completeness: `EXTRA_LOADING` or `EXTRA_ERROR` means the IDs are a partial view, so an absent
     * ID proves nothing. `EXTRA_INFO` is informational and is ignored.
     */
    private fun queryChildListing(resolver: ContentResolver, treeUri: Uri): BackupChildListing? =
        try {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
            resolver
                .query(
                    childrenUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null,
                    null,
                    null,
                )
                ?.use { cursor ->
                    val extras = cursor.extras ?: Bundle.EMPTY
                    val complete =
                        !extras.getBoolean(DocumentsContract.EXTRA_LOADING, false) &&
                            extras.getString(DocumentsContract.EXTRA_ERROR) == null
                    val idColumn =
                        cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val ids = buildSet {
                        while (cursor.moveToNext()) {
                            val id = cursor.getString(idColumn)
                            if (id != null) add(id)
                        }
                    }
                    BackupChildListing(complete = complete, documentIds = ids)
                }
        } catch (e: Exception) {
            // Unreachable cancellation case (nothing here suspends); kept so a future
            // suspension point cannot turn a cancellation into an existence verdict.
            if (e is CancellationException) throw e
            Log.w(TAG, "Retention child listing failed: $treeUri", e)
            null
        }

    private fun describeListing(listing: BackupChildListing?): String =
        when {
            listing == null -> "unavailable"
            listing.complete -> "complete(${listing.documentIds.size})"
            else -> "incomplete(${listing.documentIds.size})"
        }

    /**
     * The hard-coded automated backup filename for a date, e.g. "dayfile_2026_10_26.db". Pure so
     * the caller's injected clock stays the only date source.
     */
    fun backupFileNameFor(date: LocalDate): String =
        "dayfile_" + date.format(BACKUP_FILE_NAME_DATE_FORMAT) + ".db"

    /**
     * The backup filename for a given instant. Uses the same derivation as the write path, so a
     * caller that needs the requested name (the worker's failure-row fallback) gets exactly what
     * the attempt used.
     */
    fun backupFileNameForInstant(nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        backupFileNameFor(Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate())

    /**
     * Snapshots the currently persisted URI grants into plain data, so grant-validity logic can run
     * (and be unit-tested) without framework objects.
     */
    fun persistedBackupGrants(contentResolver: ContentResolver): List<PersistedUriGrant> =
        contentResolver.persistedUriPermissions.map {
            PersistedUriGrant(uri = it.uri.toString(), canWrite = it.isWritePermission)
        }

    /**
     * Whether [storedUri] still refers to a persisted grant that permits writing. The grant can
     * disappear independently of the stored preference (cleared app data, revoked access, unmounted
     * volume), so the stored URI is never trusted on its own.
     *
     * This is only the grant half of the "location usable" verdict: the platform's permission
     * record says nothing about whether the tree's target still exists - a renamed, moved or
     * deleted folder or an expired cloud session keeps its grant listed while every write fails.
     * The responsiveness half is [queryBackupTreeDocument]; combine both for the full verdict.
     */
    fun isBackupGrantValid(storedUri: String?, persistedGrants: List<PersistedUriGrant>): Boolean =
        storedUri != null && persistedGrants.any { it.uri == storedUri && it.canWrite }

    /**
     * Releases every persisted URI grant this app holds except [keepUri]. The app only ever
     * persists one grant - the backup tree selected in Settings - so any other persisted grant is
     * stale: one left behind by a location change that never committed, for example the process
     * dying while the "this folder holds old backups" warning was open. Releasing them keeps the
     * grant store tidy and keeps "only the current folder is writable" true; the platform's own
     * pruning is oldest-first at a 512-grant cap, which is not targeted and can evict the live
     * grant instead, so we do not rely on it.
     *
     * Best-effort: a grant that cannot be released is logged and skipped. [keepUri] may be null (no
     * location stored yet), which releases everything.
     */
    fun releaseStaleBackupGrants(resolver: ContentResolver, keepUri: String?) {
        val grants =
            try {
                resolver.persistedUriPermissions
            } catch (e: Exception) {
                // Reading the grant store is best-effort: a failure here must not break the
                // location-selection flow, and the next attempt will try again.
                Log.w(TAG, "Reading persisted URI grants failed", e)
                return
            }
        grants.forEach { permission ->
            if (permission.uri.toString() == keepUri) return@forEach
            try {
                resolver.releasePersistableUriPermission(
                    permission.uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                Log.i(TAG, "Released stale persisted URI grant: ${permission.uri}")
            } catch (e: Exception) {
                // Unreachable cancellation case (nothing here suspends); kept so a future
                // suspension point cannot turn a cancellation into a swallowed failure.
                if (e is CancellationException) throw e
                Log.w(TAG, "Releasing stale persisted URI grant failed: ${permission.uri}", e)
            }
        }
    }

    // The budget the tree query gets before it is abandoned as inconclusive. Arbitrary:
    // generous enough that a local provider's instant answer never reaches it, small enough
    // that a slow provider cannot sit on the verdict for long.
    private const val TREE_QUERY_TIMEOUT_MILLIS = 2_000L

    /**
     * The outcome of one query against a tree's root document. This one query is both the
     * responsiveness half of the location verdict and the display-name source for the Settings
     * tile, so the tile and the home screen share the same probe instead of each paying for their
     * own.
     *
     * Why three outcomes: the difference between "the tree told us it is unusable" and "we stopped
     * waiting" matters. A query that throws, or comes back with no row, is conclusive - the tree
     * does not answer, the location is not usable (a dead path typically throws
     * FileNotFoundException here). A query that simply never came back inside the budget must NOT
     * flip a previously-usable verdict to unusable: that would nag the banner over a slow provider.
     * The caller keeps whatever it previously held.
     */
    sealed interface BackupTreeQuery {
        /**
         * The tree answered. [displayName] is the root document's name, or null if it carries none.
         */
        data class Answered(val displayName: String?) : BackupTreeQuery

        /**
         * The tree answered wrongly: the query threw, or returned no row. Conclusively not usable.
         */
        data object Failed : BackupTreeQuery

        /** No answer within the budget. Neither the verdict nor the tile state moves. */
        data object Inconclusive : BackupTreeQuery
    }

    /**
     * Queries [treeUri]'s root document, bounded by [TREE_QUERY_TIMEOUT_MILLIS]. Callers run on
     * Dispatchers.IO; the query itself is a blocking binder call.
     *
     * The budget is enforced by cancelling the query's [CancellationSignal] from a timer, not by
     * coroutine cancellation: the query has no suspension points, so a coroutine timeout cannot
     * interrupt it. Providers that honour the signal (the framework's own do) abort promptly and
     * the result is [BackupTreeQuery.Inconclusive]; one that ignores it keeps the calling thread
     * occupied until the call returns, with the previous verdict standing.
     */
    suspend fun queryBackupTreeDocument(resolver: ContentResolver, treeUri: Uri): BackupTreeQuery =
        coroutineScope {
            val signal = CancellationSignal()
            // Flipped the instant the timer cancels the signal, so a query aborted by OUR
            // budget is recognisable as inconclusive rather than as the tree having failed.
            val timedOut = AtomicBoolean(false)
            val canceller = launch {
                delay(TREE_QUERY_TIMEOUT_MILLIS)
                timedOut.set(true)
                signal.cancel()
            }
            try {
                try {
                    val documentUri =
                        DocumentsContract.buildDocumentUriUsingTree(
                            treeUri,
                            DocumentsContract.getTreeDocumentId(treeUri),
                        )
                    resolver
                        .query(
                            documentUri,
                            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                            null,
                            null,
                            null,
                            signal,
                        )
                        ?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val nameColumn =
                                    cursor.getColumnIndexOrThrow(
                                        DocumentsContract.Document.COLUMN_DISPLAY_NAME
                                    )
                                BackupTreeQuery.Answered(cursor.getString(nameColumn))
                            } else {
                                // Answered-but-empty for a tree root is anomalous: conclusive
                                // failure, and logged - the QA filter needs to tell this case
                                // apart from a permission refusal or a timeout.
                                Log.w(TAG, "Backup tree query answered with no row: $treeUri")
                                BackupTreeQuery.Failed
                            }
                        }
                        // A null cursor is the wrapper's swallowed-failure case:
                        // conclusive, not inconclusive - and logged here, unlike the
                        // wrapper's own swallowed cause.
                        ?: run {
                            Log.w(TAG, "Backup tree query returned null: $treeUri")
                            BackupTreeQuery.Failed
                        }
                } catch (e: Exception) {
                    // Unreachable today (nothing here suspends); kept so a future suspension
                    // point cannot turn a cancellation into Failed.
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Backup tree query failed: $treeUri", e)
                    if (timedOut.get()) BackupTreeQuery.Inconclusive else BackupTreeQuery.Failed
                }
            } finally {
                canceller.cancel()
                // Harmless once the query is done; it is the timeout path's actual stopper.
                signal.cancel()
            }
        }

    /**
     * Validates and restores the database from the given URI. Returns normally if the restore
     * succeeded (caller must restart the app). Throws [UserVisibleException] if the source is not a
     * valid app database or is from a newer app version.
     *
     * The live database is closed before the swap and the replacement is staged as a sibling of the
     * live file so the final rename is atomic; see the inline comments.
     *
     * [databaseName] allows instrumented tests to operate on a scratch database instead of the
     * production one (instrumented tests share the app's data directory).
     */
    fun restore(
        context: Context,
        db: MainDatabase,
        uri: Uri,
        databaseName: String = MainDatabase.DATABASE_NAME,
    ) {
        // Serialized against every backup path via [lock]: a backup's VACUUM INTO holding a
        // read on the live database while restore reaches db.close() can disrupt the close and
        // turn an otherwise successful restore into a restart-demanding failure.
        synchronized(lock) { restoreInternal(context, db, uri, databaseName) }
    }

    private fun restoreInternal(
        context: Context,
        db: MainDatabase,
        uri: Uri,
        databaseName: String,
    ) {
        val tempFile = File(context.cacheDir, TEMP_RESTORE_FILE)
        // Staged next to the live database so the final rename stays within one filesystem:
        // renameTo silently fails across filesystems, and cacheDir may be a different volume
        // from the databases directory.
        val stagedFile = File(context.getDatabasePath(databaseName).parentFile, TEMP_RESTORE_FILE)
        tempFile.delete()
        stagedFile.delete()

        // Whether the main database's Room instance has been closed yet. Everything up to that
        // point is safe to fail ordinarily; after it, the process holds a closed dependency graph
        // and the only recovery is a restart (see RestoreClosedDatabaseException below).
        var closed = false

        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { input.copyTo(it) }
            }
                ?: throw UserVisibleException(
                    R.string.message_an_error_occurred_restoring,
                    technicalDetail = "openInputStream returned null",
                )

            // Sanity-check the imported file before touching the live database.
            // We open with the framework SQLiteDatabase (not Room) purely to inspect it.
            SQLiteDatabase.openDatabase(tempFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                .use { sqliteDb ->
                    if (!sqliteDb.isDatabaseIntegrityOk) {
                        throw UserVisibleException(
                            R.string.message_the_database_to_restore_was_not_created_with_this_app,
                            technicalDetail = "Database integrity check failed",
                        )
                    }
                    val tables =
                        sqliteDb
                            .rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null)
                            .use { cursor ->
                                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
                            }
                    if (!tables.containsAll(EXPECTED_TABLES)) {
                        throw UserVisibleException(
                            R.string.message_the_database_to_restore_was_not_created_with_this_app,
                            technicalDetail = "Missing expected tables: $EXPECTED_TABLES",
                        )
                    }
                    val userVersion = sqliteDb.version
                    if (userVersion > MAIN_DB_SCHEMA_VERSION) {
                        throw UserVisibleException(
                            R.string.message_database_to_restore_too_new,
                            listOf(userVersion, MAIN_DB_SCHEMA_VERSION),
                            technicalDetail = "DB version $userVersion > $MAIN_DB_SCHEMA_VERSION",
                        )
                    }
                }

            // Stage the validated replacement as a SIBLING of the live file, so the final swap
            // can be a same-filesystem rename. This deliberately happens BEFORE db.close().
            // The copy is the only step in the whole restore that can realistically fail (out of
            // space, quota, permissions), and while Room is still open a failure here is an
            // ordinary error: the live database is untouched and every DAO, repository and
            // ViewModel reference to it remains usable, so the app carries on unaffected.
            tempFile.copyTo(stagedFile, overwrite = true)

            // Now swap. db.close() must precede the rename: it checkpoints and removes the
            // WAL/SHM sidecars, so the live file is self-contained and nothing holds stale
            // handles when it is replaced. (The reverse order would risk close() checkpointing
            // stale pages back over the freshly renamed file.)
            //
            // renameTo is atomic within a filesystem (on Android it maps to rename(2), which
            // replaces the destination), so unlike delete-then-copy there is no window where
            // process death leaves the app with no database at all. If the rename fails the old
            // file is still there - no data loss - but every existing Room reference is now
            // closed and Room will not reopen them, so the caller is told via
            // RestoreClosedDatabaseException that a restart is the only way back.
            val liveFile = context.getDatabasePath(databaseName)
            // Set before the call, not after: from the moment close() begins, the DAO graph is
            // potentially gone, so a failure inside close() itself must force a restart too.
            closed = true
            db.close()
            MainDatabase.resetInstanceForRestore()

            if (!stagedFile.renameTo(liveFile)) {
                throw UserVisibleException(
                    R.string.message_an_error_occurred_restoring,
                    technicalDetail = "stagedFile.renameTo(liveFile) returned false",
                )
            }
        } catch (e: CancellationException) {
            // Structured concurrency, not a restore failure: never wrap this, or the caller would
            // report a restart it does not need.
            throw e
        } catch (e: Exception) {
            if (closed) throw RestoreClosedDatabaseException(e)
            throw e
        } finally {
            tempFile.delete()
            stagedFile.delete()
        }
    }

    private const val TAG = "BackupRestoreHelper"
}

/**
 * What one retention deletion pass did, carried programmatically so the caller resolves the
 * localized summary and detail fragments at write time - the pass itself never renders text.
 */
data class BackupRetentionPassResult(
    /**
     * Display names of documents this pass deleted, in pass order. Already-gone rows are dropped
     * silently and do not appear here.
     */
    val deletedFiles: List<String>,
    /** Files whose deletion was attempted and did not happen; their tracked rows stay. */
    val failedFiles: List<FailedRetentionDeletion>,
) {
    /**
     * A file that survived the pass. [outcome] is [RetentionDeleteOutcome.Refused] (the provider
     * refused; the log fragment is the localized refusal sentence) or
     * [RetentionDeleteOutcome.Failed] (any other failure; the fragment is the verbatim text).
     */
    data class FailedRetentionDeletion(val fileName: String, val outcome: RetentionDeleteOutcome)
}

/**
 * Minimal snapshot of a persisted URI permission, for grant-validity checks and their tests. The
 * framework's `UriPermission` has no public constructor, so logic that decides on grants is written
 * against this and fed from `BackupRestoreHelper.persistedBackupGrants`.
 */
data class PersistedUriGrant(val uri: String, val canWrite: Boolean)

/**
 * Carries the write-path facts a caller needs when an automated backup fails after a document was
 * created, thrown only by [BackupRestoreHelper.backupToDirectory] (via
 * [BackupRestoreHelper.writeSnapshotToDirectory]) in that situation. A create-phase failure (no
 * document exists) surfaces as an ordinary exception instead.
 *
 * [actualFileName] is the document's real display name: the provider may have altered the requested
 * name, so this is the only trustworthy name for a log row. [cleanupSucceeded] records whether the
 * best-effort delete of the partially written document succeeded; false means a partial file
 * remains in the backup folder, which the retention table (recording every document this app
 * created) will eventually remove.
 *
 * [cause] is the underlying failure, kept unwrapped for classification: a [UserVisibleException]
 * cause preserves its localized sentence for the banner, any other cause is unclassified.
 * CancellationException is deliberately not wrapped - cleanup runs first, then it propagates bare.
 */
internal class BackupWriteException(
    val actualFileName: String,
    val cleanupSucceeded: Boolean,
    override val cause: Throwable,
) : Exception(cause)

/**
 * Thrown when [BackupRestoreHelper.restore] fails at a point where the live database's Room
 * instance has already been closed.
 *
 * By the time this is raised the process holds a closed dependency graph: the `MainDatabase`, DAOs,
 * repositories and ViewModels obtained before the restore are all unusable, and clearing
 * `MainDatabase.INSTANCE` only lets a *future* `getDatabase()` call build a new instance - it
 * cannot repair the references already handed out. The next database-backed screen the user reaches
 * would therefore throw. Restarting the process is the only reliable recovery, so callers must
 * present a restart rather than a dismissible error.
 *
 * The old live database is still intact whenever this is thrown, so no user data is at risk.
 * [cause] is the underlying failure (for example a failed rename).
 */
class RestoreClosedDatabaseException(cause: Throwable) : Exception(cause)
