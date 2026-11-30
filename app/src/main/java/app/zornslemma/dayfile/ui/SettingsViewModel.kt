package app.zornslemma.dayfile.ui

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.zornslemma.dayfile.R
import app.zornslemma.dayfile.data.AppStateRepository
import app.zornslemma.dayfile.data.AutomatedBackupWorker
import app.zornslemma.dayfile.data.BackupDebugFlags
import app.zornslemma.dayfile.data.BackupNotifications
import app.zornslemma.dayfile.data.BackupRestoreHelper
import app.zornslemma.dayfile.data.BackupRestoreHelper.BackupTreeQuery
import app.zornslemma.dayfile.data.CategoryEntity
import app.zornslemma.dayfile.data.CsvExportHelper
import app.zornslemma.dayfile.data.EntryEntity
import app.zornslemma.dayfile.data.HistoryDao
import app.zornslemma.dayfile.data.MainDatabase
import app.zornslemma.dayfile.data.RestoreClosedDatabaseException
import app.zornslemma.dayfile.data.RetentionSweepResult
import app.zornslemma.dayfile.data.SettingsRepository
import app.zornslemma.dayfile.data.TrackedBackupFileDao
import app.zornslemma.dayfile.data.UserVisibleException
import app.zornslemma.dayfile.data.prospectiveRetentionDeletionCount
import app.zornslemma.dayfile.data.shouldWarnAboutLocationChange
import app.zornslemma.dayfile.data.shouldWarnAboutRetentionChange
import app.zornslemma.dayfile.data.shouldWarnAboutUnknownRetentionChange
import app.zornslemma.dayfile.data.unclassifiedTechnicalDetail
import java.io.IOException
import java.time.LocalTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface RestoreState {
    object Idle : RestoreState

    object InProgress : RestoreState

    /**
     * The process must restart before the app is usable again.
     *
     * [restoredDataApplied] distinguishes the two reasons we end up here, because the user's data
     * is in a different state in each and the dialog must not lie about it:
     * - `true`: the replacement succeeded and the restart exists only so Room opens the new file
     *   cleanly.
     * - `false`: the replacement FAILED, but only after `db.close()` had already run. The old live
     *   database is intact so no data is lost, but this process now holds a closed Room graph, so
     *   continuing would crash on the next database-backed screen. See
     *   [app.zornslemma.dayfile.data.RestoreClosedDatabaseException].
     */
    data class RestartRequired(val restoredDataApplied: Boolean) : RestoreState

    data class Error(
        val messageResId: Int,
        val formatArgs: List<Any> = emptyList(),
        // The specific fact beneath the localized status sentence: usually an exception's
        // verbatim text or a short factual fragment, but it may be localized when the code
        // knows a fact the user can act on. Shown beneath the sentence in the error dialog.
        // There is no log row on this path, so the dialog is the detail's only home - forcing
        // the user into logcat is not acceptable (October 2026; see docs/BACKUP_V2_NOTES.md).
        val technicalDetail: String? = null,
    ) : RestoreState
}

/**
 * The state of the configured backup location, for the Settings tile. [BackupLocationState.None]
 * means no location has been chosen. [BackupLocationState.Unavailable] means a location is stored
 * but not usable - its SAF grant no longer exists (revoked access, cleared app data, unmounted
 * volume) or the tree's root document no longer answers a query (renamed/moved/ deleted folder,
 * expired cloud session): the stored URI is never auto-cleared, and re-selecting the location is
 * the fix. See docs/BACKUP_V2_NOTES.md, "Settings: Automated backups section".
 */
sealed interface BackupLocationState {
    object None : BackupLocationState

    data class Available(val displayName: String) : BackupLocationState

    data class Unavailable(val displayName: String) : BackupLocationState
}

/**
 * Dispatcher convention in this class: plain viewModelScope.launch is correct for suspend APIs
 * (Room suspend DAO functions and DataStore suspend calls dispatch to their own executors
 * internally, so Dispatchers.IO would be redundant), while Dispatchers.IO is used only where the
 * body performs blocking, non-suspending I/O (contentResolver streams, SQLite execSQL, file copies)
 * that would otherwise run on the main dispatcher.
 */
