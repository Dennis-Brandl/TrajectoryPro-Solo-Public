// Port of MissionCommander src/components/schedules/ValueSourceField.tsx (Copyright 2026 Dennis L. Brandl, Apache
// License 2.0): one starting parameter's value, a source selector and the field that source needs (spec §5.6).

package com.trajectorypro.solo.schedule.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.scheduling.definition.OccurrenceKind
import com.trajectorypro.solo.scheduling.definition.ValueSource

/** What "From triggering run" can read: the parent's starting value ids and output ids. */
data class TriggerChoices(val inputs: List<String>, val outputs: List<String>)

/** A text field's trailing voice button (Plan 5's VoiceButton), given the field's text and its setter. */
typealias VoiceSlot = @Composable (current: String, set: (String) -> Unit) -> Unit

private fun kindOf(s: ValueSource?): String = when (s) {
    null, is ValueSource.Fixed -> "value"
    is ValueSource.Template -> "template"
    is ValueSource.Trigger -> "trigger"
    is ValueSource.Occurrence -> s.kind.wire
}

private fun fallbackOf(s: ValueSource?): String? = when (s) {
    is ValueSource.Trigger -> s.fallback
    is ValueSource.Occurrence -> s.fallback
    is ValueSource.Template -> s.fallback
    else -> null
}

private fun ValueSource.withFallback(f: String?): ValueSource = when (this) {
    is ValueSource.Trigger -> copy(fallback = f)
    is ValueSource.Occurrence -> copy(fallback = f)
    is ValueSource.Template -> copy(fallback = f)
    is ValueSource.Fixed -> this
}

/**
 * [itemKey] names the item for the tags (`param-source:{key}:{id}` …). [defaultValue] is the workflow's literal
 * default, offered when the source goes back to Fixed value. [parent] is null on a start-list item, which has no
 * triggering run. [notAParameter]: the workflow has no such parameter (it was removed, or the workflow changed).
 */
@Composable
fun ValueSourceField(
    itemKey: String,
    id: String,
    source: ValueSource?,
    parent: TriggerChoices?,
    onChange: (ValueSource) -> Unit,
    defaultValue: String = "",
    placeholder: String? = null,
    notAParameter: Boolean = false,
    problem: String? = null,
    onRemove: (() -> Unit)? = null,
    voice: VoiceSlot? = null,
) {
    val tag = "$itemKey:$id"
    val kind = kindOf(source)
    val kinds = ScheduleCopy.KIND_LABEL.filter { (k, _) -> k != "trigger" || parent != null }

    fun pickKind(k: String) {
        if (k == kind) return
        when (k) {
            "value" -> onChange(ValueSource.Fixed(defaultValue))
            "trigger" -> onChange(ValueSource.Trigger(output = false, name = "", fallback = null))
            "template" -> onChange(ValueSource.Template("", null))
            else -> onChange(ValueSource.Occurrence(OccurrenceKind.ofWire(k)!!, null))
        }
    }
    val fallback = fallbackOf(source).orEmpty()

    Surface(
        shape = MaterialTheme.shapes.small, tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().testTag("param:$tag"),
    ) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(id, fontWeight = FontWeight.Medium)
            ChoiceField(
                ScheduleCopy.sourceFor(id), kind, kinds.map { (k, l) -> Choice(k, l) }, onPick = ::pickKind, tag = "param-source:$tag",
            )
            when (source) {
                null, is ValueSource.Fixed -> {
                    val text = (source as? ValueSource.Fixed)?.value.orEmpty()
                    TextInput(
                        text, { onChange(ValueSource.Fixed(it)) }, ScheduleCopy.valueFor(id), "param-value:$tag",
                        Modifier.fillMaxWidth(), placeholder = placeholder,
                        trailing = voice?.let { v -> { v(text) { onChange(ValueSource.Fixed(it)) } } },
                    )
                }
                is ValueSource.Trigger -> if (parent != null) TriggerChooser(tag, id, source, parent, fallback, onChange)
                is ValueSource.Template -> TextInput(
                    source.template, { onChange(ValueSource.Template(it, fallback.ifEmpty { null })) },
                    ScheduleCopy.templateFor(id), "param-template:$tag", Modifier.fillMaxWidth(), placeholder = ScheduleCopy.TEMPLATE_PLACEHOLDER,
                )
                is ValueSource.Occurrence -> Unit
            }
            if (source != null && source !is ValueSource.Fixed) {
                TextInput(
                    fallback, { onChange(source.withFallback(it.ifEmpty { null })) }, ScheduleCopy.fallbackFor(id), "param-fallback:$tag",
                    Modifier.fillMaxWidth(), placeholder = ScheduleCopy.FALLBACK_PLACEHOLDER,
                )
            }
            if (onRemove != null) {
                OutlinedButton(
                    onClick = onRemove,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = ScheduleCopy.removeValueFor(id) }.testTag("param-remove:$tag"),
                ) { Text(ScheduleCopy.REMOVE) }
            }
            if (notAParameter) Text(ScheduleCopy.NOT_A_PARAMETER, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
            if (problem != null) Text(problem, Modifier.testTag("problem-param:$tag"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun TriggerChooser(tag: String, id: String, source: ValueSource.Trigger, parent: TriggerChoices, fallback: String, onChange: (ValueSource) -> Unit) {
    val from = if (source.output) "trigger.output" else "trigger.input"
    val value = if (source.name != "") "$from:${source.name}" else ""
    fun lost(output: Boolean) = source.output == output && source.name != "" && source.name !in (if (output) parent.outputs else parent.inputs)
    val choices = buildList {
        add(Choice("h:in", ScheduleCopy.STARTING_VALUES_GROUP, header = true))
        parent.inputs.forEach { add(Choice("trigger.input:$it", it)) }
        if (lost(false)) add(Choice(value, ScheduleCopy.versionNotFound(source.name)))
        add(Choice("h:out", ScheduleCopy.OUTPUTS_GROUP, header = true))
        parent.outputs.forEach { add(Choice("trigger.output:$it", it)) }
        if (lost(true)) add(Choice(value, ScheduleCopy.versionNotFound(source.name)))
    }
    ChoiceField(
        ScheduleCopy.triggerValueFor(id), value, choices, tag = "param-trigger:$tag", placeholder = ScheduleCopy.CHOOSE_VALUE,
        onPick = { v ->
            val f = v.substringBefore(':')
            val name = v.substringAfter(':')
            if (f == "trigger.input" || f == "trigger.output") {
                onChange(ValueSource.Trigger(output = f == "trigger.output", name = name, fallback = fallback.ifEmpty { null }))
            }
        },
    )
}
