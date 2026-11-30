package app.zornslemma.dayfile.data

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The retention deletion pass's pure decision logic (docs/BACKUP_V2_NOTES.md, "The deletion
// pass"): age-over-window expiry, and per-file deletion-outcome classification. The framework
// parts of the pass (SAF deletes, the tree probe) stay device-QA territory per the project's
// testing philosophy; what is decided - which rows expire, what each observation means - is
// pinned here.
class BackupRetentionLogicTest {

    private val day = MILLIS_PER_DAY

    private fun row(createdAt: Long, name: String = "dayfile_2026_10_26.db") =
        TrackedBackupFileEntity(
            treeUri = "content://tree/x",
            documentUri = "content://tree/x/document/$name",
            fileName = name,
            createdAt = createdAt,
        )

    // isTrackedBackupFileExpired

    @Test
    fun `file exactly at the cutoff is not expired`() {
        // The semantics are "more than x days old", strictly: a file whose age equals the
        // window gets one more day (well, one more millisecond) before deletion.
        assertFalse(isTrackedBackupFileExpired(0, 3 * day, retentionDays = 3))
    }

    @Test
    fun `file one millisecond past the cutoff is expired`() {
        assertTrue(isTrackedBackupFileExpired(0, 3 * day + 1, retentionDays = 3))
    }

    @Test
    fun `retention zero never expires anything`() {
        // 0 means keep all backups: no cutoff, no deletions, whatever the ages are.
        assertFalse(isTrackedBackupFileExpired(0, 1000 * day, retentionDays = 0))
    }

    @Test
    fun `clock set backwards makes ages negative and nothing expires`() {
        // Fail-safe: a file's recorded creation instant in the future relative to a wrong
        // clock is simply not old yet; deletion waits for the clock to catch up.
        assertFalse(isTrackedBackupFileExpired(10 * day, day, retentionDays = 3))
    }

    @Test
    fun `day length is honoured so the compressed QA scale works`() {
        // Under the dayCompression QA aid a "day" is 15 minutes; the same comparison must
        // hold on that scale so QA exercises the production decision, not a parallel one.
        val compressedDay = 15L * 60 * 1000
        assertFalse(
            isTrackedBackupFileExpired(
                0,
                5 * compressedDay,
                retentionDays = 5,
                millisPerDay = compressedDay,
            )
        )
        assertTrue(
            isTrackedBackupFileExpired(
                0,
                5 * compressedDay + 1,
                retentionDays = 5,
                millisPerDay = compressedDay,
            )
        )
    }

    // expiredTrackedBackupFiles

    @Test
    fun `selection keeps only rows past the cutoff`() {
        // old.db is 20 days old (past a 5-day window); new.db is 2 days old and stays.
        val rows =
            listOf(row(createdAt = 0, name = "old.db"), row(createdAt = 18 * day, name = "new.db"))
        val expired = expiredTrackedBackupFiles(rows, nowMillis = 20 * day, retentionDays = 5)
        assertEquals(listOf("old.db"), expired.map { it.fileName })
    }

    @Test
    fun `selection with retention zero selects nothing`() {
        val rows = listOf(row(createdAt = 0, name = "ancient.db"))
        assertTrue(
            expiredTrackedBackupFiles(rows, nowMillis = 1000 * day, retentionDays = 0).isEmpty()
        )
    }

    // classifyRetentionDeleteAttempt

    @Test
    fun `a successful delete is Deleted`() {
        assertEquals(
            RetentionDeleteOutcome.Deleted,
            classifyRetentionDeleteAttempt(RetentionDeleteAttempt.Deleted),
        )
    }

    @Test
    fun `a FileNotFoundException is AlreadyGone - row dropped quietly, not reported as deleted`() {
        assertEquals(
            RetentionDeleteOutcome.AlreadyGone,
            classifyRetentionDeleteAttempt(RetentionDeleteAttempt.NotFound),
        )
    }

    @Test
    fun `a false return is Refused - provider refusal keeps the row`() {
        assertEquals(
            RetentionDeleteOutcome.Refused,
            classifyRetentionDeleteAttempt(RetentionDeleteAttempt.Refused),
        )
    }

    @Test
    fun `any other exception keeps the row and carries the verbatim text`() {
        val outcome =
            classifyRetentionDeleteAttempt(RetentionDeleteAttempt.Threw(IOException("boom")))
        assertEquals(
            "java.io.IOException: boom",
            (outcome as RetentionDeleteOutcome.Failed).verbatim,
        )
    }
}
