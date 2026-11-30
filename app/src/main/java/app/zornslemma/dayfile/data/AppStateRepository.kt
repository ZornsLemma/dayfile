package app.zornslemma.dayfile.data

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.appStateDataStore by preferencesDataStore(name = "app_state")

/**
 * Holds app-level UI state that must survive process death reliably (unlike SavedStateHandle). This
 * is intentionally separate from SettingsRepository, which is for user-configurable preferences.
 * The selected logical date, the manual protection override and the history filter are not user
 * settings; they are transient app state that we nevertheless want to persist durably (including
 * across swipe-away from overview).
 *
 * The background timestamp is deliberately NOT here. It is session signal, not durable user data,
 * and its lifetime is tied to the task rather than to the process: it lives in a SavedStateHandle
 * (see ResetViewModel) so that it is discarded exactly when the user removes the task from the
 * overview screen. Persisting it here - in a DataStore that outlives the task - is what made
 * "swiped away while foregrounded" and "swiped away while backgrounded" behave differently.
 */
class AppStateRepository(context: Context) {
    private val dataStore = context.applicationContext.appStateDataStore
    private val selectedDateKey = stringPreferencesKey("selected_logical_date")
    private val protectionOverrideKey = booleanPreferencesKey("protection_override")
    private val historyFilterCategoryKey = longPreferencesKey("history_filter_category")
    private val historyFilterIncludeDeletedKey =
        booleanPreferencesKey("history_filter_include_deleted")
    private val automationConfiguredAtKey = longPreferencesKey("automation_configured_at")
    private val backupFailureDismissedEventIdKey =
        longPreferencesKey("backup_failure_dismissed_event_id")
    private val backupStalledDismissedAnchorMillisKey =
        longPreferencesKey("backup_stalled_dismissed_anchor_millis")
    private val backupStalledDismissedAtKey = longPreferencesKey("backup_stalled_dismissed_at")
    private val backupGrantDismissedKey = booleanPreferencesKey("backup_grant_dismissed")

    // Manual protection override: null means "no manual override - use the date-based default"
    // (historical dates default to protected, the current date to unprotected). Like every other
    // piece of state here it lives in DataStore, so it is shared by all repository instances and
    // survives process death. It is dropped by every date movement (see setSelectedDate), so its
    // natural lifetime is the selection's lifetime, not that of an indefinite setting.
    val protectionOverride: Flow<Boolean?> =
        dataStore.data.map { prefs -> prefs[protectionOverrideKey] }

    val selectedDate: Flow<LocalDate?> =
        dataStore.data.map { prefs -> prefs[selectedDateKey]?.let { LocalDate.parse(it) } }

    val historyFilterCategory: Flow<Long?> =
        dataStore.data.map { prefs -> prefs[historyFilterCategoryKey]?.let { it.toLong() } }

    val historyFilterIncludeDeleted: Flow<Boolean> =
        dataStore.data.map { prefs -> prefs[historyFilterIncludeDeletedKey] ?: false }

    // Warning-banner state for automated backups. automationConfiguredAt is the stalled banner's
    // fallback anchor: rewritten on every automation config change, so the n+2 grace measures
    // from the current settings, not from the first-ever configuration.
    //
    // The dismissal records (BackupDismissalRecords) make "dismissed" survive process death
    // and say WHAT was dismissed, not just that something was: the failure record is the
    // dismissed row's id (a new failure re-shows the banner), the stalled record is the anchor
    // plus when it was dismissed (the banner comes back a day later while the silence
    // continues), the grant record is a plain flag cleared when a fresh check finds the
    // grant usable.
    val automationConfiguredAt: Flow<Long?> =
        dataStore.data.map { prefs -> prefs[automationConfiguredAtKey] }

    val backupFailureDismissedEventId: Flow<Long?> =
        dataStore.data.map { prefs -> prefs[backupFailureDismissedEventIdKey] }

    val backupStalledDismissedAnchorMillis: Flow<Long?> =
        dataStore.data.map { prefs -> prefs[backupStalledDismissedAnchorMillisKey] }

    val backupStalledDismissedAt: Flow<Long?> =
        dataStore.data.map { prefs -> prefs[backupStalledDismissedAtKey] }

