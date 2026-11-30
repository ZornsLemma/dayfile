package app.zornslemma.dayfile.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.zornslemma.dayfile.data.BackupLogEventDao
import app.zornslemma.dayfile.data.BackupLogEventEntity
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

/**
 * Presents the automated-backup event log: one row per automatic backup attempt, newest first. The
 * ViewModel is a thin pass-through over the DAO's reverse-chronological flow; the stored stored
 * message and technicalDetail stay raw here and are rendered verbatim by the screen (the localized
 * sentence already carries the write-time locale).
 */
class BackupLogViewModel(backupLogEventDao: BackupLogEventDao) : ViewModel() {

    val events: StateFlow<List<BackupLogEventEntity>> =
        backupLogEventDao
            .observeAllEvents()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList(),
            )
}

class BackupLogViewModelFactory(private val backupLogEventDao: BackupLogEventDao) :
    ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(BackupLogViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return BackupLogViewModel(backupLogEventDao) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