class SettingsViewModel(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val appStateRepository: AppStateRepository,
    private val database: MainDatabase,
    private val historyDao: HistoryDao,
    private val trackedBackupFiles: TrackedBackupFileDao,
) : ViewModel() {
    // Expose as StateFlow so the UI can use collectAsStateWithLifecycle() without supplying
    // an initial value, consistent with the other ViewModels in this project.
    val dayStartTime: StateFlow<LocalTime> =
        settingsRepository.dayStartTime.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SettingsRepository.DEFAULT_DAY_START,
        )

    val csvBomEnabled: StateFlow<Boolean> =
        settingsRepository.csvBomEnabled.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SettingsRepository.DEFAULT_CSV_BOM,
        )

    val historyRetentionDays: StateFlow<Int> =
        settingsRepository.historyRetentionDays.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SettingsRepository.DEFAULT_HISTORY_RETENTION_DAYS,
        )

    val backupIntervalDays: StateFlow<Int> =
        settingsRepository.backupIntervalDays.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SettingsRepository.DEFAULT_BACKUP_INTERVAL_DAYS,
        )

    val backupRetentionDays: StateFlow<Int> =
        settingsRepository.backupRetentionDays.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SettingsRepository.DEFAULT_BACKUP_RETENTION_DAYS,
        )

    // Notification *availability*: the app-level notifications toggle in system settings.
    // Separate from the permission, detectable via areNotificationsEnabled(), and shown only
    // as supporting-text hint when false. Re-evaluated on resume with the permission state.
    private val _backupNotificationsAvailable = MutableStateFlow(true)
    val backupNotificationsAvailable: StateFlow<Boolean> = _backupNotificationsAvailable

    private val notificationPermission = MutableStateFlow(notificationPermissionGranted(context))

    // The failure-notification switch's displayed state: the setting AND, on API 33+, the
    // runtime permission (on API <= 32 the permission is unknown to the platform and always
    // granted, so this reduces to the setting). See docs/BACKUP_V2_NOTES.md,
    // "Notifications (phase 3)". Nothing but the setting and the permission may move this;
    // channel toggles, DND and OEM hiding are the system's business.
    val backupFailureNotificationsDisplayed: StateFlow<Boolean> =
        settingsRepository.backupFailureNotificationsEnabled
            .combine(notificationPermission) { setting, granted -> setting && granted }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = false,
            )

    // Tracks whether the history database has any rows, so the "Clear all history"
    // Settings item can be disabled when there is nothing to clear.
    private val _historyEmpty = MutableStateFlow(true)
    val historyEmpty: StateFlow<Boolean> = _historyEmpty

    // One-shot outcomes of async work owned by this ViewModel, exposed as state and explicitly
    // consumed by the UI. They deliberately live here rather than in remember/rememberSaveable
    // composable state: plain remember would not even survive rotation, and rememberSaveable
    // would be actively wrong — on process death the work dies with the process, but a saved
    // "in progress" flag would revive into a non-dismissable dialog with no work behind it,
    // and a saved "restart required" would claim a restore that possibly never completed.
    // ViewModel state dies with the process, so the fresh composition correctly starts from
    // Idle and the user can simply retry. The owner of the work must own its outcome.
    private val _restoreState = MutableStateFlow<RestoreState>(RestoreState.Idle)
    val restoreState: StateFlow<RestoreState> = _restoreState

    private val _fileOpState = MutableStateFlow<FileOpState>(FileOpState.Idle)
    val fileOpState: StateFlow<FileOpState> = _fileOpState

    private val _backupLocation = MutableStateFlow<BackupLocationState>(BackupLocationState.None)
    val backupLocation: StateFlow<BackupLocationState> = _backupLocation

    /**
     * A freshly selected backup location whose folder holds tracked backups the current retention
     * policy would delete, held until the user acknowledges the warning. The new location is
     * deliberately NOT stored yet: the worker reads the stored location at execution time, so while
     * this is pending the old location stays in force and the next scheduled run cannot delete the
     * new folder's files behind the dialog.
     */
    data class PendingBackupLocationChange(val treeUri: String, val prospectiveDeletionCount: Int?)

    private val _pendingBackupLocationChange = MutableStateFlow<PendingBackupLocationChange?>(null)
    val pendingBackupLocationChange: StateFlow<PendingBackupLocationChange?> =
        _pendingBackupLocationChange

    init {
        viewModelScope.launch { _historyEmpty.value = historyDao.getHistoryCount() == 0 }
        refreshBackupLocation()
        refreshNotificationState()
    }

    fun updateDayStartTime(time: LocalTime) {
        viewModelScope.launch { settingsRepository.setDayStartTime(time) }
    }

    fun setCsvBomEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setCsvBomEnabled(enabled) }
    }

    fun updateHistoryRetentionDays(days: Int) {
        viewModelScope.launch { settingsRepository.setHistoryRetentionDays(days) }
    }

    /**
     * A change the combined automation dialog wants to commit, held back until the user confirms
     * the deletion warning. Carries the count the warning showed, or null when the sweep failed and
     * the count is unknown (the warning then uses the fail-closed message).
     */
    data class PendingBackupAutomationChange(
        val intervalDays: Int,
        val retentionDays: Int,
        val prospectiveDeletionCount: Int?,
    )

    /** What the combined automation dialog should do after its confirm decision is ready. */
    sealed interface BackupAutomationDecision {
        data object Committed : BackupAutomationDecision

        data object WarnRequested : BackupAutomationDecision
    }

    private val _pendingBackupConfiguration = MutableStateFlow<PendingBackupAutomationChange?>(null)
    val pendingBackupConfiguration: StateFlow<PendingBackupAutomationChange?> =
        _pendingBackupConfiguration

    // The retention warning's read-only existence sweep, started when the dialog opens (it
    // is independent of the values the user goes on to choose, so the latency hides behind
    // the interaction) and awaited at OK. Null means not started or not finished; OK starts
    // it if it is missing (process death can restore the dialog without the ViewModel state).
    // A failed sweep is Failed, not an empty list: the warning fails closed with an unknown
    // count rather than silently reporting zero.
    private var retentionSweepJob: Deferred<RetentionSweepResult>? = null

    /**
     * Applies a combined automation configuration (frequency and retention, phase 4's dialog): runs
     * the deletion warning's decision first - warning and holding the change when the rule fires
     * ([onBackupRetentionWarningConfirmed] commits it afterwards) - and otherwise commits
     * immediately. The work runs in [viewModelScope] so a dismissed dialog cannot cancel a commit
     * mid-flight; the caller awaits the returned Deferred to know when to close the dialog and keep
     * a busy state visible meanwhile.
     */
    fun onBackupAutomationConfirmed(
        newIntervalDays: Int,
        newRetentionDays: Int,
    ): Deferred<BackupAutomationDecision> =
        viewModelScope.async { decideBackupAutomation(newIntervalDays, newRetentionDays) }

    private suspend fun decideBackupAutomation(
        newIntervalDays: Int,
        newRetentionDays: Int,
    ): BackupAutomationDecision {
        val oldIntervalDays = settingsRepository.backupIntervalDays.first()
        val oldRetentionDays = settingsRepository.backupRetentionDays.first()
        val sweep = awaitRetentionSweep()
        val count: Int?
        val shouldWarn: Boolean
        when (sweep) {
            is RetentionSweepResult.Completed -> {
                val computed =
                    prospectiveRetentionDeletionCount(
                        sweep.files,
                        newRetentionDays,
                        nowMillis = System.currentTimeMillis(),
                        // The same day length the deletion pass and the stalled grace run on,
                        // so the warning counts exactly what the pass would delete (under the
                        // dayCompression QA aid the backdated rows look expired to both or
                        // neither).
                        millisPerDay = BackupDebugFlags.millisPerDay,
                    )
                count = computed
                shouldWarn =
                    shouldWarnAboutRetentionChange(
                        oldIntervalDays,
                        newIntervalDays,
                        oldRetentionDays,
                        newRetentionDays,
                        computed,
                    )
            }
            RetentionSweepResult.Failed -> {
                count = null
                shouldWarn =
                    shouldWarnAboutUnknownRetentionChange(
                        oldIntervalDays,
                        newIntervalDays,
                        oldRetentionDays,
                        newRetentionDays,
                    )
            }
        }
        Log.i(
            TAG,
            "Retention decision: oldInterval=$oldIntervalDays newInterval=$newIntervalDays " +
                "oldRetention=$oldRetentionDays newRetention=$newRetentionDays " +
                "sweep=${sweep::class.simpleName} count=$count shouldWarn=$shouldWarn " +
                "millisPerDay=${BackupDebugFlags.millisPerDay}",
        )
        return if (shouldWarn) {
            _pendingBackupConfiguration.value =
                PendingBackupAutomationChange(newIntervalDays, newRetentionDays, count)
            BackupAutomationDecision.WarnRequested
        } else {
            commitBackupConfiguration(newIntervalDays, newRetentionDays)
            BackupAutomationDecision.Committed
        }
    }

    /** Commits the change the deletion warning was shown for. */
    fun onBackupRetentionWarningConfirmed() {
        val pending = _pendingBackupConfiguration.value ?: return
        _pendingBackupConfiguration.value = null
        viewModelScope.launch {
            commitBackupConfiguration(pending.intervalDays, pending.retentionDays)
        }
    }

    /** Cancels the change the deletion warning was shown for: nothing is persisted. */
    fun onBackupRetentionWarningCancelled() {
        _pendingBackupConfiguration.value = null
    }

    /** Whether the sweep has already finished, so OK can skip the busy state. */
    fun isRetentionSweepComplete(): Boolean = retentionSweepJob?.isCompleted == true

    /**
     * Returns the sweep result, starting the sweep first if it is missing or cancelled. A restored
     * dialog can outlive the ViewModel that started the sweep (process death), so OK must be able
     * to create it rather than treat "no job" as "nothing to delete".
     */
    private suspend fun awaitRetentionSweep(): RetentionSweepResult {
        val job = retentionSweepJob
        if (job == null || job.isCancelled) {
            startRetentionSweep()
        }
        return retentionSweepJob?.await() ?: RetentionSweepResult.Failed
    }

    /**
     * Starts the warning sweep for a freshly opened dialog. Each open restarts it: the count must
     * be fresh (files may have appeared, vanished or aged past the cutoff since).
     */
    fun startRetentionSweep() {
        retentionSweepJob?.cancel()
        retentionSweepJob =
            viewModelScope.async(Dispatchers.IO) {
                val stored = settingsRepository.backupLocationUri.first()
                Log.i(
                    TAG,
                    "Retention sweep start: storedLocation=$stored " +
                        "dayCompression=${BackupDebugFlags.dayCompression} " +
                        "millisPerDay=${BackupDebugFlags.millisPerDay} " +
                        "backdate=${BackupDebugFlags.backdate} " +
                        "sweepFailure=${BackupDebugFlags.retentionSweepFailure}",
                )
                if (stored == null) {
                    RetentionSweepResult.Completed(emptyList())
                } else {
                    try {
                        if (BackupDebugFlags.retentionSweepFailure) {
                            Log.w(TAG, "Retention sweep: simulated failure flag is on")
                            RetentionSweepResult.Failed
                        } else {
                            val result =
                                RetentionSweepResult.Completed(
                                    BackupRestoreHelper.sweepTrackedFilesForRetentionWarning(
                                        context.applicationContext.contentResolver,
                                        Uri.parse(stored),
                                        trackedBackupFiles,
                                    )
                                )
                            Log.i(
                                TAG,
                                "Retention sweep finished: files=${result.files.size} " +
                                    "present=${result.files.count { it.exists }}",
                            )
                            result
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Fail closed: an unknown count must warn, not silently become zero.
                        Log.e(TAG, "Retention warning sweep failed", e)
                        RetentionSweepResult.Failed
                    }
                }
            }
    }

    /**
     * Commits a configuration change with diff/no-op semantics (docs/BACKUP_V2_NOTES.md, "The
     * combined settings tile and dialog"): a same-everything confirm is a silent no-op -
     * deliberately different from the old frequency dialog, whose same-value confirm refreshed the
     * anchor and re-derived the dismissal records; with nothing changed there is nothing to
     * re-derive, and a no-op must not restart the stalled grace. Retention changes touch neither
     * the anchor nor the records nor the schedule; the anchor and WorkManager machinery keys on
     * interval and location exactly as before (the dialog never changes the location).
     */
    private suspend fun commitBackupConfiguration(newIntervalDays: Int, newRetentionDays: Int) {
        val oldIntervalDays = settingsRepository.backupIntervalDays.first()
        val oldRetentionDays = settingsRepository.backupRetentionDays.first()
        if (newIntervalDays == oldIntervalDays && newRetentionDays == oldRetentionDays) {
            return
        }
        // One atomic edit: frequency and retention land together, so a crash cannot leave
        // the interval changed while the old retention governs its first deletion pass.
        settingsRepository.setBackupAutomationConfig(newIntervalDays, newRetentionDays)
        if (newIntervalDays != oldIntervalDays) {
            if (newIntervalDays > 0) {
                appStateRepository.applyAutomationConfigured(
                    configuredAtEpochMillis = System.currentTimeMillis(),
                    locationChanged = false,
                )
                AutomatedBackupWorker.enqueueOrUpdate(context.applicationContext, newIntervalDays)
            } else {
                AutomatedBackupWorker.cancel(context.applicationContext)
                // Switching automation off also clears any failure notification still
                // showing: the warning banner hides at n = 0 for the same reason - no frozen
                // report about a feature the user just switched off. (There is no clear-
                // location option in v1, so interval 0 is the only way automation ends.)
                BackupNotifications.cancel(context.applicationContext)
            }
        }
    }

    /**
     * Persists the failure-notification setting; the displayed state follows it (and the runtime
     * permission on API 33+) at the next re-evaluation.
     */
    fun setBackupFailureNotifications(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setBackupFailureNotificationsEnabled(enabled) }
    }

    /**
     * Handles the notification-permission request result. On grant, the setting turns on. On
     * refusal - which is indistinguishable from the platform silently auto-denying a request it
     * will never show a dialog for - nothing is persisted: the switch stays off, and [onRefused]
     * lets the screen offer the system settings page as the remaining path. Deliberately stateless:
     * the platform's internal denial tracking is unobservable, so no locally kept state can
     * reliably distinguish "the dialog was shown and refused" from "the dialog will never be
     * shown" - and no behaviour needs to (docs/BACKUP_V2_NOTES.md, "Notifications (phase 3)").
     */
    fun onNotificationPermissionRequestResult(granted: Boolean, onRefused: () -> Unit) {
        viewModelScope.launch {
            if (granted) {
                settingsRepository.setBackupFailureNotificationsEnabled(true)
            } else {
                onRefused()
            }
            refreshNotificationState()
        }
    }

    /**
     * The user chose "open settings" from the notification dialog: persist the setting FIRST, so
     * the ON_RESUME re-evaluation shows the switch on if they grant in system settings, and only
     * then invoke [onOpenSettings]. [onOpenSettings] must be a screen-side callback because
     * launching the system settings intent needs the Activity.
     */
    fun onEnableNotificationsViaSystemSettings(onOpenSettings: () -> Unit) {
        viewModelScope.launch {
            settingsRepository.setBackupFailureNotificationsEnabled(true)
            onOpenSettings()
        }
    }

    /**
     * Re-reads the two external facts the notification switch depends on: the runtime permission
     * (API 33+; granted at install on API <= 32, so this check is version-neutral) and the
     * app-level notifications toggle. Called when the ViewModel is created, on ON_RESUME (the
     * realistic external-change path is the user fiddling in system settings while backgrounded),
     * and after the in-app permission request returns.
     */
    fun refreshNotificationState() {
        notificationPermission.value = notificationPermissionGranted(context)
        _backupNotificationsAvailable.value =
            NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun refreshBackupLocation() {
        viewModelScope.launch(Dispatchers.IO) {
            // An inconclusive tree query (no answer within the budget) updates nothing: the
            // previously shown state stands until the next load answers.
            loadBackupLocationState()?.let { _backupLocation.value = it }
        }
    }

    /**
     * Handles a folder returned by the SAF picker. A location change is a two-step flow: this
     * method takes the new grant and sweeps the new tree, and if the folder holds tracked backups
     * the current retention policy would delete, the change is held in
     * [pendingBackupLocationChange] and the location is NOT stored until
     * [confirmBackupLocationChange]. Keeping the old location active while the warning is up means
     * a scheduled run cannot delete the new folder's files behind the dialog, so no grace period is
     * needed. [cancelBackupLocationChange] releases the new grant and keeps the old location.
     */
    fun onBackupLocationSelected(treeUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val appContext = context.applicationContext
            val resolver = appContext.contentResolver
            val newTreeUri = treeUri.toString()
            val old = settingsRepository.backupLocationUri.first()

            // Tidy grants left behind by an earlier selection that never committed (for
            // example process death while its warning dialog was open). The app only ever
            // persists the backup-tree grant, so anything that is not the current stored
            // location is stale.
            BackupRestoreHelper.releaseStaleBackupGrants(resolver, old)

            // Re-selecting the same folder is not a new exposure, so there is no warning, but
            // it is still a config change: preserve the pre-B' fresh anchor and grant-record
            // clear. Re-take the grant (idempotent) and refresh.
            if (old == newTreeUri) {
                takePersistableGrant(resolver, treeUri)
                if (settingsRepository.backupIntervalDays.first() > 0) {
                    appStateRepository.applyAutomationConfigured(
                        configuredAtEpochMillis = System.currentTimeMillis(),
                        locationChanged = true,
                    )
                }
                loadBackupLocationState()?.let { _backupLocation.value = it }
                return@launch
            }

            takePersistableGrant(resolver, treeUri)

            val intervalDays = settingsRepository.backupIntervalDays.first()
            val retentionDays = settingsRepository.backupRetentionDays.first()
            // Only a change that leaves automatic deletion possible can put files at risk;
            // otherwise skip the sweep (and the warning) entirely.
            val count: Int? =
                if (intervalDays > 0 && retentionDays > 0) {
                    try {
                        prospectiveRetentionDeletionCount(
                            BackupRestoreHelper.sweepTrackedFilesForRetentionWarning(
                                resolver,
                                treeUri,
                                trackedBackupFiles,
                            ),
                            retentionDays,
                            nowMillis = System.currentTimeMillis(),
                            millisPerDay = BackupDebugFlags.millisPerDay,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Fail closed: an unknown count warns rather than silently reporting
                        // zero, the same direction as the retention warning.
                        Log.e(TAG, "Backup location warning sweep failed", e)
                        null
                    }
                } else {
                    0
                }

            Log.i(
                TAG,
                "Backup location selected: old=$old new=$newTreeUri " +
                    "interval=$intervalDays retention=$retentionDays count=$count",
            )

            if (shouldWarnAboutLocationChange(intervalDays, retentionDays, count)) {
                _pendingBackupLocationChange.value = PendingBackupLocationChange(newTreeUri, count)
                return@launch
            }

            commitBackupLocationChange(newTreeUri)
        }
    }

    /**
     * Commits a location change whose warning the user acknowledged: releases the previous tree's
     * grant, stores the new location, and (when automation is configured) starts a new automation
     * episode. No schedule change is needed - the worker reads the location at execution time.
     */
    private suspend fun commitBackupLocationChange(treeUri: String) {
        val resolver = context.applicationContext.contentResolver
        val old = settingsRepository.backupLocationUri.first()
        if (old != null && old != treeUri) {
            // Release the replaced tree's grant so re-selection does not leak one of the
            // persistable grants an app may hold.
            try {
                resolver.releasePersistableUriPermission(
                    Uri.parse(old),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (e: SecurityException) {
                Log.e(TAG, "Releasing the previous persistable URI permission failed", e)
            }
        }
        settingsRepository.setBackupLocationUri(treeUri)
        _pendingBackupLocationChange.value = null
        // Selecting a location while automation is configured is a config change: a fresh
        // anchor and a new episode for the dismissal records, the same treatment an interval
        // change gets - but this one IS a location event, so the grant record clears (see
        // BackupDismissalRecords.forNewAutomationEpisode).
        if (settingsRepository.backupIntervalDays.first() > 0) {
            appStateRepository.applyAutomationConfigured(
                configuredAtEpochMillis = System.currentTimeMillis(),
                locationChanged = true,
            )
        }
        // Same inconclusive rule as refreshBackupLocation: a slow provider right after
        // selection leaves the previous state showing; the next load answers.
        loadBackupLocationState()?.let { _backupLocation.value = it }
    }

    /** Acknowledges the location warning and commits the held change. */
    fun confirmBackupLocationChange() {
        val pending = _pendingBackupLocationChange.value ?: return
        _pendingBackupLocationChange.value = null
        viewModelScope.launch(Dispatchers.IO) { commitBackupLocationChange(pending.treeUri) }
    }

    /**
     * Cancels the location warning: the new grant is released and the previous location stays in
     * force. The release is best-effort - if it fails, the next selection's stale-grant sweep
     * cleans it up.
     */
    fun cancelBackupLocationChange() {
        val pending = _pendingBackupLocationChange.value ?: return
        _pendingBackupLocationChange.value = null
        viewModelScope.launch(Dispatchers.IO) {
            val resolver = context.applicationContext.contentResolver
            try {
                resolver.releasePersistableUriPermission(
                    Uri.parse(pending.treeUri),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (e: SecurityException) {
                Log.e(TAG, "Releasing the new persistable URI permission failed", e)
            }
            loadBackupLocationState()?.let { _backupLocation.value = it }
        }
    }

    private fun takePersistableGrant(resolver: ContentResolver, treeUri: Uri) {
        try {
            resolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            // The picker is expected to grant persistable rights on its result; if taking the
            // grant nevertheless fails, the location is simply not usable yet and the refreshed
            // state below will say so.
            Log.e(TAG, "Taking persistable URI permission failed", e)
        }
    }

    /**
     * Loads the tile's location state, or null when the verdict is inconclusive - the tree gave no
     * answer within the query budget (BackupRestoreHelper.queryBackupTreeDocument) - in which case
     * the caller keeps the previously shown state rather than flip-flopping it over a slow
     * provider.
     */
    private suspend fun loadBackupLocationState(): BackupLocationState? {
        val stored = settingsRepository.backupLocationUri.first() ?: return BackupLocationState.None
        val resolver = context.applicationContext.contentResolver
        val storedTreeUri = Uri.parse(stored)
        val grantListed =
            BackupRestoreHelper.isBackupGrantValid(
                stored,
                BackupRestoreHelper.persistedBackupGrants(resolver),
            )
        // When the grant is listed, the responsiveness probe is this load's display-name
        // query too: one query answers both "is the location usable" and "what is the
        // folder called" (docs/BACKUP_V2_NOTES.md, "Settings: Automated backups section").
        val answer =
            if (grantListed) BackupRestoreHelper.queryBackupTreeDocument(resolver, storedTreeUri)
            else null
        if (answer is BackupTreeQuery.Inconclusive) return null
        val displayName =
            (answer as? BackupTreeQuery.Answered)?.displayName
                ?: backupLocationDisplayName(resolver, storedTreeUri)
        return if (grantListed && answer is BackupTreeQuery.Answered) {
            BackupLocationState.Available(displayName)
        } else {
            BackupLocationState.Unavailable(displayName)
        }
    }

    private fun backupLocationDisplayName(resolver: ContentResolver, treeUri: Uri): String {
        val queried =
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
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            } catch (e: Exception) {
                Log.e(TAG, "Querying the backup location's display name failed", e)
                null
            }
        // Fall back to the tree URI's document ID (e.g. "primary:Dayfile backups") when the
        // provider will not answer a name query: less tidy, but it identifies the folder.
        return queried ?: treeUri.lastPathSegment ?: ""
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            try {
                historyDao.clearAll()
                _historyEmpty.value = true
                _fileOpState.value = FileOpState.Success(R.string.history_cleared)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Clearing history failed", e)
                _fileOpState.value =
                    FileOpState.Error(
                        R.string.settings_clear_history_title,
                        R.string.message_an_unknown_error_occurred,
                        technicalDetail = e.unclassifiedTechnicalDetail(),
                    )
            }
        }
    }

    fun backup(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                BackupRestoreHelper.backup(context.applicationContext, database, uri)
                _fileOpState.value = FileOpState.Success(R.string.backup_success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: UserVisibleException) {
                _fileOpState.value =
                    FileOpState.Error(
                        R.string.settings_backup_title,
                        e.resId,
                        e.args,
                        e.technicalDetail,
                    )
            } catch (e: Exception) {
                Log.e(TAG, "Database backup failed", e)
                _fileOpState.value =
                    FileOpState.Error(
                        R.string.settings_backup_title,
                        R.string.message_an_error_occurred_backing_up,
                        technicalDetail = e.unclassifiedTechnicalDetail(),
                    )
            }
        }
    }

    fun restore(uri: Uri) {
        // Set synchronously, before the coroutine is launched, so the in-progress dialog
        // appears in the same frame as the user's confirmation. The restore performs blocking
        // I/O that does not respond to coroutine cancellation; without the dialog the user
        // could navigate out mid-restore and the restore would still complete with no UI
        // left to show the restart prompt.
        _restoreState.value = RestoreState.InProgress
        viewModelScope.launch(Dispatchers.IO) {
            try {
                BackupRestoreHelper.restore(context.applicationContext, database, uri)
                // Restore replaced the database file; signal the UI to restart the app
                // so Room reinitialises cleanly against the new data.
                _restoreState.value = RestoreState.RestartRequired(restoredDataApplied = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RestoreClosedDatabaseException) {
                // The replacement failed, but db.close() had already run: the old live database
                // is intact (no data loss) but this process is now holding a closed Room graph,
                // so the next database-backed screen would throw. Restarting is the only
                // recovery, and the dialog must say the restore did NOT succeed.
                Log.e(TAG, "Database restore failed after closing Room; restarting to recover", e)
                _restoreState.value = RestoreState.RestartRequired(restoredDataApplied = false)
            } catch (e: UserVisibleException) {
                _restoreState.value =
                    RestoreState.Error(e.resId, e.args, technicalDetail = e.technicalDetail)
            } catch (e: Exception) {
                Log.e(TAG, "Database restore failed", e)
                _restoreState.value =
                    RestoreState.Error(
                        R.string.message_an_error_occurred_restoring,
                        technicalDetail = e.unclassifiedTechnicalDetail(),
                    )
            }
        }
    }

    fun export(uri: Uri, includeDisabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val (categories, entries) =
                    selectExportData(
                        categories = database.categoryDao().getAllCategories(),
                        entries = database.entryDao().getAllEntries(),
                        includeDisabled = includeDisabled,
                    )
                val writeBom = csvBomEnabled.value
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    CsvExportHelper.export(out, categories, entries, writeBom)
                } ?: throw IOException("Unable to open export destination")
                _fileOpState.value = FileOpState.Success(R.string.export_success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: UserVisibleException) {
                _fileOpState.value =
                    FileOpState.Error(
                        R.string.export_title,
                        e.resId,
                        e.args,
                        technicalDetail = e.technicalDetail,
                    )
            } catch (e: Exception) {
                Log.e(TAG, "CSV export failed", e)
                _fileOpState.value =
                    FileOpState.Error(
                        R.string.export_title,
                        R.string.export_error,
                        technicalDetail = e.unclassifiedTechnicalDetail(),
                    )
            }
        }
    }

    fun consumeRestoreState() {
        _restoreState.value = RestoreState.Idle
    }

    fun consumeFileOpState() {
        _fileOpState.value = FileOpState.Idle
    }

    companion object {
        private const val TAG = "SettingsViewModel"
    }
}

