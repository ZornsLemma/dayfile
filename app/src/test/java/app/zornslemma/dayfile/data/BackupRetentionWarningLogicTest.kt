package app.zornslemma.dayfile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The settings warning flow's pure decision (docs/BACKUP_V2_NOTES.md, "The combined settings
// tile and dialog"): the prospective deletion count computed from the read-only existence
// sweep, and the warn decision for the combined automation dialog's OK. The sweep itself is
// framework work; its listing classification ([sweptTrackedBackupFiles]) and the deletion
// pass's per-row action ([retentionRowAction]) are pure and pinned here.
class BackupRetentionWarningLogicTest {

    private val day = MILLIS_PER_DAY
    private val now = 1000 * day

    private fun swept(createdAt: Long, name: String = "dayfile_2026_10_26.db", exists: Boolean) =
        SweptTrackedBackupFile(
            TrackedBackupFileEntity(
                treeUri = "content://tree/x",
                documentUri = "content://tree/x/document/$name",
                fileName = name,
                createdAt = createdAt,
            ),
            exists,
        )

    // sweptTrackedBackupFiles - the warning sweep's listing classification.

    private fun row(name: String, createdAt: Long = 0) =
        TrackedBackupFileEntity(
            treeUri = "content://tree/x",
            documentUri = "content://tree/x/document/$name",
            fileName = name,
            createdAt = createdAt,
        )

    private fun listing(complete: Boolean, vararg ids: String) =
        BackupChildListing(complete = complete, documentIds = ids.toSet())

    private val idOf: (String) -> String? = { it.substringAfterLast('/') }

    @Test
    fun `complete listing - present id exists`() {
        val swept = sweptTrackedBackupFiles(listOf(row("old.db")), listing(true, "old.db"), idOf)
        assertTrue(swept.single().exists)
    }

    @Test
    fun `complete listing - absent id is gone`() {
        val swept = sweptTrackedBackupFiles(listOf(row("old.db")), listing(true), idOf)
        assertFalse(swept.single().exists)
    }

    @Test
    fun `incomplete listing - absent id counts as present`() {
        val swept = sweptTrackedBackupFiles(listOf(row("old.db")), listing(false), idOf)
        assertTrue(swept.single().exists)
    }

    @Test
    fun `unavailable listing - every row counts as present`() {
        val swept = sweptTrackedBackupFiles(listOf(row("old.db")), null, idOf)
        assertTrue(swept.single().exists)
    }

    @Test
    fun `malformed document id counts as present`() {
        val swept = sweptTrackedBackupFiles(listOf(row("old.db")), listing(true), { null })
        assertTrue(swept.single().exists)
    }

    // retentionRowAction - the deletion pass's per-row decision.

    @Test
    fun `complete listing - absent id is already gone`() {
        assertEquals(RetentionRowAction.ALREADY_GONE, retentionRowAction(listing(true), "old.db"))
    }

    @Test
    fun `complete listing - present id is deleted`() {
        assertEquals(
            RetentionRowAction.DELETE,
            retentionRowAction(listing(true, "old.db"), "old.db"),
        )
    }

    @Test
    fun `incomplete listing - absent id is still attempted`() {
        assertEquals(RetentionRowAction.DELETE, retentionRowAction(listing(false), "old.db"))
    }

    @Test
    fun `unavailable listing - id is still attempted`() {
        assertEquals(RetentionRowAction.DELETE, retentionRowAction(null, "old.db"))
    }

    @Test
    fun `complete listing - malformed id is still attempted`() {
        assertEquals(RetentionRowAction.DELETE, retentionRowAction(listing(true), null))
    }

    // prospectiveRetentionDeletionCount

    @Test
    fun `count zero when retention is off`() {
        val swept = listOf(swept(createdAt = 0, name = "ancient.db", exists = true))
        assertEquals(
            0,
            prospectiveRetentionDeletionCount(swept, retentionDays = 0, nowMillis = now),
        )
    }

    @Test
    fun `count covers only existing rows past the prospective cutoff`() {
        val swept =
            listOf(
                // 100 days old under a 30-day window: deleted.
                swept(createdAt = 0, name = "old.db", exists = true),
                // Old but already gone (user deleted it): the pass would FNF-drop it
                // quietly, so it is not deletion news.
                swept(createdAt = 0, name = "gone.db", exists = false),
                // 5 days old under a 30-day window: kept.
                swept(createdAt = now - 5 * day, name = "new.db", exists = true),
            )
        assertEquals(
            1,
            prospectiveRetentionDeletionCount(swept, retentionDays = 30, nowMillis = now),
        )
    }

