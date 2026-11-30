package app.zornslemma.dayfile.ui

import android.net.Uri
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.room.Room
import app.zornslemma.dayfile.R
import app.zornslemma.dayfile.data.HistoryEntryEntity
import app.zornslemma.dayfile.data.MILLIS_PER_DAY
import app.zornslemma.dayfile.data.SettingsRepository
import app.zornslemma.dayfile.data.SystemDatabase
import app.zornslemma.dayfile.data.TrackedBackupFileEntity
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

// Focused, independent checks of individual settings-screen behaviours, mirroring the
// conventions of CategoryScreenBasicsTest. Covers the places where settings owns real,
// breakable logic: the history-retention dialog's fixed-option preselection and commit
// rules, the clear-history safety gating, the BOM toggle's persistence chain, and (phase 4)
// the combined automation tile's operative subtitle, the two-dropdown dialog's in-dialog
// disable rule, the same-everything no-op, and the deletion warning's count-and-commit
// flow. Everything else on the screen is a thin pass-through over already-tested helpers
// (CsvExportHelperTest, BackupRestoreHelperTest, SettingsRepositoryTest,
// BackupRetentionWarningLogicTest) and is deliberately not re-tested here.
//
// Accepted gaps (manual QA): SAF-driven backup/restore/export happy paths, error dialogs,
// the restore-restart flow, snackbar presentation, time-picker round trip, and the dimmed
// (alpha disabledAlpha) rendering of the disabled clear-history row - alpha is invisible to Compose
// semantics (see docs/TESTING_LIMITATIONS_AND_REVIEW.md §7), so inertness is asserted via
// Disabled semantics and dialog-absence instead.
class SettingsScreenBasicsTest : BaseAppTest() {

    private val retentionFieldTag = "settings_history_retention_field"
    private val frequencyFieldTag = "settings_backup_automation_frequency_field"
    private val backupRetentionFieldTag = "settings_backup_automation_retention_field"

    private lateinit var viewModel: SettingsViewModel
    private lateinit var systemDb: SystemDatabase

    @Before
    fun setUpSettingsDefaults() {
        resetSharedDataStore()
    }

    @After
    fun tearDownSettingsDefaults() {
        // Runs before the base tearDown (JUnit runs subclass @After first); the base then
        // restores day-start/protection on the same principle.
        resetSharedDataStore()
        if (this::systemDb.isInitialized) {
            systemDb.close()
        }
    }

    // Day-start and protection-override resets come from BaseAppTest; this covers the
    // settings-specific keys on the same shared-DataStore principle (the file is shared with
    // SettingsRepositoryTest too). The backup automation keys are reset with the combined
    // dialog's commit path (one atomic edit); a stored location is cleared explicitly - the
    // production UI deliberately has no "clear location" option, so the API is the only way.
    private fun resetSharedDataStore() {
        runBlocking {
            settingsRepository.setCsvBomEnabled(false)
            settingsRepository.setHistoryRetentionDays(7)
            settingsRepository.setBackupAutomationConfig(
                SettingsRepository.DEFAULT_BACKUP_INTERVAL_DAYS,
                SettingsRepository.DEFAULT_BACKUP_RETENTION_DAYS,
            )
            settingsRepository.setBackupLocationUri(null)
        }
    }

    private fun launchScreen() {
        ensureSystemDb()
        viewModel =
            SettingsViewModel(
                    context,
                    settingsRepository,
                    appStateRepository,
                    mainDb,
                    historyDao,
                    systemDb.trackedBackupFileDao(),
                )
                .also { trackViewModel(it) }
        composeTestRule.setContent {
            SettingsScreen(
                viewModel = viewModel,
                onBack = {},
                onAboutClick = {},
                onBackupLogClick = {},
            )
        }
        composeTestRule.waitForIdle()
    }

