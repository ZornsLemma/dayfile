package app.zornslemma.dayfile.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.time.LocalTime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "settings")

open class SettingsRepository(context: Context) {
    private val dataStore = context.dataStore
    private val dayStartMinutesKey = intPreferencesKey("day_start_minutes")
    private val csvBomKey = booleanPreferencesKey("csv_export_bom")
    private val historyRetentionDaysKey = intPreferencesKey("history_retention_days")
    private val backupLocationUriKey = stringPreferencesKey("backup_location_uri")
    private val backupIntervalDaysKey = intPreferencesKey("backup_interval_days")
    private val backupRetentionDaysKey = intPreferencesKey("backup_retention_days")
    private val backupFailureNotificationsKey =
        booleanPreferencesKey("backup_failure_notifications_enabled")
    // This isn't really a "setting" but I think it's OK for it to live here.
    private val defaultCategoriesCreatedKey = booleanPreferencesKey("default_categories_created")

    open val dayStartTime: Flow<LocalTime> =
        dataStore.data.map { prefs ->
            val minutes = prefs[dayStartMinutesKey] ?: DEFAULT_DAY_START_MINUTES
            LocalTime.of(minutes / 60, minutes % 60)
        }

    val csvBomEnabled: Flow<Boolean> =
        dataStore.data.map { prefs -> prefs[csvBomKey] ?: DEFAULT_CSV_BOM }

    open val historyRetentionDays: Flow<Int> =
        dataStore.data.map { prefs ->
            prefs[historyRetentionDaysKey] ?: DEFAULT_HISTORY_RETENTION_DAYS
        }

    // The SAF directory tree chosen for "Backup now"/automated backups, stored as a string.
    // Only the stored preference lives here: whether the grant behind it still exists is
    // checked separately (BackupRestoreHelper.isBackupGrantValid) because it can be revoked
    // without this value changing.
    open val backupLocationUri: Flow<String?> =
        dataStore.data.map { prefs -> prefs[backupLocationUriKey] }

    // Automated-backup cadence in days; 0 means automation is off.
    open val backupIntervalDays: Flow<Int> =
        dataStore.data.map { prefs -> prefs[backupIntervalDaysKey] ?: DEFAULT_BACKUP_INTERVAL_DAYS }

    // Backup retention in days (phase 4): tracked backup files older than this are deleted at
    // the next deletion pass, which runs only after a successful automatic backup. 0 means
    // keep all backups - no automatic deletion. (The combined settings tile and dialog that
    // writes this arrives with the rest of the phase 4 settings work.)
    open val backupRetentionDays: Flow<Int> =
        dataStore.data.map { prefs ->
            prefs[backupRetentionDaysKey] ?: DEFAULT_BACKUP_RETENTION_DAYS
        }

    // Whether a failed automatic backup should also post a notification. The displayed switch
    // state is this setting AND the runtime permission on API 33+; the permission half is
    // checked where it is displayed, never here (docs/BACKUP_V2_NOTES.md, "Notifications").
    val backupFailureNotificationsEnabled: Flow<Boolean> =
        dataStore.data.map { prefs ->
            prefs[backupFailureNotificationsKey] ?: DEFAULT_BACKUP_FAILURE_NOTIFICATIONS
        }

    suspend fun setDayStartTime(time: LocalTime) {
        val minutes = time.hour * 60 + time.minute
        dataStore.edit { prefs -> prefs[dayStartMinutesKey] = minutes }
    }

    suspend fun setCsvBomEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[csvBomKey] = enabled }
    }

    suspend fun setHistoryRetentionDays(days: Int) {
        dataStore.edit { prefs -> prefs[historyRetentionDaysKey] = days }
    }

    suspend fun setBackupLocationUri(uri: String?) {
        dataStore.edit { prefs ->
            if (uri == null) {
                prefs.remove(backupLocationUriKey)
            } else {
                prefs[backupLocationUriKey] = uri
            }
        }
    }

    /**
     * Writes the combined automation configuration (phase 4's tile dialog) in ONE edit: the dialog
     * commits frequency and retention together, and a crash between two separate edits could
     * otherwise leave the interval changed with the old retention governing its first deletion
     * pass. Callers that need the anchor/dismissal-record machinery still handle it themselves -
     * this is the persistence half only.
     */
    suspend fun setBackupAutomationConfig(intervalDays: Int, retentionDays: Int) {
        dataStore.edit { prefs ->
            prefs[backupIntervalDaysKey] = intervalDays
            prefs[backupRetentionDaysKey] = retentionDays
        }
    }

    suspend fun setBackupFailureNotificationsEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[backupFailureNotificationsKey] = enabled }
    }

    suspend fun setDefaultCategoriesCreated() {
        dataStore.edit { prefs -> prefs[defaultCategoriesCreatedKey] = true }
    }

    suspend fun wereDefaultCategoriesCreated(): Boolean {
        return dataStore.data.first()[defaultCategoriesCreatedKey] ?: false
    }

    companion object {
        private const val DEFAULT_DAY_START_MINUTES = 4 * 60 // 04:00
        const val DEFAULT_CSV_BOM = false
        const val DEFAULT_HISTORY_RETENTION_DAYS = 7
        const val DEFAULT_BACKUP_INTERVAL_DAYS = 0
        const val DEFAULT_BACKUP_RETENTION_DAYS = 0
        const val DEFAULT_BACKUP_FAILURE_NOTIFICATIONS = false

        // Derived from DEFAULT_DAY_START_MINUTES so the two cannot drift. Exposed for callers
        // needing the shipped default as a LocalTime (e.g. StateFlow placeholder initial values);
        // tests deliberately do NOT use this, pinning their own literal 04:00 so they stay
        // meaningful if the production default ever changes.
        val DEFAULT_DAY_START: LocalTime =
            LocalTime.of(DEFAULT_DAY_START_MINUTES / 60, DEFAULT_DAY_START_MINUTES % 60)
    }
}
