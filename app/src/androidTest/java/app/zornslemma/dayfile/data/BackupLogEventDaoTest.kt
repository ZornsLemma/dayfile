package app.zornslemma.dayfile.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

// Deliberately minimal, like HistoryDaoTest: Room validates every query against the schema at
// compile time, so these tests do not re-check generic SQL semantics. They pin only what the
// warning banner depends on - that "newest event" really is the newest (timestamp desc, with the
// id tiebreak), that "newest successful event" skips failures (the failure banner's context
// line), and that the log screen's list is reverse-chronological - plus one round-trip of the
// row's data conventions: the attempt's target (directory, filename) survives a write/read,
// failures carry the two diagnostic columns (localized sentence + technical detail) plus the
// cleanup-failed fact, and success rows carry none of them (docs/BACKUP_V2_NOTES.md, "Event log").
class BackupLogEventDaoTest {

    private lateinit var db: SystemDatabase
    private lateinit var dao: BackupLogEventDao

    @Before
    fun setup() {
        db =
            Room.inMemoryDatabaseBuilder(
                    ApplicationProvider.getApplicationContext(),
                    SystemDatabase::class.java,
                )
                .build()
        dao = db.backupLogEventDao()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun observeNewestEventReturnsNewestRow() = runBlocking {
        dao.insert(
            BackupLogEventEntity(
                timestamp = 100,
                success = true,
                technicalDetail = "old",
                cleanupFailed = false,
            )
        )
        dao.insert(
            BackupLogEventEntity(
                timestamp = 300,
                success = false,
                message = "newest failure",
                cleanupFailed = false,
            )
        )
        dao.insert(
            BackupLogEventEntity(
                timestamp = 200,
                success = true,
                technicalDetail = "middle",
                cleanupFailed = false,
            )
        )

        assertEquals(
            BackupLogEventEntity(
                id = 2,
                timestamp = 300,
                success = false,
                message = "newest failure",
                cleanupFailed = false,
            ),
            dao.observeNewestEvent().first(),
        )
    }

    @Test
    fun observeNewestEventBreaksTimestampTiesByInsertionOrder() = runBlocking {
        dao.insert(
            BackupLogEventEntity(
                timestamp = 100,
                success = true,
                technicalDetail = "first",
                cleanupFailed = false,
            )
        )
        dao.insert(
            BackupLogEventEntity(
                timestamp = 100,
                success = false,
                message = "second",
                cleanupFailed = false,
            )
        )

        assertEquals(
            BackupLogEventEntity(
                id = 2,
                timestamp = 100,
                success = false,
                message = "second",
                cleanupFailed = false,
            ),
            dao.observeNewestEvent().first(),
        )
    }

    @Test
    fun observeNewestSuccessfulEventSkipsFailures() = runBlocking {
        dao.insert(
            BackupLogEventEntity(
                timestamp = 100,
                success = true,
                technicalDetail = "old success",
                cleanupFailed = false,
            )
        )
        dao.insert(
            BackupLogEventEntity(
                timestamp = 300,
                success = false,
                message = "newest failure",
                cleanupFailed = false,
            )
        )
        dao.insert(
            BackupLogEventEntity(
                timestamp = 200,
                success = true,
                technicalDetail = "middle success",
                cleanupFailed = false,
            )
        )

        assertEquals(
            BackupLogEventEntity(
                id = 3,
                timestamp = 200,
                success = true,
                technicalDetail = "middle success",
                cleanupFailed = false,
            ),
            dao.observeNewestSuccessfulEvent().first(),
        )
    }

    @Test
    fun observeNewestSuccessfulEventReturnsNullWhenOnlyFailuresExist() = runBlocking {
        dao.insert(
            BackupLogEventEntity(
                timestamp = 100,
                success = false,
                technicalDetail = "failure",
                cleanupFailed = false,
            )
        )

        assertEquals(null, dao.observeNewestSuccessfulEvent().first())
    }

    @Test
    fun insertRoundTripsTargetAndSuccessRowsCarryNoDiagnostics() = runBlocking {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        dao.insert(
            BackupLogEventEntity(
                timestamp = 100,
                success = true,
                directoryUri = treeUri,
                fileName = "dayfile_2026_10_28.db",
                cleanupFailed = false,
            )
        )
        dao.insert(
            BackupLogEventEntity(
                timestamp = 200,
                success = false,
                directoryUri = treeUri,
                fileName = "dayfile_2026_10_28.db",
                message = "An error occurred while backing up.",
                technicalDetail = "SecurityException: permission denied",
                cleanupFailed = true,
            )
        )

        assertEquals(
            listOf(
                BackupLogEventEntity(
                    id = 2,
                    timestamp = 200,
                    success = false,
                    directoryUri = treeUri,
                    fileName = "dayfile_2026_10_28.db",
                    message = "An error occurred while backing up.",
                    technicalDetail = "SecurityException: permission denied",
                    cleanupFailed = true,
                ),
                BackupLogEventEntity(
                    id = 1,
                    timestamp = 100,
                    success = true,
                    directoryUri = treeUri,
                    fileName = "dayfile_2026_10_28.db",
                    cleanupFailed = false,
                ),
            ),
            dao.observeAllEvents().first(),
        )
    }

    @Test
    fun observeAllEventsOrdersReverseChronologically() = runBlocking {
        dao.insert(
            BackupLogEventEntity(
                timestamp = 100,
                success = true,
                technicalDetail = "a",
                cleanupFailed = false,
            )
        )
        dao.insert(
            BackupLogEventEntity(
                timestamp = 300,
                success = false,
                technicalDetail = "c",
                cleanupFailed = false,
            )
        )
        dao.insert(
            BackupLogEventEntity(
                timestamp = 200,
                success = true,
                technicalDetail = "b",
                cleanupFailed = false,
            )
        )

        assertEquals(
            listOf("c", "b", "a"),
            dao.observeAllEvents().first().map { it.technicalDetail },
        )
    }
}
