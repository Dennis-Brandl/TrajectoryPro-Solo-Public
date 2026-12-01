package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.layout.resolveSize
import com.trajectorypro.solo.formkit.model.SizeAt
import com.trajectorypro.solo.formkit.model.TextInputBlock
import com.trajectorypro.solo.formkit.model.TextInputMode
import com.trajectorypro.solo.formkit.model.TextareaBlock
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.NumberText
import com.trajectorypro.solo.formkit.ui.BlockSizing
import com.trajectorypro.solo.formkit.ui.FormMetrics
import com.trajectorypro.solo.formkit.ui.LocalFormEnv
import com.trajectorypro.solo.formkit.ui.sp

internal const val NUMBER_ERROR = "Enter a number"
internal const val SHOW_PASSWORD = "Show password"
internal const val HIDE_PASSWORD = "Hide password"
internal const val CHANGE_SIGN = "Change sign"

private fun icon(name: String, path: String): ImageVector = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.Black)).build()

/** Material "visibility" / "visibility_off" (the form module carries no icon library). */
private val EYE = icon(
    "Visibility",
    "M12,4.5C7,4.5 2.73,7.61 1,12c1.73,4.39 6,7.5 11,7.5s9.27,-3.11 11,-7.5c-1.73,-4.39 -6,-7.5 -11,-7.5zM12,17c-2.76,0 -5,-2.24 -5,-5s2.24,-5 5,-5 5,2.24 5,5 -2.24,5 -5,5zM12,9c-1.66,0 -3,1.34 -3,3s1.34,3 3,3 3,-1.34 3,-3 -1.34,-3 -3,-3z",
)
private val EYE_OFF = icon(
    "VisibilityOff",
    "M12,7c2.76,0 5,2.24 5,5 0,0.65 -0.13,1.26 -0.36,1.83l2.92,2.92c1.51,-1.26 2.7,-2.89 3.43,-4.75 -1.73,-4.39 -6,-7.5 -11,-7.5 -1.4,0 -2.74,0.25 -3.98,0.7l2.16,2.16C10.74,7.13 11.35,7 12,7zM2,4.27l2.28,2.28 0.46,0.46C3.08,8.3 1.78,10.02 1,12c1.73,4.39 6,7.5 11,7.5 1.55,0 3.03,-0.3 4.38,-0.84l0.42,0.42L19.73,22 21,20.73 3.27,3 2,4.27zM7.53,9.8l1.55,1.55c-0.05,0.21 -0.08,0.43 -0.08,0.65 0,1.66 1.34,3 3,3 0.22,0 0.44,-0.03 0.65,-0.08l1.55,1.55c-0.67,0.33 -1.41,0.53 -2.2,0.53 -2.76,0 -5,-2.24 -5,-5 0,-0.79 0.2,-1.53 0.53,-2.2zM11.84,9.02l3.15,3.15 0.02,-0.16c0,-1.66 -1.34,-3 -3,-3l-0.17,0.01z",
)

/** The sign a ± tap gives: a leading minus added or removed (after a trim of leading blanks). */
internal fun toggleSign(text: String): String {
    val t = text.trimStart()
    return if (t.startsWith("-")) t.substring(1) else "-$t"
}

/** The FormKit control look (spec R.2): 1 dp border, 6 dp radius, 8/12 dp padding, 44 dp tall, 2 dp accent focus ring. */
@Composable
internal fun ControlFrame(
    focused: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = LocalFormEnv.current.colors
    val shape = RoundedCornerShape(FormMetrics.ControlRadius)
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = FormMetrics.TouchTarget)
            .background(colors.surface, shape)
            .border(1.dp, colors.border, shape)
            .then(if (focused) Modifier.border(2.dp, colors.accent, shape) else Modifier)
            .padding(horizontal = FormMetrics.ControlPaddingX, vertical = FormMetrics.ControlPaddingY),
        contentAlignment = Alignment.CenterStart,
        content = content,
    )
}

/**
 * `maxWidth` of the block's content (spec L.5a): the content fills `min(cell, maxWidth)` at the start of its
 * cell. The cell hands a tight width
 * down, which `widthIn` alone could not shrink: `wrapContentWidth` relaxes the minimum first, then
 * `fillMaxWidth` fills the capped width, so callers need no `fillMaxWidth` of their own after it.
 */
internal fun Modifier.capWidth(sizing: BlockSizing): Modifier =
    if (sizing.maxWidth != null) wrapContentWidth(Alignment.Start).widthIn(max = sizing.maxWidth).fillMaxWidth() else this

/** `maxWidth` for content that keeps its own width (a button): it only limits, it does not fill. */
internal fun Modifier.limitWidth(sizing: BlockSizing): Modifier =
    if (sizing.maxWidth != null) widthIn(max = sizing.maxWidth) else this

internal fun Modifier.floor(sizing: BlockSizing): Modifier =
    if (sizing.minHeight != null) heightIn(min = sizing.minHeight) else this

