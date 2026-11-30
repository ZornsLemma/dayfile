package app.zornslemma.dayfile.ui

import androidx.annotation.StringRes

/**
 * The outcome of a one-shot file operation (backup, restore, export, clear history), exposed by a
 * ViewModel and consumed by its screen. ViewModel-owned rather than remember/rememberSaveable
 * because the work dies with the process: a saved "in progress" flag would revive into a dialog
 * with no work behind it.
 */
sealed interface FileOpState {
    object Idle : FileOpState

    data class Success(@StringRes val messageResId: Int) : FileOpState

    data class Error(
        @StringRes val titleResId: Int,
        @StringRes val messageResId: Int,
        val formatArgs: List<Any> = emptyList(),
        // The failure's technical diagnostic, shown beneath the localized sentence in the
        // error dialog (see RestoreState.Error for the reasoning).
        val technicalDetail: String? = null,
    ) : FileOpState
}
