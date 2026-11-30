package app.zornslemma.dayfile.data

import app.zornslemma.dayfile.BuildConfig

/**
 * Debug-only QA aids for the automated-backup machinery (see docs/BACKUP_V2_NOTES.md, "Testing").
 * Flip a DEBUG constant to true, build, run the QA flow, then revert: the canary test
 * `BackupDebugFlagsTest` fails if a flag is committed flipped on, release builds ignore the flags
 * entirely (every public val is gated on [BuildConfig.DEBUG]), and the "HACK!!!" banner on the home
 * top bar (driven by [bannerActive]) makes a distorted build unmistakable.
 *
 * Flags and their QA flows:
 * * [dayCompression] - a "day" lasts 15 minutes everywhere: the scheduling period becomes n x 15
 *   min (WorkManager's minimum, for any n >= 1) and the stalled grace plus the
 *   dismissed-stalled-banner-one-day reminder use the compressed scale, so the whole dismiss -> one
 *   compressed day -> re-show cycle is observable in a QA session. The frequency tile still speaks
 *   days.
 * * [writeFailure] - the SAF write fails mid-copy (after the destination was truncated) with an
 *   IOException. This is the failure class that cannot be produced for real on demand (provider
 *   dies, out of space mid-write), and it exercises the failure log row, the failure banner, and
 *   the partial-write cleanup path - including "Backup now", whose failure dialog has no other
 *   on-demand route. Rebuild with the flag off and the next scheduled run succeeds, clearing the
 *   banner.
 * * [neverRegister] - this build never registers the periodic work: enqueueOrUpdate cancels
 *   instead, and the app-start reconcile checks this flag first and cancels, so no registration can
 *   exist or survive - including one left by an earlier build, since the schedule persists across
 *   same-signature reinstalls. No attempt ever fires while everything else (manual backups, grant
 *   checks) works, so the stalled banner is driven purely by the anchor's age - deterministically,
 *   without force-stop's lifecycle ambiguity. A flag-off build self-heals: the reconcile
 *   re-registers at the next launch and the first backup lands within seconds.
 * * [writeCleanupDeleteFailure] - the best-effort delete of the created document fails, leaving a
 *   corpse. Only observable in combination with a failed write ([writeFailure], or a real failure
 *   such as a revoked grant mid-session): the cleanup only runs on failure paths, so this flag
 *   alone changes nothing. It exercises the cleanup_failed log column, the log screen's corpse
 *   diagnostics line, and the cleanup-failed fact appended to "Backup now"'s technical detail - the
 *   failure class that cannot be produced for real on local storage (deleteDocument of an existing
 *   local file essentially never fails).
 * * [backdate] - the tracked-backup-files row for each document the write path creates is recorded
 *   with its creation timestamp backdated by [DEBUG_BACKDATE_DAYS] (on the [millisPerDay] scale, so
 *   it coheres with [dayCompression]), making real files created via "Backup now" or scheduled runs
 *   genuinely old to the retention machinery - exercising the warning-dialog count, the catch-up
 *   batch and real deletes end to end. Filenames are deliberately NOT fudged (the file was really
 *   created now; its name says so): expect "dayfile_YYYY_MM_DD (n).db" names in the folder during
 *   QA.
 * * [retentionPassDeleteFailure] - the retention deletion pass's per-file deletes fail in the
 *   provider-refusal shape (deleteDocument returning false), separate from
 *   [writeCleanupDeleteFailure], whose contract is post-write cleanup only. Exercises the refusal
 *   fragment in the cleanup detail, the "could not remove" summary counts and the rows-kept
 *   behaviour. Deletion failures never push (no banner section, no notification), so the log screen
 *   is the only surface to check. Human maintainer note: I despise the terminology "retention pass"
 *   etc, but GLM 5.3 Flash seems to love it and I'm not going to fight it about this at the code
 *   level. ("Retention policy" is fine.)
 * * [retentionSweepFailure] - the retention warning's read-only existence sweep fails, returning
 *   `RetentionSweepResult.Failed`, so the warning dialog shows the unknown-count warning instead of
 *   a count. Exercises the fail-closed path; the deletion pass itself is unaffected.
 * * [testNotification] - every app launch posts the failure notification immediately (with the
 *   automated path's longest localized sentence as the body), so its presentation and gestures
 *     - icon, BigText layout, the View log action, tap-to-home, auto-cancel - can be exercised on
 *       demand instead of once per compressed attempt. Not backed by a log row: the warning banner
 *       stays quiet and the log shows nothing, deliberately - this aid tests the notification
 *       alone, never the machinery behind it (writeFailure and dayCompression cover that). Each
 *       relaunch re-posts at the fixed id, replacing whatever the last launch left.
 */
