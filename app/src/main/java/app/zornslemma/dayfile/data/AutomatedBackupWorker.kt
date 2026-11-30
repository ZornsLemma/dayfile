package app.zornslemma.dayfile.data

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.zornslemma.dayfile.R
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * The scheduled automatic backup: writes today's snapshot file to the granted directory.
 *
 * Interval and location are read at run time, so a settings change takes effect on the next run
 * with no extra wiring. [reconcile] repairs a lost or never-created registration at app start
 * (settings restored onto a fresh device, a wiped WorkManager database, a leftover neverRegister QA
 * session) so automation cannot end up silently dead.
 *
 * Each run is one attempt: write the snapshot, log the row, cancel any failure notification on
 * success, then run the retention pass and annotate the row. The order is deliberate - the pass
 * runs last so a long or interrupted pass can lose only the annotation, never the success row or
 * the log record. Every run writes exactly one log row, and a log failure never fails the backup. A
 * failed attempt also posts the failure notification when that setting is on; manual "Backup now"
 * runs never log.
 */
class AutomatedBackupWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val appContext = applicationContext
            val settingsRepository = SettingsRepository(appContext)

            // Automation may have been switched off between scheduling and now; do nothing rather
            // than sneak in one last backup. The cancel path normally removes the work, so this
            // only covers the race.
            val intervalDays = settingsRepository.backupIntervalDays.first()
            val storedLocation = settingsRepository.backupLocationUri.first()
            if (intervalDays <= 0 || storedLocation == null) {
                return@withContext Result.success()
            }
            val failureNotificationsEnabled =
                settingsRepository.backupFailureNotificationsEnabled.first()
            val retentionDays = settingsRepository.backupRetentionDays.first()

            val eventLogDao = SystemDatabase.getDatabase(appContext).backupLogEventDao()
            val trackedFiles = SystemDatabase.getDatabase(appContext).trackedBackupFileDao()
            // One clock observation for the whole attempt: the write path derives both the per-day
            // filename and the tracked-file record from it, so they cannot disagree.
            val nowMillis = System.currentTimeMillis()
            try {
                // The write path returns the document's actual display name (createDocument may
                // alter the requested one), so the row records what was really written.
                val actualFileName =
                    BackupRestoreHelper.backupToDirectory(
                        appContext,
                        MainDatabase.getDatabase(appContext),
                        Uri.parse(storedLocation),
                        trackedFiles,
                        nowMillis,
                    )
                val rowId =
                    logAttempt(
                        eventLogDao,
                        success = true,
                        directoryUri = storedLocation,
                        fileName = actualFileName,
                        cleanupFailed = false,
                        message = null,
                        technicalDetail = null,
                    )
                // Success ends the failure condition, so clear any notification from an earlier
                // failed attempt.
                BackupNotifications.cancel(appContext)
                // Retention pass last: the success row and notification are already done, so a long
                // or dying pass can only lose the annotation.
                runRetentionPass(
                    eventLogDao,
                    trackedFiles,
                    rowId,
                    storedLocation,
                    retentionDays,
                    nowMillis,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A post-create failure arrives wrapped in BackupWriteException: actualFileName is
                // the document the provider really created, and cleanupSucceeded reports the
                // best-effort delete. A create-phase failure has no document, so it keeps the
                // requested name.
                val write = e as? BackupWriteException
                val cause = write?.cause ?: e
                val message = localizedMessageFor(cause)
                logAttempt(
                    eventLogDao,
                    success = false,
                    directoryUri = storedLocation,
                    fileName =
                        write?.actualFileName
                            ?: BackupRestoreHelper.backupFileNameForInstant(nowMillis),
                    cleanupFailed = write != null && !write.cleanupSucceeded,
                    message = message,
                    technicalDetail = technicalDetailFor(cause),
                )
                // The log row is written before the notification, so the notification never
                // references a row that failed to insert. The post is best-effort: notify() is a
                // silent no-op when notifications are unavailable, so there is no permission check
                // here.
                if (failureNotificationsEnabled) {
                    BackupNotifications.postFailure(appContext, message)
                }
            }

            // We always return success: the log row is the outcome record, and a failure result
            // would only add a backoff retry between scheduled periods.
            Result.success()
        }

    // Returns the inserted row's id, or null when the insert failed: the deletion pass skips
    // its annotation then but still runs - deletion is not hostage to the log either.
    private suspend fun logAttempt(
        dao: BackupLogEventDao,
        success: Boolean,
        directoryUri: String,
        fileName: String,
        cleanupFailed: Boolean,
        message: String?,
        technicalDetail: String?,
    ): Long? {
        return try {
            val id =
                dao.insert(
                    BackupLogEventEntity(
                        timestamp = System.currentTimeMillis(),
                        success = success,
                        directoryUri = directoryUri,
                        fileName = fileName,
                        cleanupFailed = cleanupFailed,
                        message = message,
                        technicalDetail = technicalDetail,
                    )
                )
            Log.i(
                TAG,
                "Log row written (success=$success target=$directoryUri/$fileName " +
                    "cleanupFailed=$cleanupFailed): " +
                    "localized=\"${message ?: "-"}\" technical=\"${technicalDetail ?: "-"}\"",
            )
            id
        } catch (e: Exception) {
            // Never swallow CancellationException (it is an Exception subtype): a cancelled
            // worker must unwind, not log a bogus "writing the log row failed" and carry on.
            if (e is CancellationException) throw e
            Log.e(TAG, "Writing the backup log row failed", e)
            null
        }
    }

    // The retention deletion pass, called only from the success path. Runs whenever retention
    // is on; the annotation is skipped when the success row could not be inserted. Deletion
    // outcomes are logged only, with no banner or notification: a file we failed to delete is
    // merely untidy, and safely so - the banner and notification are reserved for data-loss
    // warnings.
    private suspend fun runRetentionPass(
        eventLogDao: BackupLogEventDao,
        trackedFiles: TrackedBackupFileDao,
        rowId: Long?,
        storedLocation: String,
        retentionDays: Int,
        nowMillis: Long,
    ) {
        if (retentionDays <= 0) {
            return
        }
        val result =
            try {
                BackupRestoreHelper.runRetentionDeletionPass(
                    applicationContext.contentResolver,
                    Uri.parse(storedLocation),
                    trackedFiles,
                    retentionDays,
                    nowMillis,
                    millisPerDay = BackupDebugFlags.millisPerDay,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Retention deletion pass failed", e)
                null
            }
        if (rowId == null || result == null) {
            return
        }
        // Only annotate when the pass actually did something; null columns mean "nothing to
        // report" (pass skipped, tree-check failure, or nothing expired).
        if (result.deletedFiles.isEmpty() && result.failedFiles.isEmpty()) {
            return
        }
        try {
            val summary = cleanupSummary(result.deletedFiles.size, result.failedFiles.size)
            val detail =
                (result.deletedFiles +
                        result.failedFiles.map { failure ->
                            failure.fileName + " — " + cleanupFragmentFor(failure.outcome)
                        })
                    .joinToString("\n")
            eventLogDao.updateCleanupResult(rowId, summary, detail)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Annotating the success row with the cleanup result failed", e)
        }
    }

    // The cleanup summary's localized text, resolved at write time (the locale is baked in,
    // as for the failure rows' messages).
    private fun cleanupSummary(deleted: Int, failed: Int): String {
        val resources = applicationContext.resources
        return when {
            deleted == 0 ->
                resources.getQuantityString(
                    R.plurals.backup_cleanup_summary_not_removed,
                    failed,
                    failed,
                )
            failed == 0 ->
                resources.getQuantityString(
                    R.plurals.backup_cleanup_summary_removed,
                    deleted,
                    deleted,
                )
            else -> {
                // Two pseudo-sentences joined with "/" rather than one sentence with two
                // plurals, which i18n handles badly.
                val removed =
                    resources.getQuantityString(
                        R.plurals.backup_cleanup_summary_removed,
                        deleted,
                        deleted,
                    )
                removed +
                    " / " +
                    resources.getQuantityString(
                        R.plurals.backup_cleanup_summary_not_removed,
                        failed,
                        failed,
                    )
            }
        }
    }

    // The per-file fragment for a cleanup_detail line's "name — fragment" format: the refusal
    // sentence for a refusal, the exception's verbatim text otherwise. Deleted and AlreadyGone
    // cannot appear here (only failures land in failedFiles).
    private fun cleanupFragmentFor(outcome: RetentionDeleteOutcome): String =
        when (outcome) {
            is RetentionDeleteOutcome.Failed -> outcome.verbatim
            else -> applicationContext.getString(R.string.backup_cleanup_file_not_removed)
        }

    // The failure row's two log columns. message is the UserVisibleException's string resource,
    // resolved through the current resources at write time so the locale is baked in and the
    // display never re-resolves it. technicalDetail is usually the exception's verbatim text,
    // but may be a localized fact the user can act on. An unclassified throwable has no
    // localized sentence, so its row is title-only, like the banner. If the resource fails to
    // resolve, the row becomes title-only too rather than logging a wrong string.
    private fun localizedMessageFor(e: Throwable): String? =
        (e as? UserVisibleException)?.let { uve ->
            try {
                applicationContext.getString(uve.resId, *uve.args.toTypedArray())
            } catch (ignored: Exception) {
                null
            }
        }

    private fun technicalDetailFor(e: Throwable): String? =
        when (e) {
            is UserVisibleException -> e.technicalDetail
            else -> e.unclassifiedTechnicalDetail()
        }

    companion object {
        private const val TAG = "AutomatedBackupWorker"

        // Shared with the banner's audit trail so one logcat filter replays the whole story.
        private const val BANNER_TAG = "BackupBanner"

        const val UNIQUE_WORK_NAME = "automated-backup"

        /**
         * App start: make the WorkManager registration match the settings.
         *
         * The reads are not atomic with the enqueue - a config change racing in between could be
         * briefly overwritten - but both sides read the same settings, and the next change or
         * launch repairs it.
         */
        suspend fun reconcile(context: Context) {
            val appContext = context.applicationContext
            val settingsRepository = SettingsRepository(appContext)
            val intervalDays = settingsRepository.backupIntervalDays.first()
            val locationStored = settingsRepository.backupLocationUri.first() != null
            val action =
                backupReconcileDecision(
                    intervalDays,
                    locationStored,
                    BackupDebugFlags.neverRegister,
                )
            // One line per app start: a repair or cancellation is silent otherwise, and this
            // decision is the first thing to check when the stalled banner says nothing has
            // been attempted.
            Log.i(
                BANNER_TAG,
                "Reconcile: interval=$intervalDays locationStored=$locationStored -> $action",
            )
            when (action) {
                is BackupReconcileAction.Register ->
                    enqueueOrUpdate(appContext, action.intervalDays)
                BackupReconcileAction.Cancel -> cancel(appContext)
            }
        }

        fun enqueueOrUpdate(context: Context, intervalDays: Int) {
            // neverRegister QA build: cancel rather than enqueue, so no registration can exist
            // or survive - including one left by an earlier build.
            if (BackupDebugFlags.neverRegister) {
                cancel(context)
                return
            }
            // Under day compression one "day" is 15 minutes for any n, so an n-day schedule
            // needs n * 15 minutes.
            val periodMillis =
                if (BackupDebugFlags.dayCompression) {
                    intervalDays.toLong() * BackupDebugFlags.COMPRESSED_DAY_MILLIS
                } else {
                    TimeUnit.DAYS.toMillis(intervalDays.toLong())
                }
            // Fresh registrations anchor at the next local 03:30; under day-compression QA the
            // anchor is dropped so sessions are not hostage to the clock. The delay is set on
            // every enqueue: on UPDATE with an unchanged interval WorkManager keeps the
            // existing anchor and ignores the new delay, so app-start reconciles do not
            // re-anchor.
            val initialDelayMillis =
                if (BackupDebugFlags.dayCompression) {
                    0L
                } else {
                    initialDelayMillisToNextAnchor(
                        System.currentTimeMillis(),
                        ZoneId.systemDefault(),
                    )
                }
            val request =
                PeriodicWorkRequestBuilder<AutomatedBackupWorker>(
                        periodMillis,
                        TimeUnit.MILLISECONDS,
                    )
                    .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
                    .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request,
                )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }
}

