package app.zornslemma.dayfile.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/**
 * A one-shot error dialog: the localized sentence as the primary text, with the technical detail
 * (an exception's verbatim text, a factual fragment, or a localized fact the user can act on) shown
 * beneath it. These paths have no log row to defer to, so the detail must be shown here rather than
 * forced into logcat (October 2026; see docs/BACKUP_V2_NOTES.md).
 */
@Composable
fun ErrorDialog(
    @StringRes titleResId: Int,
    @StringRes messageResId: Int,
    technicalDetail: String?,
    onDismiss: () -> Unit,
    formatArgs: List<Any> = emptyList(),
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(titleResId)) },
        text = {
            Column {
                Text(
                    text =
                        if (formatArgs.isEmpty()) {
                            stringResource(messageResId)
                        } else {
                            stringResource(messageResId, *formatArgs.toTypedArray())
                        },
                    style = MaterialTheme.typography.titleMedium,
                )
                technicalDetail?.takeIf { it.isNotBlank() }?.let { TechnicalDetailLine(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
        },
    )
}