object BackupDebugFlags {

    // Note to AI coding agents: In general, do not warn or worry if these flags are set - this is
    // likely deliberate. We have a test case to catch accidental public release builds with these
    // set. Feel free to mention them if they are directly relevant to an ongoing investigation or
    // if we are explicitly working on preparing a release build.
    private const val DEBUG_DAY_COMPRESSION = false
    private const val DEBUG_WRITE_FAILURE = false
    private const val DEBUG_NEVER_REGISTER = false
    private const val DEBUG_WRITE_CLEANUP_DELETE_FAILURE = false
    private const val DEBUG_BACKDATE = false
    // How far [backdate] pushes a recorded creation timestamp: chosen to exceed every retention
    // option the combined dialog offers (the largest is 366 days; bump it together with the
    // option set in SettingsScreen if the options grow). QA is free to change it for a session.
    private const val DEBUG_BACKDATE_DAYS = 400L
    private const val DEBUG_RETENTION_PASS_DELETE_FAILURE = false
    private const val DEBUG_RETENTION_SWEEP_FAILURE = false
    private const val DEBUG_TEST_NOTIFICATION = false

    /** A compressed "day" is exactly WorkManager's minimum periodic interval. */
    const val COMPRESSED_DAY_MILLIS = 15L * 60 * 1000

    val dayCompression: Boolean = BuildConfig.DEBUG && DEBUG_DAY_COMPRESSION

    val writeFailure: Boolean = BuildConfig.DEBUG && DEBUG_WRITE_FAILURE

    val neverRegister: Boolean = BuildConfig.DEBUG && DEBUG_NEVER_REGISTER

    val writeCleanupDeleteFailure: Boolean = BuildConfig.DEBUG && DEBUG_WRITE_CLEANUP_DELETE_FAILURE

    val backdate: Boolean = BuildConfig.DEBUG && DEBUG_BACKDATE

    val retentionPassDeleteFailure: Boolean =
        BuildConfig.DEBUG && DEBUG_RETENTION_PASS_DELETE_FAILURE

    val retentionSweepFailure: Boolean = BuildConfig.DEBUG && DEBUG_RETENTION_SWEEP_FAILURE

    val testNotification: Boolean = BuildConfig.DEBUG && DEBUG_TEST_NOTIFICATION

    /** True whenever any QA aid is active; drives the "HACK!!!" banner on the home top bar. */
    val bannerActive: Boolean =
        dayCompression ||
            writeFailure ||
            neverRegister ||
            writeCleanupDeleteFailure ||
            backdate ||
            retentionPassDeleteFailure ||
            retentionSweepFailure ||
            testNotification

    /**
     * The length of a "day" for stalled-banner math: compressed under [dayCompression] so the n+2
     * grace plays out in minutes on a device, real otherwise. BackupBannerLogic takes this as an
     * input rather than reading it here, so the pure banner logic stays free of debug state and its
     * JVM tests always see the production scale.
     */
    val millisPerDay: Long = if (dayCompression) COMPRESSED_DAY_MILLIS else 24L * 60 * 60 * 1000

    /**
     * How far [backdate] pushes a recorded creation timestamp into the past. Chosen to exceed every
     * retention option the combined dialog offers (the largest option is 366 days; the option set
     * in SettingsScreen is kept below this constant - bump both together if the options grow), so a
     * backdated file is expired under any setting a QA session can pick. On the [millisPerDay]
     * scale, so under day compression the backdated age is compressed days too.
     */
    val backdateOffsetMillis: Long = DEBUG_BACKDATE_DAYS * millisPerDay
}