    @Test
    fun `count honours the supplied day length so the compressed QA scale works`() {
        val compressedDay = 15L * 60 * 1000
        val swept = listOf(swept(createdAt = 0, name = "old.db", exists = true))
        assertEquals(
            1,
            prospectiveRetentionDeletionCount(
                swept,
                retentionDays = 5,
                nowMillis = 5 * compressedDay + 1,
                millisPerDay = compressedDay,
            ),
        )
    }

    @Test
    fun `count is zero for an empty sweep`() {
        assertEquals(
            0,
            prospectiveRetentionDeletionCount(emptyList(), retentionDays = 30, nowMillis = now),
        )
    }

    // shouldWarnAboutRetentionChange - the rule is warn iff the change leaves automation on
    // AND deletion on AND count > 0 AND something changed.

    private fun warn(
        oldInterval: Int = 1,
        newInterval: Int = 1,
        oldRetention: Int = 0,
        newRetention: Int = 30,
        count: Int = 1,
    ) = shouldWarnAboutRetentionChange(oldInterval, newInterval, oldRetention, newRetention, count)

    @Test
    fun `lowering retention while automation stays on warns`() {
        assertTrue(warn())
    }

    @Test
    fun `raising retention also warns - the count is present-tense, not a damage estimate`() {
        // A present-tense count is the point: whatever the direction of the change, OK
        // activates a policy that deletes more than before, and the count is what would go.
        assertTrue(warn(oldRetention = 30, newRetention = 365))
    }

    @Test
    fun `enabling automation over a backlog warns - the off-to-on transition is the change`() {
        assertTrue(warn(oldInterval = 0, newInterval = 1, oldRetention = 30, newRetention = 30))
    }

    @Test
    fun `no warning when the change leaves automation off`() {
        assertFalse(warn(newInterval = 0))
    }

    @Test
    fun `no warning when the change leaves deletion off`() {
        assertFalse(warn(newRetention = 0))
    }

    @Test
    fun `no warning when nothing would be deleted`() {
        assertFalse(warn(count = 0))
    }

    @Test
    fun `same-everything confirm is a silent no-op - no warning despite a backlog`() {
        // The deliberate change to the old frequency dialog's behaviour: with nothing
        // changed there is nothing to re-derive, and a no-op must not restart the stalled
        // grace or nag about a policy the user is not actually altering.
        assertFalse(
            warn(oldInterval = 1, newInterval = 1, oldRetention = 30, newRetention = 30, count = 5)
        )
    }

    // shouldWarnAboutUnknownRetentionChange - the fail-closed path when the sweep failed and
    // the count is unknown. Same predicate as above without the count.

    private fun unknownWarn(
        oldInterval: Int = 1,
        newInterval: Int = 1,
        oldRetention: Int = 0,
        newRetention: Int = 30,
    ) = shouldWarnAboutUnknownRetentionChange(oldInterval, newInterval, oldRetention, newRetention)

    @Test
    fun `unknown count warns when the change is retention-affecting`() {
        assertTrue(unknownWarn())
    }

    @Test
    fun `unknown count does not warn when automation stays off`() {
        assertFalse(unknownWarn(newInterval = 0))
    }

    @Test
    fun `unknown count does not warn when deletion stays off`() {
        assertFalse(unknownWarn(newRetention = 0))
    }

    @Test
    fun `unknown count does not warn on a same-everything confirm`() {
        assertFalse(
            unknownWarn(oldInterval = 1, newInterval = 1, oldRetention = 30, newRetention = 30)
        )
    }

    // shouldWarnAboutLocationChange - the location-change warning fires when the newly
    // selected folder holds tracked backups the current policy would delete.

    private fun locationWarn(interval: Int = 1, retention: Int = 30, count: Int? = 1) =
        shouldWarnAboutLocationChange(interval, retention, count)

    @Test
    fun `location change warns when the new folder has eligible backups`() {
        assertTrue(locationWarn())
    }

    @Test
    fun `location change warns when the count is unknown`() {
        // Fail-closed: the sweep could not check, so warn rather than assume zero.
        assertTrue(locationWarn(count = null))
    }

    @Test
    fun `location change does not warn when nothing is eligible`() {
        assertFalse(locationWarn(count = 0))
    }

    @Test
    fun `location change does not warn when automation is off`() {
        assertFalse(locationWarn(interval = 0))
    }

    @Test
    fun `location change does not warn when deletion is off`() {
        assertFalse(locationWarn(retention = 0))
    }
}
