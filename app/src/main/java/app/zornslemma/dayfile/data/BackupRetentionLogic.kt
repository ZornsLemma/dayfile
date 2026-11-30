package app.zornslemma.dayfile.data

// Retention decision logic, kept pure so production and the JVM tests run the exact same code.
//
// Time-window retention: a tracked file is deleted once its recorded creation timestamp is more
// than retentionDays days old. The comparison is duration-based - no calendar dates or
// timezones, because nothing re-derives a date: a file created at 23:00 and one created at
// 01:00 both live exactly retentionDays days. The day length is a defaulted input so the QA
// day-compression flag reaches the decision through the caller rather than this pure code
// reading debug state; production passes 24h, a compressed QA build passes 15 minutes.

// The production day length. The ui-layer banner logic uses this constant too; it lives here
// because data must not import from ui.
const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000

/**
 * Whether a tracked backup file is older than the retention window, i.e. deletable at the next
 * pass. retentionDays <= 0 means "keep all backups": nothing is ever expired.
 *
 * A device clock set backwards makes ages shrink or go negative, so nothing is deleted until the
 * clock catches up. That is the safe direction, and gross clock errors break every time-based
 * feature equally.
 */
internal fun isTrackedBackupFileExpired(
    createdAtMillis: Long,
    nowMillis: Long,
    retentionDays: Int,
    millisPerDay: Long = MILLIS_PER_DAY,
): Boolean = retentionDays > 0 && nowMillis - createdAtMillis > retentionDays * millisPerDay

/**
 * The rows a deletion pass should attempt: those of [rows] whose age exceeds the retention window.
 * Rows younger than the cutoff are left for a later pass (a stale row's delete attempt happens when
 * it finally expires and self-heals then), and retentionDays <= 0 selects nothing.
 */
internal fun expiredTrackedBackupFiles(
    rows: List<TrackedBackupFileEntity>,
    nowMillis: Long,
    retentionDays: Int,
    millisPerDay: Long = MILLIS_PER_DAY,
): List<TrackedBackupFileEntity> =
    if (retentionDays <= 0) {
        emptyList()
    } else {
        rows.filter {
            isTrackedBackupFileExpired(it.createdAt, nowMillis, retentionDays, millisPerDay)
        }
    }

/**
 * One deletion attempt against a tracked document, expressed without framework objects so
 * [classifyRetentionDeleteAttempt] is JVM-testable. The pass maps the framework's possible
 * observations - deleteDocument returning true or false, a thrown FileNotFoundException, any other
 * throw - onto these.
 */
internal sealed interface RetentionDeleteAttempt {
    /** deleteDocument returned true: this pass deleted the document. */
    data object Deleted : RetentionDeleteAttempt

    /** The delete threw FileNotFoundException: the document was already gone. */
    data object NotFound : RetentionDeleteAttempt

    /**
     * deleteDocument returned false: the provider refused; the cause is not recoverable through the
     * API.
     */
    data object Refused : RetentionDeleteAttempt

    /** Any other exception. */
    data class Threw(val cause: Throwable) : RetentionDeleteAttempt
}

/**
 * The classified outcome of one deletion attempt. [Deleted] means this pass deleted the document
 * and it is recorded in the log by its bare name; [AlreadyGone] means the document was already gone
 * before this pass (the user or something else removed it) - the tracked row is dropped, but the
 * file is not user news and does not count as removed. [Refused] and [Failed] keep the row (a kept
 * row claims a file that may still exist, and a later pass re-attempts it) and carry what the log's
 * cleanup detail should say about it.
 *
 * Public rather than internal because the public BackupRetentionPassResult's
 * FailedRetentionDeletion carries one as its outcome property, and Kotlin does not let a public API
 * expose an internal type.
 */
sealed interface RetentionDeleteOutcome {
    /** This pass deleted the document (deleteDocument returned true). */
    data object Deleted : RetentionDeleteOutcome

    /** The delete threw FileNotFoundException: the document was already gone before this pass. */
    data object AlreadyGone : RetentionDeleteOutcome

    /** The provider refused the delete; the log fragment is the localized refusal sentence. */
    data object Refused : RetentionDeleteOutcome

    /** Any other failure; the log fragment is the exception's verbatim text. */
    data class Failed(val verbatim: String) : RetentionDeleteOutcome
}

internal fun classifyRetentionDeleteAttempt(
    attempt: RetentionDeleteAttempt
): RetentionDeleteOutcome =
    when (attempt) {
        RetentionDeleteAttempt.Deleted -> RetentionDeleteOutcome.Deleted
        RetentionDeleteAttempt.NotFound -> RetentionDeleteOutcome.AlreadyGone
        RetentionDeleteAttempt.Refused -> RetentionDeleteOutcome.Refused
        is RetentionDeleteAttempt.Threw -> RetentionDeleteOutcome.Failed(attempt.cause.toString())
    }

// The settings warning flow's inputs and decision. The existence sweep itself is framework
// work (BackupRestoreHelper.sweepTrackedFilesForRetentionWarning); what reaches the destructive
// dialog's decision is pure and covered by the JVM tests here.

/**
 * A read-only listing of a tree's immediate children, as reported by the provider. [complete] is
 * false when the provider signalled that it is still loading (`EXTRA_LOADING`) or reported an error
 * (`EXTRA_ERROR`); in that case [documentIds] contains only what was returned so far, and an absent
 * ID proves nothing. A null listing (handled by the callers) means the query could not be read at
 * all.
 */
