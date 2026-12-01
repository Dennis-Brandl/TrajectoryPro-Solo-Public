// Port of MissionCommander src/components/schedules/ScheduleItemEditor.tsx (Copyright 2026 Dennis L. Brandl, Apache
// License 2.0): one workflow of a Master Schedule, its picker, version, starting values, endings and chain.
//
// Solo: phone cards with Up / Down buttons (no drag handle, no collapse); the picker is a searchable bottom sheet
// over the library's one workflow per lineage (S1), where a Needs-v2 workflow is shown but cannot be chosen; the
// level and item caps say why Add chained workflow is off, in :scheduling's definition messages.

package com.trajectorypro.solo.schedule.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.library.search.fold
import com.trajectorypro.solo.scheduling.definition.DefinitionProblem
import com.trajectorypro.solo.scheduling.definition.ENDINGS
import com.trajectorypro.solo.scheduling.definition.MAX_CHAIN_LEVELS
import com.trajectorypro.solo.scheduling.definition.MAX_SCHEDULE_ITEMS
import com.trajectorypro.solo.scheduling.definition.TOO_DEEP_MESSAGE
import com.trajectorypro.solo.scheduling.definition.TOO_MANY_ITEMS_MESSAGE
import com.trajectorypro.solo.scheduling.definition.ValueSource
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow

/** :scheduling's TOO_DEEP and TOO_MANY_ITEMS messages: why Add is off. */
const val TOO_DEEP_TEXT = TOO_DEEP_MESSAGE
const val TOO_MANY_TEXT = TOO_MANY_ITEMS_MESSAGE

class ItemEditorContext(
    val options: List<CatalogWorkflow>,
    /** Each lineage's stored versions, by oid, once loaded. */
    val versions: Map<String, List<CatalogWorkflow>>,
    val problems: List<DefinitionProblem>,
    val warnings: List<EditorWarning>,
    val totalItems: Int,
    val update: (key: String, fn: (EditorItem) -> EditorItem) -> Unit,
    val remove: (key: String) -> Unit,
    val move: (key: String, delta: Int) -> Unit,
    /** [parentKey] null adds to the start list. */
    val addChild: (parentKey: String?) -> Unit,
    val voice: VoiceSlot?,
)

/** The problems :scheduling named at exactly one of [paths]. */
fun problemsAt(problems: List<DefinitionProblem>, vararg paths: String): List<DefinitionProblem> = problems.filter { it.path in paths }

