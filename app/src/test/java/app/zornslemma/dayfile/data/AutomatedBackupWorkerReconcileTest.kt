package app.zornslemma.dayfile.data

import org.junit.Assert.assertEquals
import org.junit.Test

// Pins the app-start reconciliation's decision (docs/BACKUP_V2_NOTES.md, "Scheduling"): the
// same "automation is on" predicate the warning banner uses, grant validity deliberately
// ignored (a broken grant must still yield a registered, failing, logging job), and the
// neverRegister QA flag checked first so the flag-on build stays self-cleaning at app start.
class AutomatedBackupWorkerReconcileTest {

    @Test
    fun `configured automation re-asserts the registration for the current interval`() {
        assertEquals(
            BackupReconcileAction.Register(intervalDays = 7),
            backupReconcileDecision(intervalDays = 7, locationStored = true, neverRegister = false),
        )
    }

    @Test
    fun `automation off cancels even with a location stored`() {
        // The location persisting after the interval is set to 0 is the designed state (there
        // is deliberately no "clear location" option); the registration must go.
        assertEquals(
            BackupReconcileAction.Cancel,
            backupReconcileDecision(intervalDays = 0, locationStored = true, neverRegister = false),
        )
    }

    @Test
    fun `interval set but no location stored cancels`() {
        // Unreachable through the UI (the frequency tile is disabled without a valid grant,
        // which implies a stored location), but the decision is defined over the stored state.
        assertEquals(
            BackupReconcileAction.Cancel,
            backupReconcileDecision(intervalDays = 7, locationStored = false, neverRegister = false),
        )
    }

    @Test
    fun `the neverRegister QA flag cancels regardless of the settings`() {
        assertEquals(
            BackupReconcileAction.Cancel,
            backupReconcileDecision(intervalDays = 7, locationStored = true, neverRegister = true),
        )
        assertEquals(
            BackupReconcileAction.Cancel,
            backupReconcileDecision(intervalDays = 0, locationStored = false, neverRegister = true),
        )
    }
}
