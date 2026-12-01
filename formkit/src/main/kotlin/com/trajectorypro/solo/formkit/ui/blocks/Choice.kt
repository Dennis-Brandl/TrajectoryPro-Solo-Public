package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.layout.resolveSize
import com.trajectorypro.solo.formkit.model.CheckboxBlock
import com.trajectorypro.solo.formkit.model.RadioBlock
import com.trajectorypro.solo.formkit.model.SizeAt
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.toggleChoice
import com.trajectorypro.solo.formkit.ui.BlockSizing
import com.trajectorypro.solo.formkit.ui.FormMetrics
import com.trajectorypro.solo.formkit.ui.LocalFormEnv
import com.trajectorypro.solo.formkit.ui.sp

private val MarkSize = 20.dp

/** Option labels use the block size, default `sm` (spec R.5); the group label stays `sm`. */
@Composable
private fun optionStyle(size: TypeToken?, sizeAt: SizeAt?): TextStyle {
    val env = LocalFormEnv.current
    return env.bodyStyle.copy(fontSize = resolveSize(size, sizeAt, env.tier, TypeToken.SM).sp())
}

@Composable
internal fun CheckboxBlockView(block: CheckboxBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val values by env.state.values.collectAsState()
    // A value that is not an array reads as nothing ticked.
    val selected = (values[block.fieldName] as? FieldValue.Choices)?.v ?: emptyList()
    val style = optionStyle(block.size, block.sizeAt)
    GroupFrame(block.label, block.required, sizing, radio = false) {
        block.options.forEachIndexed { i, option ->
            val checked = option.value in selected
            OptionRow(
                Modifier
                    .testTag("option:${block.id}:$i")
                    .toggleable(
                        value = checked,
                        role = Role.Checkbox,
                        onValueChange = {
                            val next = toggleChoice(block.options, selected, option.value, it)
                            env.state.edit(block.fieldName, FieldValue.Choices(next))
                        },
                    ),
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = null,
                    colors = CheckboxDefaults.colors(
                        checkedColor = env.colors.accent,
                        uncheckedColor = env.colors.border,
                        checkmarkColor = env.colors.accentText,
                    ),
                )
                Text(option.label, style = style)
            }
        }
    }
}

@Composable
internal fun RadioBlockView(block: RadioBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val values by env.state.values.collectAsState()
    // A value that is not a string reads as nothing chosen; duplicate option values all show selected.
    val chosen = (values[block.fieldName] as? FieldValue.Text)?.v
    val style = optionStyle(block.size, block.sizeAt)
    GroupFrame(block.label, block.required, sizing, radio = true) {
        block.options.forEachIndexed { i, option ->
            val selected = chosen != null && chosen == option.value
            OptionRow(
                Modifier
                    .testTag("option:${block.id}:$i")
                    .selectable(
                        selected = selected,
                        role = Role.RadioButton,
                        onClick = { env.state.edit(block.fieldName, FieldValue.Text(option.value)) },
                    ),
            ) {
                RadioMark(selected)
                Text(option.label, style = style)
            }
        }
    }
}

@Composable
private fun GroupFrame(
    label: String?,
    required: Boolean?,
    sizing: BlockSizing,
    radio: Boolean,
    content: @Composable () -> Unit,
) {
    var m = Modifier.fillMaxWidth().capWidth(sizing)
    if (sizing.minHeight != null) m = m.heightIn(min = sizing.minHeight)
    if (radio) m = m.selectableGroup()
    Column(
        m.semantics { groupDescription(label, required)?.let { contentDescription = it } },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FieldLabel(label, required)
        content()
    }
}

@Composable
private fun OptionRow(modifier: Modifier, content: @Composable () -> Unit) {
    Row(
        modifier.fillMaxWidth().heightIn(min = FormMetrics.TouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

/** A 20 dp radio mark in `accent`. */
@Composable
private fun RadioMark(selected: Boolean) {
    val colors = LocalFormEnv.current.colors
    Canvas(Modifier.size(MarkSize)) {
        val ring = 2.dp.toPx()
        drawCircle(if (selected) colors.accent else colors.border, radius = size.minDimension / 2 - ring / 2, style = Stroke(ring))
        if (selected) drawCircle(colors.accent, radius = size.minDimension / 4)
    }
}