private fun notificationPermissionGranted(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

class SettingsViewModelFactory(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val appStateRepository: AppStateRepository,
    private val database: MainDatabase,
    private val historyDao: HistoryDao,
    private val trackedBackupFiles: TrackedBackupFileDao,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return SettingsViewModel(
                context,
                settingsRepository,
                appStateRepository,
                database,
                historyDao,
                trackedBackupFiles,
            )
                as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}

/**
 * Selection policy deciding which data reaches [CsvExportHelper] during export: disabled categories
 * are excluded unless [includeDisabled] is set, blank entries are always dropped, and entries whose
 * category is not among the selected categories are dropped along with it (so a default export is a
 * convenience view of the selected data, not a partial dump with orphaned rows - the database
 * backup is the full copy).
 *
 * Declared as a top-level function rather than a ViewModel member so the policy can be unit-tested
 * directly on the JVM without constructing a ViewModel (which requires a Context). Filtering must
 * preserve input order - sorting is CsvExportHelper's downstream responsibility.
 */
internal fun selectExportData(
    categories: List<CategoryEntity>,
    entries: List<EntryEntity>,
    includeDisabled: Boolean,
): Pair<List<CategoryEntity>, List<EntryEntity>> {
    val selectedCategories = if (includeDisabled) categories else categories.filter { it.enabled }
    val selectedCategoryIds = selectedCategories.map { it.id }.toSet()
    return selectedCategories to
        entries.filter { it.text.isNotBlank() && it.categoryId in selectedCategoryIds }
}
