// Port of MissionCommander src/components/schedules/form-controls.tsx (Copyright 2026 Dennis L. Brandl, Apache
// License 2.0): the small controls the Master Schedule editor shares, as phone controls (48 dp rows). The
// reference's native <select> is [ChoiceField], a button with a menu.

package com.trajectorypro.solo.schedule.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/** A single-line text field with its label; [trailing] is where a voice button goes. */
@Composable
fun TextInput(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    tag: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    keyboard: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true, enabled = enabled,
        placeholder = placeholder?.let { { Text(it) } }, trailingIcon = trailing,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = modifier.testTag(tag),
    )
}

/**
 * A whole-number field that lets the box be empty while typing; it reports only valid numbers. When it
 * loses focus holding an empty or out-of-range entry it shows the stored [value] again, so what is shown
 * is always what will be saved (final review minor).
 */
@Composable
fun NumField(value: Int, onChange: (Int) -> Unit, label: String, tag: String, min: Int = 1, max: Int? = null, enabled: Boolean = true) {
    var text by rememberSaveable { mutableStateOf(value.toString()) }
    LaunchedEffect(value) { if (text.toIntOrNull() != value) text = value.toString() }
    val valid = { t: String -> t.toIntOrNull()?.let { n -> n >= min && (max == null || n <= max) } == true }
    TextInput(
        text,
        onChange = { t ->
            text = t
            if (valid(t)) onChange(t.toInt())
        },
        label = label, tag = tag, keyboard = KeyboardType.Number, enabled = enabled,
        modifier = Modifier.widthIn(min = 96.dp, max = 160.dp).onFocusChanged { if (!it.isFocused && !valid(text)) text = value.toString() },
    )
}

/** A radio with its label beside it; [content] (a field the choice needs) follows the row. */
@Composable
fun RadioRow(label: String, selected: Boolean, onSelect: () -> Unit, tag: String, content: (@Composable () -> Unit)? = null) {
    Column {
        Row(
            Modifier.heightIn(min = 48.dp).selectable(selected, onClick = onSelect, role = Role.RadioButton).testTag(tag),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null)
            Text(label, Modifier.padding(start = 8.dp, end = 8.dp))
        }
        content?.let { Box(Modifier.padding(start = 40.dp)) { it() } }
    }
}

/** A checkbox with its label beside it. */
@Composable
fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, tag: String, enabled: Boolean = true) {
    Row(
        Modifier.heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, Modifier.padding(start = 4.dp, end = 12.dp))
    }
}

/** One menu row; a [header] is a group's title (the reference's optgroup label), not choosable. */
data class Choice(val value: String, val label: String, val enabled: Boolean = true, val header: Boolean = false)

/**
 * The reference's native select: a button reading the chosen [Choice]'s label (or [placeholder]) that opens the
 * choices. Each choice is tagged `{tag}:option:{value}`; [label] names the field for a screen reader.
 */
@Composable
fun ChoiceField(
    label: String,
    value: String,
    choices: List<Choice>,
    onPick: (String) -> Unit,
    tag: String,
    enabled: Boolean = true,
    placeholder: String = "",
) {
    var open by remember { mutableStateOf(false) }
    val current = choices.firstOrNull { !it.header && it.value == value }?.label ?: placeholder
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            OutlinedButton(
                onClick = { open = true }, enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "$label: $current" }.testTag(tag),
            ) { Text("$current ▾") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (c in choices) {
                    if (c.header) {
                        Text(
                            c.label, Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text(c.label) }, enabled = c.enabled,
                            onClick = { open = false; if (c.value != value) onPick(c.value) },
                            modifier = Modifier.testTag("$tag:option:${c.value}"),
                        )
                    }
                }
            }
        }
    }
}
