package app.zornslemma.dayfile.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * The technical detail line of an error dialog: the specific fact behind the failure (an
 * exception's verbatim text, a factual fragment, or a localized fact the user can act on) shown
 * beneath the coarse localized sentence. Used only where the failure is shown in a one-shot dialog
 * (see [ErrorDialog]) - there is no log row to defer to, and the detail must not be forced into
 * logcat (October 2026; see docs/BACKUP_V2_NOTES.md). Deliberately visually subordinate to the
 * localized sentence.
 */
@Composable
fun TechnicalDetailLine(detail: String) {
    Text(
        text = detail,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp),
    )
}