internal data class BackupChildListing(val complete: Boolean, val documentIds: Set<String>)

/**
 * One tracked row plus what the read-only existence sweep concluded about its document. [exists] is
 * conclusive only when the child listing is complete: a tracked document ID that is present exists,
 * and one that is absent is gone. When the listing is incomplete or unavailable, every row counts
 * as present, because the warning must never undercount a destructive change.
 */
data class SweptTrackedBackupFile(val row: TrackedBackupFileEntity, val exists: Boolean)

/**
 * Classifies tracked rows against a children listing for the warning sweep. [documentIdOf] extracts
 * the document ID from a row's document URI (in production `DocumentsContract.getDocumentId`); a
 * null ID (malformed URI) counts as present.
 */
internal fun sweptTrackedBackupFiles(
    rows: List<TrackedBackupFileEntity>,
    listing: BackupChildListing?,
    documentIdOf: (String) -> String?,
): List<SweptTrackedBackupFile> =
    rows.map { row ->
        val documentId = documentIdOf(row.documentUri)
        val exists =
            when {
                listing == null || !listing.complete -> true
                documentId == null -> true
                else -> documentId in listing.documentIds
            }
        SweptTrackedBackupFile(row, exists)
    }

/** What the deletion pass should do with one expired row. */
internal enum class RetentionRowAction {
    /** The document is present (or its existence is unknown): attempt the delete. */
    DELETE,

    /** A complete listing proves the document is gone: drop the row without deleting. */
    ALREADY_GONE,
}

/**
 * The deletion pass's per-row decision. Only a complete listing can prove absence; an incomplete
 * listing, an unavailable listing, or a malformed document ID falls back to attempting the delete
 * (which either succeeds or fails harmlessly).
 */
internal fun retentionRowAction(
    listing: BackupChildListing?,
    documentId: String?,
): RetentionRowAction =
    if (
        listing != null &&
            listing.complete &&
            documentId != null &&
            documentId !in listing.documentIds
    ) {
        RetentionRowAction.ALREADY_GONE
    } else {
        RetentionRowAction.DELETE
    }

/**
 * The outcome of the retention warning's read-only existence sweep. [Completed] carries the swept
 * rows, including an empty list when there is genuinely nothing to check; [Failed] means the sweep
 * could not run at all (the QA failure flag, or an unexpected caller-side failure), so the
 * prospective deletion count is unknown and the caller must warn rather than assume zero.
 */
internal sealed interface RetentionSweepResult {
    data class Completed(val files: List<SweptTrackedBackupFile>) : RetentionSweepResult

    data object Failed : RetentionSweepResult
}

/**
 * How many tracked backup files of the current location would be deleted under [retentionDays]: the
 * swept rows that still exist and whose recorded creation timestamp already exceeds the prospective
 * window. retentionDays <= 0 selects nothing.
 */
internal fun prospectiveRetentionDeletionCount(
    swept: List<SweptTrackedBackupFile>,
    retentionDays: Int,
    nowMillis: Long,
    millisPerDay: Long = MILLIS_PER_DAY,
): Int =
    if (retentionDays <= 0) {
        0
    } else {
        swept.count {
            it.exists &&
                isTrackedBackupFileExpired(it.row.createdAt, nowMillis, retentionDays, millisPerDay)
        }
    }

/**
 * Whether confirming a combined automation dialog change must first show the deletion warning: the
 * change leaves automation on, leaves (or turns) deletion on, the prospective count is greater than
 * zero, and something actually changed. This unifies lowering retention, enabling automation over a
 * backlog (the off->on transition is itself the change), and both at once; a same-everything
 * confirm warns of nothing.
 */
internal fun shouldWarnAboutRetentionChange(
    oldIntervalDays: Int,
    newIntervalDays: Int,
    oldRetentionDays: Int,
    newRetentionDays: Int,
    prospectiveDeletionCount: Int,
): Boolean =
    prospectiveDeletionCount > 0 &&
        shouldWarnAboutUnknownRetentionChange(
            oldIntervalDays,
            newIntervalDays,
            oldRetentionDays,
            newRetentionDays,
        )

/**
 * Whether a combined automation change must warn even though the prospective deletion count could
 * not be determined (the sweep failed). Same predicate as [shouldWarnAboutRetentionChange] without
 * the count: automation stays on, deletion stays on, and something actually changed.
 */
internal fun shouldWarnAboutUnknownRetentionChange(
    oldIntervalDays: Int,
    newIntervalDays: Int,
    oldRetentionDays: Int,
    newRetentionDays: Int,
): Boolean =
    newIntervalDays > 0 &&
        newRetentionDays > 0 &&
        (newIntervalDays != oldIntervalDays || newRetentionDays != oldRetentionDays)

/**
 * Whether selecting a new backup location must first warn that the folder holds tracked backups the
 * current retention policy would delete. The change leaves automation on and deletion on, and the
 * prospective count is positive - or unknown, because the read-only sweep could not check, which is
 * the same fail-closed direction as the retention warning. A count of zero selects nothing.
 */
internal fun shouldWarnAboutLocationChange(
    intervalDays: Int,
    retentionDays: Int,
    prospectiveDeletionCount: Int?,
): Boolean =
    intervalDays > 0 &&
        retentionDays > 0 &&
        (prospectiveDeletionCount == null || prospectiveDeletionCount > 0)
