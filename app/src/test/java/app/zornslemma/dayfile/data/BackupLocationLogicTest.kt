package app.zornslemma.dayfile.data

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupLocationLogicTest {

    // BackupRestoreHelper.isBackupGrantValid

    @Test
    fun `grant is invalid when no location is stored`() {
        val grants = listOf(PersistedUriGrant(uri = "content://tree/x", canWrite = true))
        assertFalse(BackupRestoreHelper.isBackupGrantValid(null, grants))
    }

    @Test
    fun `grant is valid when the stored uri holds a persisted write grant`() {
        val grants =
            listOf(
                PersistedUriGrant(uri = "content://tree/other", canWrite = true),
                PersistedUriGrant(uri = "content://tree/x", canWrite = true),
            )
        assertTrue(BackupRestoreHelper.isBackupGrantValid("content://tree/x", grants))
    }

    @Test
    fun `grant is invalid when the stored uri is missing from the persisted list`() {
        // Cleared app data, revoked access or an unmounted volume all remove the grant while
        // leaving the stored preference in place; the stored URI alone must never be trusted.
        val grants = listOf(PersistedUriGrant(uri = "content://tree/other", canWrite = true))
        assertFalse(BackupRestoreHelper.isBackupGrantValid("content://tree/x", grants))
    }

    @Test
    fun `grant is invalid when the persisted grant is read-only`() {
        val grants = listOf(PersistedUriGrant(uri = "content://tree/x", canWrite = false))
        assertFalse(BackupRestoreHelper.isBackupGrantValid("content://tree/x", grants))
    }

    @Test
    fun `grant is invalid with no persisted grants at all`() {
        assertFalse(BackupRestoreHelper.isBackupGrantValid("content://tree/x", emptyList()))
    }

    // BackupRestoreHelper.backupFileNameFor

    @Test
    fun `filename follows the hard-coded dayfile pattern`() {
        // The pattern is part of the automated-backup contract: same-day backups overwrite
        // silently, and per-day names never collide with each other. Pin the exact shape.
        assertEquals(
            "dayfile_2026_10_26.db",
            BackupRestoreHelper.backupFileNameFor(LocalDate.parse("2026-10-26")),
        )
    }

    // BackupRestoreHelper.backupFileNameForInstant

    @Test
    fun `instant-based filename converts the epoch millis through the given zone`() {
        // The zone parameter exists so this conversion is pinnable in tests; production uses
        // the system zone. One clock observation drives both the filename and the tracked-file
        // record (phase 4), so a run late in the day names its file for the day its own
        // observation says it is.
        val millis =
            LocalDateTime.parse("2026-11-08T23:30")
                .atZone(ZoneId.of("UTC"))
                .toInstant()
                .toEpochMilli()
        assertEquals(
            "dayfile_2026_11_08.db",
            BackupRestoreHelper.backupFileNameForInstant(millis, ZoneId.of("UTC")),
        )
        // The same instant two hours further east has already crossed midnight.
        assertEquals(
            "dayfile_2026_11_09.db",
            BackupRestoreHelper.backupFileNameForInstant(millis, ZoneId.of("+02:00")),
        )
    }
}
