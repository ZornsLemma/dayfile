package app.zornslemma.dayfile.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

// Companion to BackupLogEventDaoTest for the phase-4 tracked-backup-files registry. Room
// validates every query against the schema at compile time, so these tests pin only what the
// design depends on (docs/BACKUP_V2_NOTES.md, "The tracked-backup-files table"): the upsert
// updates on an already-tracked document URI instead of duplicating it, the drop is scoped to
// the exact document URI, and the tree query returns only the current location's rows - the
// property that makes rows for other trees inert by construction.
class TrackedBackupFileDaoTest {

    private lateinit var db: SystemDatabase
    private lateinit var dao: TrackedBackupFileDao

    @Before
    fun setup() {
        db =
            Room.inMemoryDatabaseBuilder(
                    ApplicationProvider.getApplicationContext(),
                    SystemDatabase::class.java,
                )
                .build()
        dao = db.trackedBackupFileDao()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun upsertUpdatesAnAlreadyTrackedDocumentUri() = runBlocking {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        val documentUri =
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments/document/primary%3ADocuments%2Fdayfile_2026_11_08.db"
        dao.upsert(
            TrackedBackupFileEntity(
                treeUri = treeUri,
                documentUri = documentUri,
                fileName = "dayfile_2026_11_08.db",
                createdAt = 100,
            )
        )
        // Same path-derived URI after the file was deleted and the day re-backed-up: the row
        // updates rather than adding a duplicate (the self-healing case).
        dao.upsert(
            TrackedBackupFileEntity(
                treeUri = treeUri,
                documentUri = documentUri,
                fileName = "dayfile_2026_11_08 (1).db",
                createdAt = 200,
            )
        )

        assertEquals(
            listOf(
                TrackedBackupFileEntity(
                    treeUri = treeUri,
                    documentUri = documentUri,
                    fileName = "dayfile_2026_11_08 (1).db",
                    createdAt = 200,
                )
            ),
            dao.rowsForTreeUri(treeUri),
        )
    }

    @Test
    fun dropRemovesOnlyTheExactDocumentUri() = runBlocking {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        val first =
            TrackedBackupFileEntity(
                treeUri = treeUri,
                documentUri = "$treeUri/document/primary%3ADocuments%2Fdayfile_2026_11_07.db",
                fileName = "dayfile_2026_11_07.db",
                createdAt = 100,
            )
        val second =
            TrackedBackupFileEntity(
                treeUri = treeUri,
                documentUri = "$treeUri/document/primary%3ADocuments%2Fdayfile_2026_11_08.db",
                fileName = "dayfile_2026_11_08.db",
                createdAt = 200,
            )
        dao.upsert(first)
        dao.upsert(second)

        dao.drop(first.documentUri)
        dao.drop("no such document") // Absent URI: a no-op, like the row already being gone.

        assertEquals(listOf(second), dao.rowsForTreeUri(treeUri))
    }

    @Test
    fun rowsForTreeUriReturnsOnlyThatTreesRows() = runBlocking {
        val currentTree = "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        val otherTree = "content://com.android.externalstorage.documents/tree/primary%3AOldBackups"
        val currentTreeRow =
            TrackedBackupFileEntity(
                treeUri = currentTree,
                documentUri = "$currentTree/document/primary%3ADocuments%2Fdayfile_2026_11_08.db",
                fileName = "dayfile_2026_11_08.db",
                createdAt = 200,
            )
        val otherTreeRow =
            TrackedBackupFileEntity(
                treeUri = otherTree,
                documentUri = "$otherTree/document/primary%3AOldBackups%2Fdayfile_2026_10_31.db",
                fileName = "dayfile_2026_10_31.db",
                createdAt = 100,
            )
        dao.upsert(currentTreeRow)
        dao.upsert(otherTreeRow)

        assertEquals(listOf(currentTreeRow), dao.rowsForTreeUri(currentTree))
        assertEquals(listOf(otherTreeRow), dao.rowsForTreeUri(otherTree))
    }
}
