// Port of MissionCommander src/components/schedules/MasterScheduleEditor.tsx (Copyright 2026 Dennis L. Brandl,
// Apache License 2.0), reflowed for the phone: one scrolling column, Save in the top bar.
//
// Solo rulings: the API-managed note is gone (no REST); a new Master saves without asking a reason (its change
// history records "Initial version"). Save and Enable (reference e40f542b) saves, asking why as Save does, then
// opens the Schedules tab's Enable dialog (R2) for what was saved; with nothing to save it reads "Enable Schedule"
// and only enables. Solo adaptation: the dialog always opens (the reference enables at once and opens it only on a
// refusal or a copy already on), so the first starts are seen before anything is turned on.

package com.trajectorypro.solo.schedule.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.scheduling.definition.DefinitionProblem
import com.trajectorypro.solo.scheduling.definition.MAX_SCHEDULE_ITEMS
import com.trajectorypro.solo.voice.VoiceButton
import com.trajectorypro.solo.voice.rememberSpeechSource

private val MAX_CONTENT_WIDTH = 720.dp

/** Appends dictated text to a field's text, with a space between. */
private fun appended(current: String, dictated: String) = if (current.isBlank()) dictated else "${current.trimEnd()} $dictated"

/**
 * The Master Schedule editor. [onBack] leaves without saving (after asking, when there are edits); [onDone] closes
 * it after a save or an Enable.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MasterEditorScreen(vm: MasterEditorViewModel, onBack: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var askDiscard by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(vm) { vm.toastFlow.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() } }
    LaunchedEffect(vm) { vm.doneFlow.collect { onDone() } }

    val speech = rememberSpeechSource()
    val voice: VoiceSlot = { current, set ->
        VoiceButton(speech, { set(appended(current, it)) }, onMessage = { m -> m?.let(vm::toast) })
    }
    val close = { if (vm.dirty) askDiscard = true else onBack() }
    BackHandler(enabled = vm.dirty) { askDiscard = true }

    val master = vm.master
    Column(Modifier.fillMaxSize().testTag("screen:schedule-master")) {
        TopAppBar(
            title = {
                Text(
                    master?.let { ScheduleCopy.editTitle(it.definition.name) } ?: ScheduleCopy.NEW_MASTER,
                    Modifier.testTag("editor-title"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            },
            navigationIcon = {
                IconButton(onClick = close, modifier = Modifier.testTag("schedule-back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = ScheduleCopy.BACK)
                }
            },
            actions = {
                if (vm.load == EditorLoad.Ready) {
                    TextButton(
                        // Clearing focus first puts an emptied number field back to the value that is saved.
                        onClick = { focusManager.clearFocus(); vm.requestSave() }, enabled = !vm.saving && !vm.nothingToSave,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("editor-save"),
                    ) { Text(ScheduleCopy.SAVE) }
                }
            },
        )
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            when (vm.load) {
                EditorLoad.Loading -> Text(ScheduleCopy.LOADING, Modifier.padding(16.dp))
                EditorLoad.Failed -> Text(ScheduleCopy.LOAD_FAILED, Modifier.padding(16.dp).testTag("editor-error"))
                EditorLoad.Missing -> Text(ScheduleCopy.LOAD_FAILED, Modifier.padding(16.dp).testTag("editor-missing"))
                EditorLoad.Ready -> EditorBody(vm, voice, onSaveAndEnable = { focusManager.clearFocus(); vm.requestSaveAndEnable() })
            }
        }
    }

    if (askDiscard) {
        AlertDialog(
            onDismissRequest = { askDiscard = false },
            modifier = Modifier.testTag("discard-dialog"),
            text = { Text(ScheduleCopy.DISCARD_ASK) },
            confirmButton = {
                TextButton(onClick = { askDiscard = false; onBack() }, modifier = Modifier.testTag("discard-confirm")) { Text(ScheduleCopy.DISCARD) }
            },
            dismissButton = { TextButton(onClick = { askDiscard = false }) { Text(ScheduleCopy.KEEP_EDITING) } },
        )
    }
    if (vm.askingReason && master != null) {
        ChangeReasonDialog(
            version = master.revision + 1, busy = vm.saving,
            onConfirm = vm::confirmReason, onClose = vm::cancelReason,
        )
    }
    vm.enableTarget?.let { t ->
        EnableDialog(
            vm.gateway, t.id, t.name,
            onClose = vm::enableClosed,
            onEnabled = vm::enabled,
            onError = vm::toast,
            reason = t.reason,
        )
    }
}

@Composable
private fun EditorBody(vm: MasterEditorViewModel, voice: VoiceSlot, onSaveAndEnable: () -> Unit) {
    val state = vm.state
    val problems = vm.problems
    val warnings = vm.warnings
    val master = vm.master
    val now = androidx.compose.runtime.remember(vm) { vm.clock() }
    val ctx = ItemEditorContext(
        options = vm.options.orEmpty(), versions = vm.versions, problems = problems, warnings = warnings, totalItems = countItems(state.items),
        update = { key, fn -> vm.setItems { mapItem(it, key, fn) } },
        remove = { key -> vm.setItems { removeItem(it, key) } },
        move = { key, delta -> vm.setItems { moveItem(it, key, delta) } },
        addChild = vm::addChild,
        voice = voice,
    )
    Column(
        Modifier.fillMaxSize().widthIn(max = MAX_CONTENT_WIDTH).verticalScroll(rememberScrollState()).padding(16.dp).testTag("editor"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (master != null) {
            Text(
                ScheduleCopy.versionLine(master.revision), Modifier.testTag("editor-version"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(
            onClick = onSaveAndEnable, enabled = !vm.saving,
            modifier = Modifier.heightIn(min = 48.dp).testTag("editor-enable"),
        ) { Text(if (vm.nothingToSave) ScheduleCopy.ENABLE_SCHEDULE else ScheduleCopy.SAVE_AND_ENABLE) }

        if (problems.isNotEmpty()) ProblemsBox(problems)
        if (warnings.isNotEmpty()) {
            Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = MaterialTheme.shapes.small) {
                Column(Modifier.fillMaxWidth().padding(12.dp).testTag("editor-warnings")) {
                    Text(ScheduleCopy.SAVE_WARNINGS, fontWeight = FontWeight.Medium)
                    warnings.forEachIndexed { i, w -> Text("• ${w.text}", Modifier.testTag("editor-warning:$i")) }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(
                state.name, { v -> vm.edit { it.copy(name = v) } }, ScheduleCopy.NAME, "editor-name", Modifier.fillMaxWidth(),
                trailing = { voice(state.name) { v -> vm.edit { it.copy(name = v) } } },
            )
            ProblemText(problemsAt(problems, "name"))
            TextInput(
                state.description, { v -> vm.edit { it.copy(description = v) } }, ScheduleCopy.DESCRIPTION, "editor-description",
                Modifier.fillMaxWidth(),
                trailing = { voice(state.description) { v -> vm.edit { it.copy(description = v) } } },
            )
            ProblemText(problemsAt(problems, "description"))
        }

        HorizontalDivider()
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(ScheduleCopy.RECURRENCE, style = MaterialTheme.typography.titleSmall)
            RecurrenceForm(state.recurrence, { r -> vm.edit { it.copy(recurrence = r) } }, vm.zone, now, vm.today())
            ProblemText(problems.filter { it.path == "recurrence" || it.path.startsWith("recurrence.") })
        }

        HorizontalDivider()
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(ScheduleCopy.WORKFLOWS_TO_START, style = MaterialTheme.typography.titleSmall)
            ProblemText(problemsAt(problems, "items"))
            ItemList(ctx, state.items, parent = null, path = "", level = 1)
            OutlinedButton(
                onClick = { vm.addChild(null) }, enabled = ctx.totalItems < MAX_SCHEDULE_ITEMS,
                modifier = Modifier.heightIn(min = 48.dp).testTag("add-item"),
            ) { Text(ScheduleCopy.ADD_WORKFLOW) }
            if (ctx.totalItems >= MAX_SCHEDULE_ITEMS) {
                Text(TOO_MANY_TEXT, Modifier.testTag("add-item-limit"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ProblemsBox(problems: List<DefinitionProblem>) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.small) {
        Column(Modifier.fillMaxWidth().padding(12.dp).testTag("editor-problems")) {
            Text(ScheduleCopy.NOT_SAVED, fontWeight = FontWeight.Medium)
            problems.forEachIndexed { i, p ->
                Text(ScheduleCopy.problem(describePath(p.path), p.message), Modifier.testTag("editor-problem:$i"))
            }
        }
    }
}