/** The control's accessibility: label (+ `, required`), and the number error (spec R.13). */
private fun Modifier.controlSemantics(label: String?, required: Boolean?, errorText: String? = null): Modifier =
    semantics {
        controlDescription(label, required)?.let { contentDescription = it }
        if (errorText != null) error(errorText)
    }

@Composable
private fun fieldStyle(size: TypeToken?, sizeAt: SizeAt?): TextStyle {
    val env = LocalFormEnv.current
    return env.bodyStyle.copy(fontSize = resolveSize(size, sizeAt, env.tier, TypeToken.MD).sp())
}

@Composable
internal fun TextInputBlockView(block: TextInputBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val values by env.state.values.collectAsState()
    val value = (values[block.fieldName] as? FieldValue.Text)?.v ?: ""
    val mode = block.inputMode ?: TextInputMode.TEXT
    val style = fieldStyle(block.size, block.sizeAt)
    var focused by remember { mutableStateOf(false) }
    // D10: while the field has focus, text that can still become a number ("-", "-1.", ".") shows no error yet.
    val numberError = mode == TextInputMode.NUMBER && NumberText.showsError(value) && !(focused && NumberText.isPartial(value))
    val edit = { v: String -> env.state.edit(block.fieldName, FieldValue.Text(v)) }
    // The voice slot's insert goes through the keyboard's edit filter (ruling R4).
    val insert = { text: String ->
        val previous = (env.state.values.value[block.fieldName] as? FieldValue.Text)?.v ?: ""
        if (mode == TextInputMode.NUMBER) {
            val accepted = NumberText.acceptEdit(previous, previous + text)
            if (accepted != previous) edit(accepted)
        } else {
            edit(previous + text)
        }
    }

    Column(
        Modifier.fillMaxWidth().capWidth(sizing).floor(sizing).testTag("content:${block.id}"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FieldLabel(block.label, block.required)
        if (mode == TextInputMode.DROPDOWN) {
            DropdownControl(block, value, style, edit)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    if (mode == TextInputMode.COMBOBOX) {
                        ComboboxControl(block, value, style, edit)
                    } else {
                        SimpleControl(block, mode, value, style, numberError, edit, focused) { focused = it }
                    }
                }
                env.host.fieldTrailing?.invoke(block.fieldName, insert)
            }
        }
        if (numberError) {
            Text(NUMBER_ERROR, style = env.bodyStyle.copy(fontSize = TypeToken.SM.sp(), color = env.colors.danger))
        }
    }
}