    val backupGrantDismissed: Flow<Boolean> =
        dataStore.data.map { prefs -> prefs[backupGrantDismissedKey] ?: false }

    /**
     * Moves the selected date. This is the single funnel for every date movement - user navigation,
     * the date picker, the 10-minute background auto-reset (when the day actually changes),
     * first-install initialisation - and it always drops any manual protection override in the same
     * atomic write, so the new selection arrives with its default protection state (SPEC,
     * "Protection": moving to another date always resets to the default protection state for that
     * date). A future caller that needs to move the date while *keeping* the override must not
     * silently bypass this function: the pairing is deliberate and pinned by tests.
     */
    suspend fun setSelectedDate(date: LocalDate) {
        dataStore.edit { prefs ->
            prefs.remove(protectionOverrideKey)
            prefs[selectedDateKey] = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        }
    }

    suspend fun setProtectionOverride(isProtected: Boolean?) {
        dataStore.edit { prefs ->
            if (isProtected == null) {
                prefs.remove(protectionOverrideKey)
            } else {
                prefs[protectionOverrideKey] = isProtected
            }
        }
    }

    suspend fun setHistoryFilterCategory(categoryId: Long?) {
        dataStore.edit { prefs ->
            if (categoryId == null) {
                prefs.remove(historyFilterCategoryKey)
            } else {
                prefs[historyFilterCategoryKey] = categoryId
            }
        }
    }

    suspend fun setHistoryFilterIncludeDeleted(include: Boolean) {
        dataStore.edit { prefs -> prefs[historyFilterIncludeDeletedKey] = include }
    }

    suspend fun clearHistoryFilter() {
        dataStore.edit { prefs ->
            prefs.remove(historyFilterCategoryKey)
            prefs.remove(historyFilterIncludeDeletedKey)
        }
    }

    suspend fun setAutomationConfiguredAt(epochMillis: Long) {
        dataStore.edit { prefs -> prefs[automationConfiguredAtKey] = epochMillis }
    }

    /**
     * Applies an automation config change in one atomic write: the anchor moves to now and the
     * dismissal records are re-derived for the new episode by
     * [BackupDismissalRecords.forNewAutomationEpisode] - stalled records always clear, the grant
     * record clears only when [locationChanged], the failure record is always preserved (see there
     * for the per-record policy). Both halves belong together - a config change is a fresh start
     * for the stalled grace (and, on a re-selection, for the grant record), and a crash between two
     * separate edits could leave a dismissed banner suppressing a problem the user never actually
     * saw.
     */
    suspend fun applyAutomationConfigured(configuredAtEpochMillis: Long, locationChanged: Boolean) {
        var before = BackupDismissalRecords()
        var after = before
        dataStore.edit { prefs ->
            before = recordsFrom(prefs)
            after = before.forNewAutomationEpisode(locationChanged = locationChanged)
            prefs[automationConfiguredAtKey] = configuredAtEpochMillis
            writeRecords(prefs, after)
        }
        val grantOutcome =
            if (locationChanged) "grant dismissal record cleared" else "grant record preserved"
        Log.i(
            TAG,
            "Automation config change (anchor=$configuredAtEpochMillis, " +
                "locationChanged=$locationChanged): stalled dismissal record cleared, " +
                "$grantOutcome, failure record preserved: $before -> $after",
        )
    }

    /**
     * The single door for every dismissal-records write. The caller supplies a pure
     * BackupBannerLogic decision, and it is applied to the records read inside the atomic DataStore
     * edit: a mutation can therefore never compute against a stale in-memory snapshot, so a
     * concurrent write cannot clobber it and a fast write before the flows first load cannot
     * clobber the records with defaults. The whole record set is written in one edit, so a crash
     * part-way cannot half-dismiss.
     *
     * The before/after log line is the audit trail's "why" layer: the source names the event
     * (dismiss, location-verdict, manual-ack), and the "Automation config change" line above covers
     * config-change clears. Unchanged results are not written and not logged.
     */
    suspend fun updateDismissalRecords(
        source: String,
        transform: (BackupDismissalRecords) -> BackupDismissalRecords,
    ) {
        var before = BackupDismissalRecords()
        var after = before
        dataStore.edit { prefs ->
            before = recordsFrom(prefs)
            after = transform(before)
            if (after != before) {
                writeRecords(prefs, after)
            }
        }
        if (before != after) {
            Log.i(TAG, "Dismissal records ($source): $before -> $after")
        }
    }

