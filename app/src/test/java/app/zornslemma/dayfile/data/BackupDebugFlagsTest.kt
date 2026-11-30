package app.zornslemma.dayfile.data

import org.junit.Assert.assertFalse
import org.junit.Test

// Canary: every BackupDebugFlags QA aid must be committed at its default. A flipped flag is a
// deliberate, temporary state for a QA session (flip, build, run the flow, revert); if one is
// still flipped when the suite runs, this fails loudly instead of the distortion quietly
// leaking into later builds - release builds are additionally protected by the
// BuildConfig.DEBUG gate inside BackupDebugFlags itself.
class BackupDebugFlagsTest {

    @Test
    fun `all debug flags are committed at their defaults`() {
        assertFalse(BackupDebugFlags.dayCompression)
        assertFalse(BackupDebugFlags.writeFailure)
        assertFalse(BackupDebugFlags.neverRegister)
        assertFalse(BackupDebugFlags.writeCleanupDeleteFailure)
        assertFalse(BackupDebugFlags.backdate)
        assertFalse(BackupDebugFlags.retentionPassDeleteFailure)
        assertFalse(BackupDebugFlags.retentionSweepFailure)
        assertFalse(BackupDebugFlags.testNotification)
        assertFalse(BackupDebugFlags.bannerActive)
    }
}