/** The editable control for text, password, phone and number. */
@Composable
private fun SimpleControl(
    block: TextInputBlock,
    mode: TextInputMode,
    value: String,
    style: TextStyle,
    numberError: Boolean,
    edit: (String) -> Unit,
    focused: Boolean,
    onFocus: (Boolean) -> Unit,
) {
    val env = LocalFormEnv.current
    var passwordShown by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    // The field keeps its own selection so a refused edit can leave the caret where it was.
    var field by remember { mutableStateOf(TextFieldValue(value)) }
    if (field.text != value) field = TextFieldValue(value, TextRange(value.length)) // changed from outside (voice, host)
    ControlFrame(focused) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            BasicTextField(
                value = field,
                onValueChange = { proposed ->
                    if (mode == TextInputMode.NUMBER) {
                        // D6 + R.3.1: commas become points, and an edit that could never become a number is refused.
                        val accepted = NumberText.acceptEdit(value, proposed.text)
                        val refused = accepted == value && proposed.text.replace(',', '.') != value
                        if (!refused) {
                            if (accepted != value) edit(accepted)
                            field = proposed.copy(text = accepted)
                        } // refused: previous text and selection stay
                    } else {
                        if (proposed.text != value) edit(proposed.text)
                        field = proposed
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focus)
                    .onFocusChanged { onFocus(it.isFocused) }
                    .testTag("control:${block.id}")
                    .controlSemantics(block.label, block.required, if (numberError) NUMBER_ERROR else null),
                textStyle = style,
                cursorBrush = SolidColor(env.colors.accent),
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = when (mode) {
                        TextInputMode.PHONE -> KeyboardType.Phone
                        TextInputMode.NUMBER -> KeyboardType.Decimal
                        TextInputMode.PASSWORD -> KeyboardType.Password
                        else -> KeyboardType.Text
                    },
                ),
                visualTransformation = if (mode == TextInputMode.PASSWORD && !passwordShown) PasswordVisualTransformation() else VisualTransformation.None,
                decorationBox = { inner -> Placeholdered(value, block.placeholder, style) { inner() } },
            )
            // D10: some keyboards (Samsung) offer no minus key on a number pad; the ± button gives one.
            if (mode == TextInputMode.NUMBER) {
                FieldButton("sign:${block.id}", CHANGE_SIGN, onClick = {
                    val next = toggleSign(value)
                    edit(next)
                    field = TextFieldValue(next, TextRange(next.length))
                    focus.requestFocus() // keep typing the number after the sign
                }) { Text("±", style = style.copy(color = env.colors.textMuted)) }
            }
            // D11: a password field can show what was typed.
            if (mode == TextInputMode.PASSWORD) {
                FieldButton("reveal:${block.id}", if (passwordShown) HIDE_PASSWORD else SHOW_PASSWORD, onClick = { passwordShown = !passwordShown }) {
                    Icon(if (passwordShown) EYE_OFF else EYE, contentDescription = null, tint = env.colors.textMuted, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

/** A small button inside a control's frame (the frame keeps its 44 dp height). */
@Composable
private fun FieldButton(tag: String, description: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier
            .size(28.dp)
            .clickable(onClick = onClick)
            .testTag(tag)
            .semantics(mergeDescendants = true) { contentDescription = description; role = Role.Button },
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun Placeholdered(value: String, placeholder: String?, style: TextStyle, inner: @Composable () -> Unit) {
    Box {
        if (value.isEmpty() && !placeholder.isNullOrEmpty()) {
            Text(placeholder, style = style.copy(color = LocalFormEnv.current.colors.textMuted))
        }
        inner()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DropdownControl(block: TextInputBlock, value: String, style: TextStyle, edit: (String) -> Unit) {
    val env = LocalFormEnv.current
    var expanded by remember { mutableStateOf(false) }
    val items = block.listItems ?: emptyList()
    val first = block.placeholder ?: "Select..."
    // The first entry has an empty value; it is also what a value matching no option shows.
    val entries = listOf("" to first) + items.map { it.value to it.label }
    val shown = items.firstOrNull { it.value == value }?.label ?: first
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        ControlFrame(
            expanded,
            Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .testTag("control:${block.id}")
                .controlSemantics(block.label, block.required)
                .semantics { role = Role.DropdownList },
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    shown,
                    style = style.copy(color = if (items.any { it.value == value }) env.colors.text else env.colors.textMuted),
                    modifier = Modifier.weight(1f),
                )
                Text("▾", style = style.copy(color = env.colors.textMuted), modifier = Modifier.clearAndSetSemantics { })
            }
        }
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, containerColor = env.colors.surface) {
            for ((v, label) in entries) {
                DropdownMenuItem(
                    text = { Text(label, style = style) },
                    onClick = { edit(v); expanded = false },
                    colors = MenuDefaults.itemColors(textColor = env.colors.text),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ComboboxControl(block: TextInputBlock, value: String, style: TextStyle, edit: (String) -> Unit) {
    val env = LocalFormEnv.current
    var expanded by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    // Typed text filters by label or value, case-insensitive; all items when empty.
    val matches = (block.listItems ?: emptyList()).filter {
        value.isEmpty() || it.label.contains(value, ignoreCase = true) || it.value.contains(value, ignoreCase = true)
    }
    val open = expanded && matches.isNotEmpty()
    ExposedDropdownMenuBox(expanded = open, onExpandedChange = { expanded = it }) {
        ControlFrame(focused) {
            BasicTextField(
                value = value,
                onValueChange = { edit(it); expanded = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable)
                    .onFocusChanged { focused = it.isFocused }
                    .testTag("control:${block.id}")
                    .controlSemantics(block.label, block.required),
                textStyle = style,
                cursorBrush = SolidColor(env.colors.accent),
                singleLine = true,
                decorationBox = { inner -> Placeholdered(value, block.placeholder, style) { inner() } },
            )
        }
        ExposedDropdownMenu(expanded = open, onDismissRequest = { expanded = false }, containerColor = env.colors.surface) {
            for (o in matches) {
                DropdownMenuItem(
                    text = { Text(o.label, style = style) },
                    onClick = { edit(o.value); expanded = false },
                    colors = MenuDefaults.itemColors(textColor = env.colors.text),
                )
            }
        }
    }
}

@Composable
internal fun TextareaBlockView(block: TextareaBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val values by env.state.values.collectAsState()
    val value = (values[block.fieldName] as? FieldValue.Text)?.v ?: ""
    val style = fieldStyle(block.size, block.sizeAt)
    val rows = (block.rows ?: 4).coerceAtLeast(1)
    var focused by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().capWidth(sizing).testTag("content:${block.id}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FieldLabel(block.label, block.required)
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // A textarea shows `rows` lines and grows to minHeight when the block sets one.
            ControlFrame(focused, Modifier.weight(1f).floor(sizing)) {
                BasicTextField(
                    value = value,
                    onValueChange = { env.state.edit(block.fieldName, FieldValue.Text(it)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused }
                        .testTag("control:${block.id}")
                        .controlSemantics(block.label, block.required),
                    textStyle = style,
                    cursorBrush = SolidColor(env.colors.accent),
                    minLines = rows,
                    maxLines = rows,
                    decorationBox = { inner -> Placeholdered(value, block.placeholder, style) { inner() } },
                )
            }
            env.host.fieldTrailing?.invoke(block.fieldName) { text ->
                val previous = (env.state.values.value[block.fieldName] as? FieldValue.Text)?.v ?: ""
                env.state.edit(block.fieldName, FieldValue.Text(previous + text))
            }
        }
    }
}