    private fun recordsFrom(prefs: Preferences): BackupDismissalRecords =
        BackupDismissalRecords(
            failureEventId = prefs[backupFailureDismissedEventIdKey],
            stalledAnchorMillis = prefs[backupStalledDismissedAnchorMillisKey],
            stalledDismissedAtMillis = prefs[backupStalledDismissedAtKey],
            grantDismissed = prefs[backupGrantDismissedKey] ?: false,
        )

    private fun writeRecords(prefs: MutablePreferences, records: BackupDismissalRecords) {
        if (records.failureEventId == null) {
            prefs.remove(backupFailureDismissedEventIdKey)
        } else {
            prefs[backupFailureDismissedEventIdKey] = records.failureEventId
        }
        if (records.stalledAnchorMillis == null) {
            prefs.remove(backupStalledDismissedAnchorMillisKey)
        } else {
            prefs[backupStalledDismissedAnchorMillisKey] = records.stalledAnchorMillis
        }
        if (records.stalledDismissedAtMillis == null) {
            prefs.remove(backupStalledDismissedAtKey)
        } else {
            prefs[backupStalledDismissedAtKey] = records.stalledDismissedAtMillis
        }
        prefs[backupGrantDismissedKey] = records.grantDismissed
    }

    private companion object {
        // The banner audit trail's shared tag: `adb logcat -s BackupBanner:V` (plus the worker's
        // own tag) replays the whole story. See BACKUP_V2_NOTES.md, "Audit trail".
        private const val TAG = "BackupBanner"
    }
}

/**
 * The warning banner's persisted dismissal records. Failure and stalled record WHAT was dismissed
 * (the failed row's id / the stalled anchor) so the banner re-shows by comparison - including after
 * process death; stalled also records WHEN it was dismissed (written together with the anchor) for
 * its one-day reminder. Grant is a plain flag, because only being fixed ends that condition.
 */
data class BackupDismissalRecords(
    val failureEventId: Long? = null,
    val stalledAnchorMillis: Long? = null,
    val stalledDismissedAtMillis: Long? = null,
    val grantDismissed: Boolean = false,
) {

    /**
     * An automation config change is a new episode for the banner system as a whole: it also
     * rewrites the anchor, so the stalled grace restarts. Per-record policy (November 2026, after
     * device QA showed the blanket clear-everything version resurrecting a dismissed failure the
     * user had already seen and handled - for the likeliest failure cause, a broken location, the
     * config change *was* the fix):
     * * stalled records clear: redundant with the anchor comparison (a new anchor can never equal a
     *   dismissed one), kept so records do not carry stale episodes.
     * * the grant record clears only when [locationChanged] (a re-selection through the location
     *   tile): it retires a dismissal from the old episode, so a dead tree in the new episode shows
     *   fresh even if no usable verdict ever lands. An interval-only change preserves it: the
     *   location is exactly what it was, so nothing about it is news, and clearing it would
     *   resurrect a dismissed grant section the user had already seen and dismissed for this same
     *   location - the same defect shape the failure-record policy guards against. (Reachable since
     *   the frequency tile may be used while the location is unusable: adjusting or stopping
     *   automation must not require a working location.)
     * * the FAILURE record is deliberately preserved: it records which row the user has seen; the
     *   row is immutable history; and clearing it has exactly one observable effect - resurrecting
     *   a dismissed failure. It can never suppress news: log row ids are unique and monotonic, so a
     *   new failed attempt always carries a new id and re-shows the section (the re-arm contract "a
     *   new failed attempt is news again"). A still-showing failure is unaffected either way: its
     *   visibility does not read this record until it is dismissed.
     */
    fun forNewAutomationEpisode(locationChanged: Boolean): BackupDismissalRecords =
        copy(
            stalledAnchorMillis = null,
            stalledDismissedAtMillis = null,
            grantDismissed = if (locationChanged) false else grantDismissed,
        )
}