@Composable
fun ProblemText(problems: List<DefinitionProblem>) {
    for (p in problems) {
        Text(
            p.message, Modifier.testTag("problem:${p.path}"),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** A sibling list. [path] is the parent's path ("" for the start list). */
@Composable
fun ItemList(ctx: ItemEditorContext, items: List<EditorItem>, parent: EditorItem?, path: String, level: Int) {
    if (items.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items.forEachIndexed { n, it ->
            androidx.compose.runtime.key(it.key) {
                ItemCard(ctx, it, n, items.size, if (path == "") "items[$n]" else "$path.chain[$n]", level, parent)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ItemCard(ctx: ItemEditorContext, item: EditorItem, index: Int, count: Int, path: String, level: Int, parent: EditorItem?) {
    val name = item.workflowName.ifEmpty { ScheduleCopy.NOT_CHOSEN }
    val chained = level > 1
    val wf = if (item.workflowName == "") null else representative(ctx.options, item.workflowOid, item.version, ctx.versions)
    val parentWf = parent?.let { representative(ctx.options, it.workflowOid, it.version, ctx.versions) }
    val trigger = parent?.let { TriggerChoices(parentWf?.startingParams.orEmpty().map { p -> p.id }, parentWf?.outputs.orEmpty()) }
    val specIds = wf?.startingParams.orEmpty().map { it.id }.toSet()
    val extras = item.params.keys.filter { it !in specIds }
    val own = ctx.warnings.filter { it.itemKey == item.key }
    val canAddChild = level < MAX_CHAIN_LEVELS && ctx.totalItems < MAX_SCHEDULE_ITEMS
    var picking by rememberSaveable(item.key) { mutableStateOf(false) }

    fun setParam(id: String, src: ValueSource) = ctx.update(item.key) { it.copy(params = LinkedHashMap(it.params).apply { put(id, src) }) }
    fun dropParam(id: String) = ctx.update(item.key) { it.copy(params = it.params - id) }
    fun toggleEnding(e: String, on: Boolean) = ctx.update(item.key) {
        it.copy(triggerOn = if (on) (if (e in it.triggerOn) it.triggerOn else it.triggerOn + e) else it.triggerOn - e)
    }

    Card(Modifier.fillMaxWidth().semantics { contentDescription = ScheduleCopy.workflowItem(name) }.testTag("item:${item.key}")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    item.workflowName.ifEmpty { ScheduleCopy.NEW_WORKFLOW }, Modifier.weight(1f).testTag("item-name:${item.key}"),
                    fontWeight = FontWeight.Medium,
                )
                TextButton(
                    onClick = { ctx.move(item.key, -1) }, enabled = index > 0,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = ScheduleCopy.moveUp(name) }.testTag("item-up:${item.key}"),
                ) { Text("↑") }
                TextButton(
                    onClick = { ctx.move(item.key, 1) }, enabled = index < count - 1,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = ScheduleCopy.moveDown(name) }.testTag("item-down:${item.key}"),
                ) { Text("↓") }
                TextButton(
                    onClick = { ctx.remove(item.key) },
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = ScheduleCopy.removeItem(name) }.testTag("item-remove:${item.key}"),
                ) { Text(ScheduleCopy.REMOVE, color = MaterialTheme.colorScheme.error) }
            }
            ProblemText(problemsAt(ctx.problems, path))

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(ScheduleCopy.WORKFLOW, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(
                    onClick = { picking = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("item-workflow:${item.key}"),
                ) { Text(item.workflowName.ifEmpty { ScheduleCopy.CHOOSE_WORKFLOW }) }
            }
            val versionChoices = versionChoices(
                ctx.versions[item.workflowOid], ctx.options.firstOrNull { it.oid == item.workflowOid }, item.version,
            )
            ChoiceField(
                ScheduleCopy.VERSION, item.version.orEmpty(), versionChoices, enabled = item.workflowName != "",
                onPick = { v -> ctx.update(item.key) { it.copy(version = v.ifEmpty { null }) } }, tag = "item-version:${item.key}",
            )
            // A blank workflow is named once: its missing oid says the same thing.
            val wfProblems = problemsAt(ctx.problems, "$path.workflow", "$path.workflow.oid", "$path.workflow.version")
            ProblemText(if (wfProblems.any { it.path == "$path.workflow" }) wfProblems.filter { it.path != "$path.workflow.oid" } else wfProblems)
            own.forEachIndexed { i, w ->
                Text(w.text, Modifier.testTag("item-warning:${item.key}:$i"), color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
            }
            item.note?.let {
                Text(it, Modifier.testTag("change-note:${item.key}"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            if (chained) {
                Text(ScheduleCopy.ENDS_AS, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow {
                    for (e in ENDINGS) {
                        val on = e in item.triggerOn
                        CheckRow(
                            ENDING_LABEL.getValue(e), on, onChange = { toggleEnding(e, it) }, tag = "ending:${item.key}:$e",
                            enabled = !(on && item.triggerOn.size == 1),
                        )
                    }
                }
                ProblemText(ctx.problems.filter { it.path == "$path.triggerOn" || it.path.startsWith("$path.triggerOn[") })
            }

            if (item.workflowName != "" && (wf != null || extras.isNotEmpty())) {
                Text(ScheduleCopy.STARTING_VALUES, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (p in wf?.startingParams.orEmpty()) {
                    ValueSourceField(
                        item.key, p.id, item.params[p.id], trigger, onChange = { setParam(p.id, it) },
                        defaultValue = if (p.isProperty) "" else p.default,
                        placeholder = if (p.isProperty) ScheduleCopy.PROPERTY_PLACEHOLDER else null,
                        problem = problemsAt(ctx.problems, "$path.params.${p.id}").firstOrNull()?.message, voice = ctx.voice,
                    )
                }
                for (id in extras) {
                    ValueSourceField(
                        item.key, id, item.params[id], trigger, onChange = { setParam(id, it) }, notAParameter = true,
                        problem = problemsAt(ctx.problems, "$path.params.$id").firstOrNull()?.message,
                        onRemove = { dropParam(id) }, voice = ctx.voice,
                    )
                }
            }

            val rule = MaterialTheme.colorScheme.outlineVariant
            Column(
                Modifier.fillMaxWidth()
                    .drawBehind { drawLine(rule, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 2.dp.toPx()) }
                    .padding(start = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ItemList(ctx, item.chain, item, path, level + 1)
                OutlinedButton(
                    onClick = { ctx.addChild(item.key) }, enabled = canAddChild,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = ScheduleCopy.addChainedTo(name) }.testTag("add-chain:${item.key}"),
                ) { Text(ScheduleCopy.ADD_CHAINED) }
                if (!canAddChild) {
                    Text(
                        if (level >= MAX_CHAIN_LEVELS) TOO_DEEP_TEXT else TOO_MANY_TEXT, Modifier.testTag("add-chain-limit:${item.key}"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (picking) {
        WorkflowPicker(
            ctx.options, current = item.workflowOid,
            onPick = { picked ->
                picking = false
                if (picked.oid != item.workflowOid) ctx.update(item.key) { changeWorkflow(it, picked, ctx.options) }
            },
            onClose = { picking = false },
        )
    }
}

/** The reference's searchable select, as a bottom sheet: one row per library workflow, filtered by its name. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkflowPicker(options: List<CatalogWorkflow>, current: String, onPick: (CatalogWorkflow) -> Unit, onClose: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val shown = remember(options, query) { options.filter { fold(it.name).contains(fold(query.trim())) } }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 16.dp).testTag("workflow-picker"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(query, { query = it }, ScheduleCopy.WORKFLOW, "workflow-search", Modifier.fillMaxWidth(), placeholder = ScheduleCopy.FILTER_WORKFLOWS)
            if (shown.isEmpty()) Text(ScheduleCopy.NO_WORKFLOWS, Modifier.padding(vertical = 12.dp).testTag("workflow-none"))
            LazyColumn {
                items(shown, key = { it.oid }) { o ->
                    Column(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable(enabled = !o.needsV2) { onPick(o) }
                            .testTag("workflow-option:${o.oid}")
                            .padding(vertical = 10.dp),
                    ) {
                        Text(o.name, fontWeight = if (o.oid == current) FontWeight.Bold else FontWeight.Normal)
                        Text(
                            ScheduleCopy.versionOption(o.version, o.state),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (o.needsV2) {
                            Text(
                                ScheduleCopy.needsV2(o.name), Modifier.testTag("workflow-needs-v2:${o.oid}"),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }
}
