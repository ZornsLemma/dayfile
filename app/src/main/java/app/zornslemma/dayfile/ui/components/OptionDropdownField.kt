package app.zornslemma.dayfile.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

/**
 * A read-only TextField inside an ExposedDropdownMenuBox (the documented M3 exposed-dropdown
 * pattern) presenting a fixed set of integer options - the shape shared by the backup schedule
 * dialog's two dropdowns and the history-retention dialog. A null selectedOption renders an empty
 * field (no option preselected). The label is optional: a multi-field dialog needs floating labels
 * to tell its fields apart, while elsewhere the surrounding title may suffice.
 *
 * When a testTag is supplied, each menu item also carries it with a "/menu_item" suffix. Option
 * labels come from a shared duration vocabulary ("1 week", ...) that also appears in settings-tile
 * subtitles, so tests must address menu items by tag rather than text alone to stay unambiguous.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OptionDropdownField(
    options: List<Int>,
    selectedOption: Int?,
    optionLabel: @Composable (Int) -> String,
    onOptionSelected: (Int) -> Unit,
    label: String? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    testTag: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { if (enabled) expanded = it }) {
        TextField(
            value = selectedOption?.let { optionLabel(it) } ?: "",
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            label = label?.let { labelText -> { Text(labelText) } },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier =
                modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                MyDropdownMenuItem(
                    text = { Text(optionLabel(option)) },
                    onClick = {
                        onOptionSelected(option)
                        expanded = false
                    },
                    modifier =
                        if (testTag != null) {
                            Modifier.testTag("$testTag/menu_item")
                        } else {
                            Modifier
                        },
                )
            }
        }
    }
}
