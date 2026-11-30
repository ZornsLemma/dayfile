package app.zornslemma.dayfile.ui

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.zornslemma.dayfile.R
import app.zornslemma.dayfile.data.AppStateRepository
import app.zornslemma.dayfile.data.BackupDebugFlags
import app.zornslemma.dayfile.data.BackupDismissalRecords
import app.zornslemma.dayfile.data.BackupLogEventDao
import app.zornslemma.dayfile.data.BackupLogEventEntity
import app.zornslemma.dayfile.data.BackupRestoreHelper
import app.zornslemma.dayfile.data.BackupRestoreHelper.BackupTreeQuery
import app.zornslemma.dayfile.data.BackupWriteException
import app.zornslemma.dayfile.data.CategoryDao
import app.zornslemma.dayfile.data.CategoryEntity
import app.zornslemma.dayfile.data.EntryDao
import app.zornslemma.dayfile.data.EntryEntity
import app.zornslemma.dayfile.data.HistoryDao
import app.zornslemma.dayfile.data.MainDatabase
import app.zornslemma.dayfile.data.SettingsRepository
import app.zornslemma.dayfile.data.TrackedBackupFileDao
import app.zornslemma.dayfile.data.UserVisibleException
import app.zornslemma.dayfile.data.unclassifiedTechnicalDetail
import app.zornslemma.dayfile.ui.BackupBannerLogic.BackupBannerState
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// A persistent source of complexity and problems in the design and implementation here has been
// the trade-off between data durability, performance and code complexity. The current
// implementation deliberately takes an opinionated stance:
//
// - Edits made by the user on the home screen are *immediately* persisted to the entry table. (This
//   may involve insert, update or delete depending on what's happening, which is just a low level
//   orthogonal implementation detail.) There is no de-bouncing here. The Room database is local,
//   the writes are likely to be fast enough, and the data is valuable. If the user types "foo123",
//   we want "foo123" in the database no matter what, not "foo" because the app crashed, or because
//   the user backgrounded it and Android killed it after the "foo" was written and before a
//   debounced "foo123" was written. De-bounce plus SavedStateHandle would potentially guarantee the
//   same durability with improved performance, but without concrete evidence of performance
//   problems we prefer the simpler implementation. There is a window of a few milliseconds when
//   things may be lost before they hit the database, which is acceptable - a 400ms window for
//   debouncing is not.
//
// - In order to allow recovery of valuable data in the event of fumbles and other accidents where
//   the user typed something and then accidentally deletes it, we persist a history of all
//   edits with "maximal changes". This way if the user types "The phone number is <pause> 344222",
//   drops the phone, grabs it and accidentally loses the last three digits, the history *will*
//   contain the full 344222 version, not just "The phone number is" or "The phone number is 344".
//   History writes are de-bounced, partly to reduce writes to the database and also to avoid adding
//   a new history entry after every keystroke - by definition, history records multiple states, not
//   just the latest state. De-bouncing allows us to filter out intermediate states. We do *not*
//   attempt to accommodate the double Murphy situation here where the user fumbles the phone and
//   somehow the app crashes or Android kills it before the debounced history gets written to the
//   database. This would be possible, but the extra complexity is unlikely to be thoroughly tested
//   and adds the risk of subtle bugs that are more harmful than the low probability death of the
//   app with unpersisted history.

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class HomeViewModel(
    private val appStateRepository: AppStateRepository,
    private val settingsRepository: SettingsRepository,
    private val entryDao: EntryDao,
    private val categoryDao: CategoryDao,
    private val historyDao: HistoryDao,
    private val backupLogEventDao: BackupLogEventDao,
    // The registry the write path records every created backup document in (phase 4's
    // retention table). Same container as backupLogEventDao (SystemDatabase).
    private val trackedBackupFileDao: TrackedBackupFileDao,
    // The backup snapshot is taken through the database's own openHelper, so the MainDatabase
    // itself is needed rather than its DAOs. context must be the application context, for the
    // same reason as SettingsViewModel's: ViewModels outlive configuration changes, and the
    // backup's SAF operations need a Context that is not the (possibly destroyed) Activity.
    private val database: MainDatabase,
    private val context: Context,
    private val clock: () -> LocalDateTime = LocalDateTime::now,
) : ViewModel() {
    private val historyCaptureHelper = HistoryCaptureHelper(historyDao, viewModelScope)

    private data class UserEdit(val categoryId: Long, val date: LocalDate, val text: String)

    private val userEdits = Channel<UserEdit>(Channel.UNLIMITED)

    // "Backup now" (home overflow menu) + the warning banner's grant branch. The menu item is
    // enabled only while the stored backup location's SAF grant still exists; the grant can be
    // revoked externally without the stored preference changing, so validity is re-computed at
    // well-defined moments (ViewModel creation, when the menu opens, and the home destination's
    // ON_RESUME, which fires both on app-foreground returns and on back-navigation from a child
    // screen) rather than trusted. The banner consumes the same session-scoped result instead of
    // running its own binder check per emission.
    //
    // The "location usable" verdict: the stored location holds a persisted write grant AND
    // the tree's root document answers a query (BackupRestoreHelper.queryBackupTreeDocument).
    // The grant half alone is not the truth: a renamed/moved/deleted folder, an unmounted
    // volume or an expired cloud session keeps its grant listed while every write against
    // the tree fails, so the banner's grant section and the disabled menu item would both
    // stay silent while the location is dead. See docs/BACKUP_V2_NOTES.md, "Settings:
    // Automated backups section".
    //
    // The check is timestamped so the banner can tell a fresh verdict from a stale one: a config
    // change rewrites automation-configured-at, and a verdict older than that anchor predates
    // the current settings (the config flow necessarily held a usable location), so the banner
    // suppresses it until the next check rather than flashing a just-fixed problem when the
    // user returns from Settings.
    //
    // null means "not checked yet"; the menu item is simply disabled until the first check
    // lands, as before.
    data class LocationCheck(val checkedAtMillis: Long, val usable: Boolean)

    private val _backupLocationCheck = MutableStateFlow<LocationCheck?>(null)

    val backupAvailable: StateFlow<Boolean?> =
        _backupLocationCheck
            .map { it?.usable }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Declared before init deliberately: init's refresh launches a coroutine on
    // Dispatchers.IO that can execute while the constructor is still running, and a property
    // initialised after the init block would still be null when that coroutine first assigns it.

    // One-shot outcome of a "Backup now" run, consumed by the UI like SettingsViewModel's
    // fileOpState. ViewModel-owned rather than remember/rememberSaveable for the same reason
    // given there: the owner of the work must own its outcome, and saved flags would revive
    // state with no work behind it.
    private val _backupOpState = MutableStateFlow<FileOpState>(FileOpState.Idle)
    val backupOpState: StateFlow<FileOpState> = _backupOpState

    // The backup warning banner. BackupBannerLogic owns the decisions; this pipeline only feeds
    // it (settings, log rows, grant check, dismissal records, clock) and exposes the result.
    // Dismissal records are written only through AppStateRepository.updateDismissalRecords:
    // the pure BackupBannerLogic decision is applied inside the repository's atomic edit, so
    // every mutation sees the freshest records and no stale snapshot write can clobber one.
    private val dismissalRecords: StateFlow<BackupDismissalRecords> =
        combine(
                appStateRepository.backupFailureDismissedEventId,
                appStateRepository.backupStalledDismissedAnchorMillis,
                appStateRepository.backupStalledDismissedAt,
                appStateRepository.backupGrantDismissed,
            ) { failureEventId, stalledAnchor, stalledAt, grantDismissed ->
                BackupDismissalRecords(failureEventId, stalledAnchor, stalledAt, grantDismissed)
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, BackupDismissalRecords())

    // The clock as an input. The banner is re-evaluated when an input arrives; without a
    // ticker, the stalled grace elapsing (or a dismissed stalled banner's day coming due)
    // would only be noticed at the next interaction. One tick a minute is nothing, and
    // ticks that leave the evaluated state unchanged are dropped by the pipeline's
    // distinctUntilChanged.
    private val nowTicker: Flow<Long> = flow {
        while (true) {
            emit(nowMillis())
            delay(BANNER_TICK_MILLIS)
        }
    }

    private data class BannerFacts(
        val intervalDays: Int,
        val configuredAt: Long?,
        val newestEvent: BackupLogEventEntity?,
        val newestSuccessfulEvent: BackupLogEventEntity?,
        val records: BackupDismissalRecords,
        val locationCheck: LocationCheck?,
        val locationStored: Boolean,
        val nowMillis: Long,
    )

    // The evaluated banner together with the input that produced it. The audit trail logs the
    // pair on every genuine transition: the state is what the banner now shows, the input is
    // why. input is null only in the StateFlow's seed (before the first evaluation lands).
    private data class EvaluatedBanner(
        val input: BackupBannerLogic.Input?,
        val state: BackupBannerState,
    )

    private val evaluatedBannerFlow: StateFlow<EvaluatedBanner> =
        combine(
                settingsRepository.backupIntervalDays,
                appStateRepository.automationConfiguredAt,
                backupLogEventDao.observeNewestEvent(),
                backupLogEventDao.observeNewestSuccessfulEvent(),
                dismissalRecords,
            ) { intervalDays, configuredAt, newestEvent, newestSuccess, records ->
                BannerFacts(
                    intervalDays = intervalDays,
                    configuredAt = configuredAt,
                    newestEvent = newestEvent,
                    newestSuccessfulEvent = newestSuccess,
                    records = records,
                    locationCheck = null,
                    locationStored = false,
                    nowMillis = 0L,
                )
            }
            .combine(_backupLocationCheck) { facts, locationCheck ->
                facts.copy(locationCheck = locationCheck)
            }
            .combine(settingsRepository.backupLocationUri) { facts, stored ->
                facts.copy(locationStored = stored != null)
            }
            .combine(nowTicker) { facts, now -> facts.copy(nowMillis = now) }
            .map { facts ->
                val input =
                    BackupBannerLogic.Input(
                        automationConfigured = facts.intervalDays > 0 && facts.locationStored,
                        intervalDays = facts.intervalDays,
                        automationConfiguredAt = facts.configuredAt,
                        newestLogEvent = facts.newestEvent,
                        newestSuccessfulLogEvent = facts.newestSuccessfulEvent,
                        locationUsable = facts.locationCheck?.usable,
                        locationCheckedAtMillis = facts.locationCheck?.checkedAtMillis,
                        records = facts.records,
                        now = facts.nowMillis,
                        // QA builds compress a "day" to 15 minutes (BackupDebugFlags); the pure
                        // banner logic takes the scale as an input so its JVM tests stay on the
                        // production scale.
                        millisPerDay = BackupDebugFlags.millisPerDay,
                    )
                EvaluatedBanner(input, BackupBannerLogic.evaluate(input))
            }
            // A genuine transition is a change of the banner's state, not of its inputs:
            // input-only changes (the minute ticker's ticks, a fresh grant check with the
            // same verdict, a newer success row that only refreshes the context line) that
            // leave the state equal are dropped here, so neither the UI nor the audit trail
            // sees them. The state is what the banner displays, so it is the only meaningful
            // identity to dedupe on.
            .distinctUntilChanged { old, new -> old.state == new.state }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                EvaluatedBanner(input = null, state = BackupBannerState.Hidden),
            )

    val backupBannerState: StateFlow<BackupBannerState> =
        evaluatedBannerFlow
            .map { it.state }
            .stateIn(viewModelScope, SharingStarted.Eagerly, BackupBannerState.Hidden)

    init {
        viewModelScope.launch {
            try {
                for (edit in userEdits) {
                    saveEntry(edit)
                }
            } finally {
                // If saveEntry throws, the exception is still allowed to propagate: silently
                // discarding an edit would contradict the policy above. Closing the channel in
                // this finally also ensures that a later trySend() cannot report success when
                // there is no longer a writer to persist what the user typed. The same cleanup is
                // appropriate when this ViewModel is cleared and its scope is cancelled.
                userEdits.close()
            }
        }
        refreshBackupAvailability()
        // The audit trail's "what" layer: this collector sees only genuine transitions (the
        // pipeline's distinctUntilChanged drops input-only changes that leave the state equal,
        // including the minute ticker's no-op ticks), so each line is one real change of what
        // the banner shows, annotated with the input snapshot that produced it. The "why" layer
        // is the repository's per-write "Dismissal records (source)" lines. Both use the
        // "BackupBanner" tag: `adb logcat -s BackupBanner:V` replays any session.
        viewModelScope.launch {
            evaluatedBannerFlow.collect { (input, state) ->
                val why = input?.let { " <- ${BackupBannerLogic.inputToLogString(it)}" } ?: ""
                Log.i(BANNER_TAG, "Banner: ${BackupBannerLogic.stateToLogString(state)}$why")
            }
        }
    }

    private data class HomeDateState(
        val date: LocalDate,
        val isCurrent: Boolean,
        val isProtected: Boolean,
    )

    data class HomeUiState(
        val date: LocalDate,
        val categories: List<CategoryEntity>,
        val entries: List<EntryEntity>,
        val isCurrent: Boolean,
        val isProtected: Boolean,
    )

    private val dateStateFlow =
        combine(
            appStateRepository.selectedDate,
            settingsRepository.dayStartTime,
            appStateRepository.protectionOverride,
        ) { date, dayStartTime, protectionOverride ->
            val currentDate = HomeLogic.logicalDateFor(clock(), dayStartTime)
            val date =
                if (date == null) {
                    // This is the first run after the app's installation, so set the date to
                    // currentDate. We record the date properly, so that the date shown is recorded
                    // and behaves exactly as if the user navigated there, rather than maybe subtly
                    // floating around as null-with-special-casing until the user interacts with the
                    // app in a way that forces appStateRepository.setSelectedDate() to be called
                    // anyway. This is just an unlikely corner case after first install, but let's
                    // at least try to handle it cleanly. If this causes
                    // appStateRepository.selectedDate to re-emit on first run, we don't really care
                    // much - better just to get this done here without too much complex machinery.
                    appStateRepository.setSelectedDate(currentDate)
                    currentDate
                } else {
                    date
                }
            val isCurrent = (date == currentDate)
            val isProtected = protectionOverride ?: !isCurrent
            HomeDateState(date, isCurrent, isProtected)
        }

    // By combining categories with the other data in HomeUiState, we reduce the chances of an
    // obscure corner case glitch where our list of categories is inconsistent with our entries.
    val uiStateFlow =
        combine(dateStateFlow, categoryDao.observeAllCategories()) { state, categories ->
                state to categories
            }
            .flatMapLatest { (state, categories) ->
                entryDao.observeEntriesForDate(state.date).map { entries ->
                    HomeUiState(
                        date = state.date,
                        categories = categories,
                        entries = entries,
                        isCurrent = state.isCurrent,
                        isProtected = state.isProtected,
                    )
                }
            }
            // Caching the latest state avoids minor jank on the home screen when returning from a
            // child screen. Making it eager doesn't have significant cost and increases the chances
            // our first composition is correct if a child screen does change something relevant.
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun onUserTyped(categoryId: Long, date: LocalDate, text: String) {
        // ViewModel teardown can still deliver a final InputTransformation callback after the
        // ViewModel's scope has been cancelled. In particular, clearFocus() collapses a text
        // field's selection, which invokes this transformation without changing its text. The
        // consumer has already stopped by that point, so this is neither editable live state nor
        // something this cleared ViewModel can persist. Ignore it rather than reporting the
        // expected, closed-channel result as a persistence failure.
        if (!viewModelScope.isActive) {
            return
        }

        // We are not in a suspend context here (this ultimately gets called via an
        // InputTransformation on a TextField) so we can't be updating the database directly. We
        // also don't want to launch our own coroutine here as then each user input gets its own
        // independent coroutine and they could be executed in an arbitrary order. We push the input
        // onto a channel for processing in a single separate coroutine.
        //
        // We do not expect trySend() to fail - the channel has unlimited size and the writer closes
        // it if it unexpectedly stops. However, we'd much rather the app crash if something
        // unexpected is going on than have the user type but have their input silently discarded.
        // (We can't be more defensive than this, because we don't know why this is happening - we
        // really don't expect it to ever happen anyway.)
        check(userEdits.trySend(UserEdit(categoryId, date, text)).isSuccess) {
            "The HomeViewModel's edit channel closed while the ViewModel was still active."
        }
    }

    // Write an entry to the database, making sure that blank entries are represented by simply
    // being absent.
    private suspend fun saveEntry(edit: UserEdit) {
        val categoryId = edit.categoryId
        val date = edit.date
        val text = edit.text
        val existing = entryDao.getEntryForCategoryAndDate(categoryId, date)
        // Unfortunately, moving the cursor within the TextField triggers "updates" to the text
        // even though nothing has changed. Luckily we can filter this out here without any extra
        // real work, since we want to check the existing entry anyway. For the entry table this
        // would merely create additional redundant writes, but for the history table the mostly
        // duplicate entries would create additional records *and* their newer timestamps would
        // be used in history display, losing the effective real timestamp. (Pinned by
        // HomeScreenPinningTest.cursorMovementAloneDoesNotWriteHistoryOrEntries.)
        val existingText = existing?.text ?: ""
        if (text != existingText) {
            if (text.isBlank()) {
                if (existing != null) entryDao.delete(existing)
            } else {
                // Upsert wouldn't really buy us anything here because the primary key ID isn't the
                // natural identity (dateStr, categoryId). Having a surrogate primary key ID is
                // conventional enough that it doesn't feel worth changing how EntryEntity is
                // defined just to use an upsert here.
                if (existing == null) {
                    entryDao.insert(EntryEntity(categoryId = categoryId, date = date, text = text))
                } else {
                    entryDao.update(existing.copy(text = text))
                }
            }
            historyCaptureHelper.offerEntryText(date, categoryId, text)
        }
    }

    fun setSelectedDate(date: LocalDate) {
        // The override drop happens inside AppStateRepository.setSelectedDate; see there.
        viewModelScope.launch { appStateRepository.setSelectedDate(date) }
    }

    fun setProtection(isProtected: Boolean) {
        // The override is persisted state like every other key, so the write goes through the
        // repository; the toolbar icon updates via the resulting flow re-emission.
        viewModelScope.launch { appStateRepository.setProtectionOverride(isProtected) }
    }

    /**
     * Re-derives the "location usable" verdict at one of the well-defined moments (ViewModel
     * creation, menu open, ON_RESUME). The verdict is grant AND responsiveness
     * (BackupRestoreHelper); an inconclusive tree query - no answer within the budget - is
     * deliberately not a verdict: the previous check stands untouched, no records write happens,
     * and a slow provider cannot turn a good location into a banner nag.
     */
    fun refreshBackupAvailability() {
        viewModelScope.launch(Dispatchers.IO) {
            val stored = settingsRepository.backupLocationUri.first()
            val resolver = context.applicationContext.contentResolver
            val persistedGrants = BackupRestoreHelper.persistedBackupGrants(resolver)
            val grantListed = BackupRestoreHelper.isBackupGrantValid(stored, persistedGrants)
            val answer =
                if (!grantListed) {
                    null
                } else {
                    BackupRestoreHelper.queryBackupTreeDocument(
                        resolver,
                        Uri.parse(stored ?: return@launch),
                    )
                }
            // The verdict's "why" layer, under the banner audit trail's shared tag: which
            // half failed, and what the system's persisted-grant list held at that moment
            // (docs/BACKUP_V2_NOTES.md, "Audit trail"). Logged before the verdict acts, so
            // an inconclusive probe that changes nothing is still explained.
            Log.i(
                BANNER_TAG,
                "Location check: grantListed=$grantListed probe=${answer.rendered()} " +
                    "persisted=" +
                    persistedGrants.joinToString(prefix = "[", postfix = "]") { grant ->
                        grant.uri + if (grant.canWrite) " (w)" else " (r)"
                    },
            )
            val usable =
                when (answer) {
                    // No grant listed: conclusive without a probe.
                    null -> false
                    is BackupTreeQuery.Answered -> true
                    is BackupTreeQuery.Failed -> false
                    is BackupTreeQuery.Inconclusive -> return@launch
                }
            _backupLocationCheck.value =
                LocationCheck(checkedAtMillis = System.currentTimeMillis(), usable = usable)
            // A fresh "usable" verdict clears an old dismissal of the grant section, so a
            // later re-revocation (or a later dead tree) shows the banner again. An unusable
            // verdict changes nothing. The decision is applied inside the repository's atomic
            // edit, so this can race a concurrent dismissal without either write clobbering
            // the other.
            appStateRepository.updateDismissalRecords("location-verdict") {
                BackupBannerLogic.onLocationVerdict(it, usable)
            }
        }
    }

    fun backupNow() {
        viewModelScope.launch(Dispatchers.IO) {
            val stored = settingsRepository.backupLocationUri.first() ?: return@launch
            try {
                BackupRestoreHelper.backupToDirectory(
                    context.applicationContext,
                    database,
                    Uri.parse(stored),
                    trackedBackupFileDao,
                    // One clock observation governs everything time-related in the call: the
                    // write path derives both the per-day filename and the tracked-file record
                    // from it.
                    nowMillis(),
                )
                // A manual backup writes no log row, but a successful one means the failure
                // the banner was complaining about has been dealt with by hand - dismiss it.
                // We point the dismissal at the newest row (the failure the user just saw);
                // a NEW failed attempt later re-shows the banner. The stalled and grant
                // records are deliberately untouched: a manual backup neither moves the
                // stalled anchor nor proves the grant works for scheduled runs.
                val newestId = backupLogEventDao.observeNewestEvent().first()?.id
                appStateRepository.updateDismissalRecords("manual-ack") {
                    BackupBannerLogic.onManualBackupSucceeded(it, newestId)
                }
                _backupOpState.value = FileOpState.Success(R.string.backup_success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: UserVisibleException) {
                _backupOpState.value =
                    FileOpState.Error(R.string.menu_backup_now, e.resId, e.args, e.technicalDetail)
            } catch (e: BackupWriteException) {
                Log.e(TAG, "Manual backup to the configured location failed", e)
                // The write path wraps post-create failures so the log row can carry the real
                // document name and cleanup outcome; "Backup now" has no log row, so unwrap and
                // preserve the cause's dialog classification, appending the cleanup-failed fact
                // when the partially written document could not be deleted.
                val cause = e.cause
                val cleanupDetail =
                    if (e.cleanupSucceeded) null
                    else "deleteDocument of the partially written document failed"
                if (cause is UserVisibleException) {
                    _backupOpState.value =
                        FileOpState.Error(
                            R.string.menu_backup_now,
                            cause.resId,
                            cause.args,
                            appendTechnicalDetail(cause.technicalDetail, cleanupDetail),
                        )
                } else {
                    _backupOpState.value =
                        FileOpState.Error(
                            R.string.menu_backup_now,
                            R.string.message_an_error_occurred_backing_up,
                            technicalDetail =
                                appendTechnicalDetail(
                                    cause.unclassifiedTechnicalDetail(),
                                    cleanupDetail,
                                ),
                        )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Manual backup to the configured location failed", e)
                _backupOpState.value =
                    FileOpState.Error(
                        R.string.menu_backup_now,
                        R.string.message_an_error_occurred_backing_up,
                        technicalDetail = e.unclassifiedTechnicalDetail(),
                    )
            }
        }
    }

    // Appends an optional secondary fact to a technical detail, as "; <detail>". The detail is
    // the specific fact beneath the coarse localized sentence: usually an exception's verbatim
    // text or an English breadcrumb ("... returned null"), but it may be localized when the code
    // knows a fact the user can act on (see UserVisibleException's KDoc and
    // docs/BACKUP_V2_NOTES.md, "Error text and i18n"). The localized status sentence travels
    // separately by resource ID.
    // Nulls keep the original detail (or stay null) unchanged - the dialogs treat null as "no
    // detail shown".
    private fun appendTechnicalDetail(detail: String?, extra: String?): String? =
        when {
            extra == null -> detail
            detail.isNullOrBlank() -> extra
            else -> "$detail; $extra"
        }

    fun consumeBackupOpState() {
        _backupOpState.value = FileOpState.Idle
    }

    /** Dismisses the banner: BackupBannerLogic records exactly what was showing, in one write. */
    fun dismissBackupBanner() {
        viewModelScope.launch {
            val shown =
                (backupBannerState.value as? BackupBannerState.Banner)?.sections ?: return@launch
            appStateRepository.updateDismissalRecords("dismiss") {
                BackupBannerLogic.onDismissed(it, shown, nowMillis())
            }
        }
    }

    private fun nowMillis(): Long =
        clock().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private companion object {
        private const val TAG = "HomeViewModel"

        // The banner audit trail's shared tag: every banner-related line (transitions here, the
        // repository's per-write lines, the worker's reconcile decision) uses it, so one
        // logcat filter replays the whole story. See BACKUP_V2_NOTES.md, "Audit trail".
        private const val BANNER_TAG = "BackupBanner"

        // Renders the tree-query outcome for the location-check line: which half of the
        // verdict answered, failed, or declined to answer.
        private fun BackupTreeQuery?.rendered(): String =
            when (this) {
                null -> "not-run"
                is BackupTreeQuery.Answered -> "answered"
                is BackupTreeQuery.Failed -> "failed"
                is BackupTreeQuery.Inconclusive -> "inconclusive"
            }

        // Banner pipeline tick (one minute) - see nowTicker.
        private const val BANNER_TICK_MILLIS = 60_000L
    }
}

class HomeViewModelFactory(
    private val appStateRepository: AppStateRepository,
    private val settingsRepository: SettingsRepository,
    private val entryDao: app.zornslemma.dayfile.data.EntryDao,
    private val categoryDao: app.zornslemma.dayfile.data.CategoryDao,
    private val historyDao: app.zornslemma.dayfile.data.HistoryDao,
    private val backupLogEventDao: BackupLogEventDao,
    private val trackedBackupFileDao: TrackedBackupFileDao,
    private val database: MainDatabase,
    private val context: Context,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(HomeViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return HomeViewModel(
                appStateRepository = appStateRepository,
                settingsRepository = settingsRepository,
                entryDao = entryDao,
                categoryDao = categoryDao,
                historyDao = historyDao,
                backupLogEventDao = backupLogEventDao,
                trackedBackupFileDao = trackedBackupFileDao,
                database = database,
                context = context,
            )
                as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