    // Created lazily so tests that seed the tracked table can do so before launching the
    // screen (the dialog's sweep reads the rows the moment the tile is clicked).
    private fun ensureSystemDb() {
        if (!this::systemDb.isInitialized) {
            systemDb =
                Room.inMemoryDatabaseBuilder(context, SystemDatabase::class.java)
                    .allowMainThreadQueries()
                    .build()
        }
    }

    // The retention row's headline is the static title; the subtitle carries the current
    // selection as a friendly duration, computed the same way production does.
    private fun retentionHeadline(): String =
        context.getString(R.string.settings_history_retention_title)

    private fun openRetentionDialog() {
        composeTestRule.onNodeWithText(retentionHeadline()).performClick()
        composeTestRule.waitForIdle()
    }

    private fun waitUntilRetentionDays(expected: Int) {
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { settingsRepository.historyRetentionDays.first() == expected }
        }
    }

    private fun waitUntilBom(expected: Boolean) {
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { settingsRepository.csvBomEnabled.first() == expected }
        }
    }

    private fun waitUntilHistoryCount(expected: Int) {
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { historyDao.getHistoryCount() == expected }
        }
    }

    private fun waitUntilBackupConfig(expectedInterval: Int, expectedRetention: Int) {
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking {
                settingsRepository.backupIntervalDays.first() == expectedInterval &&
                    settingsRepository.backupRetentionDays.first() == expectedRetention
            }
        }
    }

    private fun openAutomationDialog() {
        val title = context.getString(R.string.settings_backup_automation_title)
        scrollTextIntoView(title)
        composeTestRule.onNodeWithText(title).performClick()
        composeTestRule.waitForIdle()
    }

    // Opens a fixed-option dropdown and picks an option by its label. Option 0 is never
    // selected through this helper: its label ("Off") would also match the field itself and
    // the tile's subtitle, and no test needs to select it (Off is the default state).
    private fun selectFrequencyOption(optionDays: Int) {
        selectDropdownOption(frequencyFieldTag, frequencyOptionLabel(optionDays))
    }

    private fun selectRetentionOption(optionDays: Int) {
        selectDropdownOption(backupRetentionFieldTag, retentionOptionLabel(optionDays))
    }

    private fun selectHistoryRetentionOption(optionDays: Int) {
        selectDropdownOption(retentionFieldTag, historyRetentionOptionLabel(optionDays))
    }

    // The shared selection mechanics for every dropdown helper above. The menu item is
    // matched by the field's test tag plus its label, not by label alone: the duration
    // option labels ("1 week", ...) are a shared vocabulary with the settings-tile
    // subtitles, and a tile behind the dialog (or below the fold, depending on scroll
    // state) can legitimately carry the same text, making a bare text query ambiguous.
    private fun selectDropdownOption(fieldTag: String, label: String) {
        composeTestRule.onNodeWithTag(fieldTag).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNode(hasTestTag("$fieldTag/menu_item") and hasText(label)).performClick()
        composeTestRule.waitForIdle()
    }

    // The history-retention field's floating label, used when asserting what the field
    // displays: the merged field node's Text carries the label and its EditableText the
    // current selection.
    private fun historyFieldLabel(): String =
        context.getString(R.string.settings_history_retention_label)

    private fun frequencyOptionLabel(optionDays: Int): String =
        when (optionDays) {
            0 -> context.getString(R.string.settings_backup_automation_state_off)
            7 -> context.getString(R.string.settings_backup_automation_frequency_week)
            14 -> context.getString(R.string.settings_backup_automation_frequency_2_weeks)
            31 -> context.getString(R.string.settings_backup_automation_frequency_month)
            else ->
                context.resources.getQuantityString(
                    R.plurals.settings_backup_automation_frequency_option,
                    optionDays,
                    optionDays,
                )
        }

    private fun retentionOptionLabel(optionDays: Int): String =
        when (optionDays) {
            0 -> context.getString(R.string.settings_backup_automation_retention_keep_all_option)
            7 -> context.getString(R.string.option_7_days)
            14 -> context.getString(R.string.option_14_days)
            31 -> context.getString(R.string.option_31_days)
            93 -> context.getString(R.string.option_93_days)
            183 -> context.getString(R.string.option_183_days)
            366 -> context.getString(R.string.option_366_days)
            else ->
                context.resources.getQuantityString(R.plurals.option_days, optionDays, optionDays)
        }

    private fun historyRetentionOptionLabel(optionDays: Int): String =
        when (optionDays) {
            0 -> context.getString(R.string.settings_history_retention_briefly_option)
            1 -> context.getString(R.string.option_1_day)
            3 -> context.getString(R.string.option_3_days)
            7 -> context.getString(R.string.option_7_days)
            else -> context.getString(R.string.option_31_days)
        }

    // The Settings LazyColumn can render taller than the visible content area: on devices in
    // three-button navigation mode the bottom soft-keys bar eats some of the window, so the
    // "Clear all history" row - which sits near the bottom of the list - falls below the fold
    // and is never composed. It therefore never enters the semantics tree and any interaction
    // on it fails with "could not find any node". Scroll it into view before interacting. The
    // list carries the "settings_list" tag (SettingsScreen.kt) so we swipe on the list
    // specifically rather than the whole root.
    private fun scrollTextIntoView(text: String) {
        val list = composeTestRule.onNodeWithTag("settings_list")
        fun present() =
            try {
                composeTestRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            } catch (t: Throwable) {
                false
            }
        if (present()) return
        repeat(SCROLL_ATTEMPTS) {
            list.performTouchInput { swipeUp() }
            composeTestRule.waitForIdle()
            if (present()) return
        }
        repeat(SCROLL_ATTEMPTS) {
            list.performTouchInput { swipeDown() }
            composeTestRule.waitForIdle()
            if (present()) return
        }
        // If scrolling never brought it into view, fail with a real message rather than a
        // confusing "could not find any node" from deep inside performClick.
        composeTestRule.onNodeWithText(text).assertExists()
    }

    private companion object {
        private const val SCROLL_ATTEMPTS = 8
    }

    @Test
    fun retentionDialogPreselectsCurrentOptionAndCancelKeepsStoredValue() {
        launchScreen()
        openRetentionDialog()

        // 7 is in the option set, so the dropdown preselects it and displays its label.
        // Asserted on the tagged field rather than the bare text: the tile behind the
        // dialog shows the same duration as its subtitle.
        composeTestRule
            .onNodeWithTag(retentionFieldTag)
            .assertTextEquals(
                historyFieldLabel(),
                historyRetentionOptionLabel(7),
                includeEditableText = true,
            )

        composeTestRule.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
        composeTestRule.waitForIdle()
        runBlocking { assertEquals(7, settingsRepository.historyRetentionDays.first()) }
    }

    @Test
    fun retentionDialogCommitsSelectedOptionOnOk() {
        launchScreen()
        openRetentionDialog()

        selectHistoryRetentionOption(3)
        composeTestRule
            .onNodeWithText(context.getString(android.R.string.ok))
            .assertIsEnabled()
            .performClick()
        composeTestRule.waitForIdle()
        waitUntilRetentionDays(3)
    }

    @Test
    fun retentionDialogBrieflyOptionCommitsZeroAndSwitchesRowSubtitle() {
        launchScreen()
        openRetentionDialog()

        selectHistoryRetentionOption(0)
        composeTestRule.onNodeWithText(context.getString(android.R.string.ok)).performClick()
        composeTestRule.waitForIdle()
        waitUntilRetentionDays(0)

        composeTestRule.onNodeWithText(historyRetentionOptionLabel(0)).assertExists()
    }

    // Shipped v0.1 allowed any value 0-999; the dropdown offers only fixed options. An
    // off-list stored value is preselected as the smallest option that covers it - rounding
    // up can only extend retention, so an absent-minded OK is safe. 12 days -> 1 month.
    @Test
    fun retentionDialogRoundsOffListStoredValueUpToCoveringOption() {
        runBlocking { settingsRepository.setHistoryRetentionDays(12) }
        launchScreen()
        openRetentionDialog()
        // The tile behind the dialog can show the same duration as its subtitle, so the
        // preselection is asserted on the tagged field, not by bare text.
        composeTestRule
            .onNodeWithTag(retentionFieldTag)
            .assertTextEquals(
                historyFieldLabel(),
                historyRetentionOptionLabel(31),
                includeEditableText = true,
            )

        composeTestRule.onNodeWithText(context.getString(android.R.string.ok)).performClick()
        composeTestRule.waitForIdle()
        waitUntilRetentionDays(31)
    }

    // The one unavoidable down-coercion: a stored value above the largest option has no
    // covering option, so it clamps to it (999 -> 1 month). Reaching the dialog at all is
    // a deliberate act, so this is accepted.
    @Test
    fun retentionDialogClampsStoredValueAboveMaxToLargestOption() {
        runBlocking { settingsRepository.setHistoryRetentionDays(999) }
        launchScreen()
        openRetentionDialog()

        composeTestRule
            .onNodeWithTag(retentionFieldTag)
            .assertTextEquals(
                historyFieldLabel(),
                historyRetentionOptionLabel(31),
                includeEditableText = true,
            )

        composeTestRule.onNodeWithText(context.getString(android.R.string.ok)).performClick()
        composeTestRule.waitForIdle()
        waitUntilRetentionDays(31)
    }

    @Test
    fun clearHistoryRowIsDisabledWhenHistoryIsEmpty() {
        launchScreen()

        composeTestRule.waitUntil(timeoutMillis = 5_000) { viewModel.historyEmpty.value }
        scrollTextIntoView(context.getString(R.string.settings_clear_history_title))

        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_clear_history_title))
            .assertIsNotEnabled()
        // And no confirm dialog may be reachable.
        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_clear_history_confirm_message))
            .assertDoesNotExist()
    }

    @Test
    fun clearHistoryConfirmClearsDatabaseAndDisablesRow() {
        runBlocking {
            historyDao.insertHistory(
                HistoryEntryEntity(
                    categoryId = 1,
                    date = LocalDate.parse("2026-01-01"),
                    text = "typo fix",
                    savedAt = 1L,
                )
            )
        }
        launchScreen()

        // The ViewModel's init must observe the seeded row before the row becomes tappable.
        composeTestRule.waitUntil(timeoutMillis = 5_000) { !viewModel.historyEmpty.value }
        scrollTextIntoView(context.getString(R.string.settings_clear_history_title))

        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_clear_history_title))
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_clear_history_confirm_message))
            .assertExists()

        composeTestRule
            .onNodeWithText(context.getString(R.string.button_clear_history))
            .performClick()
        waitUntilHistoryCount(0)
        composeTestRule.waitForIdle()

        // The row goes inert once there is nothing left to clear.
        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_clear_history_title))
            .assertIsNotEnabled()
        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_clear_history_confirm_message))
            .assertDoesNotExist()
    }

    @Test
    fun bomTogglePersistsBothWays() {
        launchScreen()

        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_bom_supporting_off))
            .assertExists()

        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_bom_title))
            .performClick()
        waitUntilBom(true)
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_bom_supporting_on))
            .assertExists()

        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_bom_title))
            .performClick()
        waitUntilBom(false)
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_bom_supporting_off))
            .assertExists()
    }

    // The combined automation tile (phase 4) -------------------------------

    @Test
    fun retentionDropdownIsDisabledWhileFrequencyReadsOff() {
        launchScreen()
        openAutomationDialog()

        // Defaults: interval 0, so the frequency dropdown reads Off and the retention
        // dropdown is disabled - no pass ever runs while automation is off, so an enabled
        // control that silently did nothing on OK would be the misleading rendering.
        composeTestRule.onNodeWithTag(backupRetentionFieldTag).assertIsNotEnabled()

        // Turning the frequency on in-dialog re-enables the dropdown with the stored value
        // (the stored retention value is shown disabled, not cleared).
        selectFrequencyOption(1)
        composeTestRule.onNodeWithTag(backupRetentionFieldTag).assertIsEnabled()
        composeTestRule
            .onNodeWithText(
                context.getString(R.string.settings_backup_automation_retention_keep_all_option)
            )
            .assertExists()

        composeTestRule.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
        composeTestRule.waitForIdle()
        runBlocking {
            assertEquals(0, settingsRepository.backupIntervalDays.first())
            assertEquals(0, settingsRepository.backupRetentionDays.first())
        }
    }

    @Test
    fun frequencyOptionsUseFriendlyLabels() {
        launchScreen()
        openAutomationDialog()

        composeTestRule.onNodeWithTag(frequencyFieldTag).performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_backup_automation_frequency_week))
            .assertExists()
        composeTestRule
            .onNodeWithText(
                context.getString(R.string.settings_backup_automation_frequency_2_weeks)
            )
            .assertExists()
        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_backup_automation_frequency_month))
            .assertExists()

        composeTestRule
            .onNodeWithText(context.getString(R.string.settings_backup_automation_frequency_week))
            .performClick()
        composeTestRule.onNodeWithText(context.getString(android.R.string.ok)).performClick()
        waitUntilBackupConfig(7, 0)
        // The dialog now stays open until the decision is ready; wait for it to close before
        // asserting the tile behind it.
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule
                .onAllNodesWithText(context.getString(android.R.string.ok))
                .fetchSemanticsNodes()
                .isEmpty()
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithText(
                context.getString(R.string.settings_backup_frequency_week),
                substring = true,
            )
            .assertExists()
    }

    @Test
    fun sameEverythingConfirmIsSilentNoOp() {
        runBlocking { appStateRepository.setAutomationConfiguredAt(12345L) }
        launchScreen()
        openAutomationDialog()

        composeTestRule
            .onNodeWithText(context.getString(android.R.string.ok))
            .assertIsEnabled()
            .performClick()
        composeTestRule.waitForIdle()

        // No warning dialog appears for a change that changes nothing...
        composeTestRule
            .onNodeWithText(context.getString(R.string.backup_retention_warning_title))
            .assertDoesNotExist()
        // ...and nothing is written: a no-op deliberately does not restart the stalled
        // grace (the anchor is the new combined dialog's settled behaviour).
        runBlocking {
            assertEquals(12345L, appStateRepository.automationConfiguredAt.first())
            assertEquals(0, settingsRepository.backupIntervalDays.first())
            assertEquals(0, settingsRepository.backupRetentionDays.first())
        }
    }

    @Test
    fun warningDialogShowsBacklogCountAndConfirmPersistsRetentionOnly() {
        ensureSystemDb()
        val oldCreatedAt = System.currentTimeMillis() - 100 * MILLIS_PER_DAY
        runBlocking {
            settingsRepository.setBackupLocationUri("content://tree/x")
            settingsRepository.setBackupAutomationConfig(1, 0)
            appStateRepository.setAutomationConfiguredAt(12345L)
            val dao = systemDb.trackedBackupFileDao()
            // Old current-tree file: the prospective policy would delete it.
            dao.upsert(
                TrackedBackupFileEntity(
                    treeUri = "content://tree/x",
                    documentUri = "content://tree/x/document/old.db",
                    fileName = "old.db",
                    createdAt = oldCreatedAt,
                )
            )
            // Young current-tree file: kept by every option.
            dao.upsert(
                TrackedBackupFileEntity(
                    treeUri = "content://tree/x",
                    documentUri = "content://tree/x/document/new.db",
                    fileName = "new.db",
                    createdAt = System.currentTimeMillis(),
                )
            )
            // Rows for other trees are inert for the retention warning: never counted (or deleted).
            dao.upsert(
                TrackedBackupFileEntity(
                    treeUri = "content://tree/other",
                    documentUri = "content://tree/other/document/other.db",
                    fileName = "other.db",
                    createdAt = oldCreatedAt,
                )
            )
        }
        launchScreen()
        openAutomationDialog()
        selectRetentionOption(7)
        composeTestRule
            .onNodeWithText(context.getString(android.R.string.ok))
            .assertIsEnabled()
            .performClick()

        // The warning appears with a present-tense count: 1 old current-tree file. (The
        // bogus tree URI makes the children listing unavailable, so every current-tree row
        // is kept as present - the fail-safe rule - and the young/other-tree rows are still
        // excluded by age/tree.)
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule
                .onAllNodesWithText(context.getString(R.string.backup_retention_warning_title))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeTestRule
            .onNodeWithText(
                context.resources.getQuantityString(
                    R.plurals.backup_retention_warning_message,
                    1,
                    1,
                )
            )
            .assertExists()

        composeTestRule.onNodeWithText(context.getString(R.string.button_continue)).performClick()
        waitUntilBackupConfig(1, 7)
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithText(context.getString(R.string.backup_retention_warning_title))
            .assertDoesNotExist()
        // A retention-only change touches neither the anchor (the stalled grace) nor the
        // WorkManager schedule.
        runBlocking { assertEquals(12345L, appStateRepository.automationConfiguredAt.first()) }
    }

    @Test
    fun noWarningWhenNothingWouldBeDeleted() {
        runBlocking { settingsRepository.setBackupAutomationConfig(1, 0) }
        launchScreen()
        openAutomationDialog()
        selectRetentionOption(7)
        composeTestRule
            .onNodeWithText(context.getString(android.R.string.ok))
            .assertIsEnabled()
            .performClick()
        waitUntilBackupConfig(1, 7)
        composeTestRule.waitForIdle()

        // No location is configured, so the swept set is empty and the count is 0: the
        // change commits directly.
        composeTestRule
            .onNodeWithText(context.getString(R.string.backup_retention_warning_title))
            .assertDoesNotExist()
    }

    // The location-change warning (B'): picking a folder that already holds tracked backups
    // the current retention policy would delete must warn before the location is committed,
    // and Cancel must keep the previous location. The SAF picker is not driven in tests, so
    // the ViewModel's selection entry point is called directly; the bogus tree URI makes the
    // children listing unavailable, so the seeded row counts as present (fail-safe).

    @Test
    fun locationChangeWarnsAndCancelKeepsPreviousLocation() {
        ensureSystemDb()
        runBlocking {
            settingsRepository.setBackupLocationUri("content://tree/x")
            settingsRepository.setBackupAutomationConfig(1, 7)
            systemDb
                .trackedBackupFileDao()
                .upsert(
                    TrackedBackupFileEntity(
                        treeUri = "content://tree/new",
                        documentUri = "content://tree/new/document/old.db",
                        fileName = "old.db",
                        createdAt = System.currentTimeMillis() - 100 * MILLIS_PER_DAY,
                    )
                )
        }
        launchScreen()

        viewModel.onBackupLocationSelected(Uri.parse("content://tree/new"))

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule
                .onAllNodesWithText(context.getString(R.string.backup_location_warning_title))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeTestRule
            .onNodeWithText(
                context.resources.getQuantityString(R.plurals.backup_location_warning_message, 1, 1)
            )
            .assertExists()

        composeTestRule.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
        composeTestRule.waitForIdle()

        // Cancel keeps the previous location; the new one was never stored.
        runBlocking {
            assertEquals("content://tree/x", settingsRepository.backupLocationUri.first())
        }
    }

    @Test
    fun locationChangeWithoutEligibleBackupsCommitsDirectly() {
        ensureSystemDb()
        runBlocking {
            settingsRepository.setBackupLocationUri("content://tree/x")
            settingsRepository.setBackupAutomationConfig(1, 7)
        }
        launchScreen()

        viewModel.onBackupLocationSelected(Uri.parse("content://tree/new"))

        // No tracked rows for the new tree, so the count is zero and the location commits
        // without a warning dialog.
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { settingsRepository.backupLocationUri.first() == "content://tree/new" }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithText(context.getString(R.string.backup_location_warning_title))
            .assertDoesNotExist()
    }
}