/** What app-start reconciliation should do. */
sealed interface BackupReconcileAction {
    data class Register(val intervalDays: Int) : BackupReconcileAction

    data object Cancel : BackupReconcileAction
}

/**
 * Pure decision for [AutomatedBackupWorker.reconcile], JVM-tested. Same "automation is on"
 * predicate as the warning banner (interval > 0 and a stored location). Grant validity is
 * deliberately ignored: with a broken grant the job should still run, fail, and be reported by the
 * banner.
 */
internal fun backupReconcileDecision(
    intervalDays: Int,
    locationStored: Boolean,
    neverRegister: Boolean,
): BackupReconcileAction =
    when {
        neverRegister -> BackupReconcileAction.Cancel
        intervalDays > 0 && locationStored -> BackupReconcileAction.Register(intervalDays)
        else -> BackupReconcileAction.Cancel
    }

/** The fresh-registration anchor target: 03:30 local. */
private val SCHEDULE_ANCHOR_TIME: LocalTime = LocalTime.of(3, 30)

/**
 * Pure decision for the fresh-registration anchor: the delay until the next 03:30 in [zone], zero
 * when [nowMillis] is exactly at the target. 03:30 leaves ~20 hours of headroom for system lateness
 * before the per-date filename could wobble, and sits outside common DST gaps (02:00-03:00 local),
 * so "next 03:30" never lands in a nonexistent local time.
 *
 * The delay is elapsed time, computed once: WorkManager's grid is elapsed-based, so a DST
 * transition shifts the anchor's local time by ±1h - harmless here, since what the anchor protects
 * is the calendar-date stability of the filename.
 */
internal fun initialDelayMillisToNextAnchor(nowMillis: Long, zone: ZoneId): Long {
    val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
    var nextAnchor = now.toLocalDate().atTime(SCHEDULE_ANCHOR_TIME).atZone(zone)
    if (nextAnchor.toInstant().isBefore(now.toInstant())) {
        nextAnchor = nextAnchor.plusDays(1)
    }
    return Duration.between(now.toInstant(), nextAnchor.toInstant()).toMillis()
}
