package com.trajectorypro.solo.resources

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.trajectorypro.solo.engine.core.CapacityKind
import com.trajectorypro.solo.run.RegistryVerb

const val EMPTY_RESOURCES = "No environments loaded yet."
private const val NONE = "None"
private const val RELOAD_HINT = "Load the workflow again to see its properties."
private const val LOAD_FAILED = "Could not load this screen."

/**
 * Environments (opened from Settings): every loaded environment with its resources, its live value properties
 * (tap an entry to change it) and its action properties (as loaded). Each shared resource shows its holders and waiters, the verbs that apply
 * (Release per holder, Release of untracked capacity, Change shares… / count… / names…, Reset unless sync, Clear for
 * sync, Cancel wait per waiter), each behind a confirmation or its own dialog, and
 * the registry log. [toast] shows a verb's result (a platform toast unless a test passes its own).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResourcesScreen(vm: ResourcesViewModel, onBack: () -> Unit, toast: ((String) -> Unit)? = null) {
    val load by vm.load.collectAsStateWithLifecycle()
    val pending by vm.pending.collectAsStateWithLifecycle()
    val untracked by vm.untracked.collectAsStateWithLifecycle()
    val capacity by vm.capacity.collectAsStateWithLifecycle()
    val editing by vm.editing.collectAsStateWithLifecycle()
    val runRelease by vm.runRelease.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val show by rememberUpdatedState(toast ?: { msg: String -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() })

    LaunchedEffect(vm) { vm.toastFlow.collect { show(it) } }

    Column(Modifier.fillMaxSize().testTag("screen:resources")) {
        TopAppBar(
            modifier = Modifier.testTag("appbar"),
            navigationIcon = {
                IconButton(onClick = onBack, modifier = Modifier.testTag("resources-back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            },
            title = { Text("Environments") },
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (val l = load) {
                ResourcesLoad.Loading -> Text("Loading…", Modifier.padding(16.dp))
                ResourcesLoad.Failed -> Text(LOAD_FAILED, Modifier.padding(16.dp).testTag("resources-error"))
                is ResourcesLoad.Loaded -> LazyColumn(
                    Modifier.fillMaxSize().testTag("resources-list"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(16.dp),
                ) {
                    if (l.environments.isEmpty()) item(key = "empty") {
                        Text(EMPTY_RESOURCES, Modifier.padding(vertical = 8.dp).testTag("resources-empty"))
                    }
                    l.environments.forEachIndexed { i, e ->
                        item(key = "e:${e.oid}") { EnvironmentHeader(e, first = i == 0) }
                        item(key = "e:${e.oid}:resources") { SectionTitle("Resources") }
                        if (e.resources.isEmpty()) item(key = "e:${e.oid}:no-resources") { None("none:${e.oid}:resources") }
                        items(e.resources, key = { "r:${it.key}" }) { r -> ResourceCard(r, vm) }
                        item(key = "e:${e.oid}:values") {
                            PropertySection("Value properties", "values", e, e.valueProperties, "value") { p, entry -> vm.askValue(e.oid, p.name, entry) }
                        }
                        item(key = "e:${e.oid}:actions") {
                            PropertySection("Action properties", "actions", e, e.actionProperties, "action", onEntry = null)
                        }
                    }
                    if (l.runs.isNotEmpty()) {
                        item(key = "runs-title") {
                            Column(Modifier.padding(top = 16.dp)) {
                                Text("Running workflows", Modifier.testTag("runs-title"), style = MaterialTheme.typography.titleLarge)
                                Text(
                                    "Each running workflow has its own copy of the resources it declares. The copy goes when the workflow ends.",
                                    Modifier.testTag("runs-note"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        l.runs.forEach { run ->
                            item(key = "run:${run.instanceId}") {
                                Text(run.label, Modifier.padding(top = 8.dp).testTag("run:${run.instanceId}"), style = MaterialTheme.typography.titleMedium)
                            }
                            items(run.resources, key = { "rr:${it.instanceId}:${it.key}" }) { r -> RunResourceCard(r, vm) }
                        }
                    }
                    if (l.log.isNotEmpty()) {
                        item(key = "log-title") {
                            Text("Log", Modifier.padding(top = 16.dp).testTag("log-title"), style = MaterialTheme.typography.titleSmall)
                        }
                        itemsIndexed(l.log, key = { i, _ -> "l:$i" }) { i, line ->
                            Text(line, Modifier.testTag("log:$i"), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }

    pending?.let { p ->
        AlertDialog(
            onDismissRequest = vm::dismiss,
            text = { Text(p.text, Modifier.testTag("confirm-text")) },
            confirmButton = { TextButton(onClick = vm::confirm, modifier = Modifier.testTag("confirm")) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = vm::dismiss, modifier = Modifier.testTag("dismiss")) { Text("Cancel") } },
        )
    }
    untracked?.let { UntrackedDialog(it.resource, vm) }
    capacity?.let { r -> r.capacity?.let { CapacityDialog(r, it, vm) } }
    editing?.let { ValueDialog(it, vm) }
    runRelease?.let { RunReleaseDialog(it, vm) }
}

/** One workflow-level resource of one run: its state, the names in use, the steps waiting for it, and the buttons. */
@Composable
private fun RunResourceCard(r: RunResourceView, vm: ResourcesViewModel) {
    val id = "${r.instanceId}:${r.key}"
    Card(Modifier.fillMaxWidth().testTag("run-resource:$id")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(r.name, Modifier.testTag("run-name:$id"), style = MaterialTheme.typography.titleMedium)
            Text(r.type, Modifier.testTag("run-type:$id"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(r.state, Modifier.testTag("run-state:$id"), style = MaterialTheme.typography.bodyMedium)
            if (r.heldNames.isNotEmpty()) {
                Text("In use: ${r.heldNames.joinToString(", ")}", Modifier.testTag("run-held:$id"), style = MaterialTheme.typography.bodyMedium)
            }
            Text("Waiting", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (r.waiters.isEmpty()) Text("—", style = MaterialTheme.typography.bodyMedium)
            r.waiters.forEach { w ->
                ChipRow(w.label, "run-waiter:$id:${w.stepOid}", "Cancel wait", "run-cancel-wait:$id:${w.stepOid}") {
                    vm.ask(RegistryVerb.OfRun(r.instanceId, r.key, "cancel-waiter", waiterStepOid = w.stepOid, stepName = w.stepName), r.name, r.runLabel)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (r.isSync) {
                    TextButton(
                        onClick = { vm.ask(RegistryVerb.OfRun(r.instanceId, r.key, "clear-sync"), r.name, r.runLabel) },
                        modifier = Modifier.testTag("run-clear:$id"),
                    ) { Text("Clear") }
                } else {
                    TextButton(onClick = { vm.askRunRelease(r) }, enabled = r.inUse > 0, modifier = Modifier.testTag("run-release:$id")) { Text("Release") }
                    TextButton(
                        onClick = { vm.ask(RegistryVerb.OfRun(r.instanceId, r.key, "reset"), r.name, r.runLabel) },
                        modifier = Modifier.testTag("run-reset:$id"),
                    ) { Text("Reset") }
                }
            }
        }
    }
}

/** Release on a run's countable resource (how many units, 1 to the number in use) or named pool (which name in use). */
@Composable
private fun RunReleaseDialog(r: RunResourceView, vm: ResourcesViewModel) {
    var amountText by remember(r.instanceId, r.key) { mutableStateOf("1") }
    var name by remember(r.instanceId, r.key) { mutableStateOf(r.heldNames.firstOrNull()) }
    val amount = amountText.toIntOrNull()?.takeIf { it in 1..r.inUse }
    val verb = if (r.isNamedPool) name?.let { RegistryVerb.OfRun(r.instanceId, r.key, "release", poolName = it) }
        else amount?.let { RegistryVerb.OfRun(r.instanceId, r.key, "release", amount = it) }
    AlertDialog(
        onDismissRequest = vm::dismissRunRelease,
        title = { Text("Release “${r.name}”", Modifier.testTag("run-release-title")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (r.isNamedPool) {
                    r.heldNames.forEach { n ->
                        Row(
                            Modifier.fillMaxWidth().selectable(selected = n == name, role = Role.RadioButton, onClick = { name = n })
                                .testTag("run-release-name:$n"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = n == name, onClick = null)
                            Text(n, Modifier.padding(start = 8.dp))
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = amountText,
                        onValueChange = { t -> amountText = t.filter(Char::isDigit).take(6) },
                        label = { Text("Units (1 to ${r.inUse})") },
                        isError = amount == null,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth().testTag("run-release-amount"),
                    )
                }
                verb?.let { Text(confirmText(it, r.name, r.runLabel), Modifier.testTag("confirm-text")) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { verb?.let { vm.confirmRunRelease(it.amount, it.poolName) } },
                enabled = verb != null,
                modifier = Modifier.testTag("confirm"),
            ) { Text("Confirm") }
        },
        dismissButton = { TextButton(onClick = vm::dismissRunRelease, modifier = Modifier.testTag("dismiss")) { Text("Cancel") } },
    )
}

@Composable
private fun EnvironmentHeader(e: EnvironmentView, first: Boolean) {
    Column(Modifier.fillMaxWidth().padding(top = if (first) 0.dp else 16.dp).testTag("env:${e.oid}")) {
        if (!first) HorizontalDivider(Modifier.padding(bottom = 16.dp))
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(e.name, Modifier.weight(1f, fill = false).testTag("env-title:${e.oid}"), style = MaterialTheme.typography.titleLarge)
            if (e.version.isNotBlank()) {
                Text(
                    "v${e.version}", Modifier.testTag("env-version:${e.oid}"),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun None(tag: String, text: String = NONE) {
    Text(text, Modifier.testTag(tag), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * One environment's value or action properties: each property's name, its `Description` as a note, and an entry per
 * row. With [onEntry] an entry is a button that opens its change dialog; without, it is plain text. An environment
 * loaded before properties were kept says how to get them instead of `None`.
 */
@Composable
private fun PropertySection(
    title: String, kind: String, e: EnvironmentView, properties: List<PropertyView>, entryTag: String,
    onEntry: ((PropertyView, EntryView) -> Unit)?,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle(title)
        when {
            properties.isNotEmpty() -> properties.forEach { p -> PropertyCard(e.oid, p, entryTag, onEntry) }
            e.needsReload && kind == "values" -> None("env-reload:${e.oid}", RELOAD_HINT)
            else -> None("none:${e.oid}:$kind")
        }
    }
}

@Composable
private fun PropertyCard(oid: String, p: PropertyView, entryTag: String, onEntry: ((PropertyView, EntryView) -> Unit)?) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 12.dp)) {
            Text(p.name, Modifier.padding(horizontal = 16.dp).testTag("property:$oid:${p.name}"), style = MaterialTheme.typography.titleMedium)
            p.description?.let {
                Text(it, Modifier.padding(horizontal = 16.dp).testTag("property-note:$oid:${p.name}"), style = MaterialTheme.typography.bodySmall, color = muted)
            }
            p.entries.forEach { entry ->
                val id = "$oid:${p.name}.${entry.name}"
                val row = Modifier.fillMaxWidth().testTag("$entryTag:$id")
                    .then(
                        if (onEntry == null) Modifier
                        else Modifier.clickable(onClickLabel = "Change", role = Role.Button) { onEntry(p, entry) }.heightIn(min = 48.dp),
                    )
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                Row(row, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(entry.name, Modifier.weight(0.4f), style = MaterialTheme.typography.bodyMedium, color = muted)
                    Text(
                        entry.value.ifEmpty { "—" }, Modifier.weight(0.6f).testTag("$entryTag-text:$id"),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (onEntry != null) Icon(Icons.Filled.Edit, contentDescription = null, tint = muted)
                }
            }
            p.changedLine?.let {
                Text(it, Modifier.padding(horizontal = 16.dp).testTag("value-changed:$oid:${p.name}"), style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
    }
}

/**
 * Change one live value. The text starts as the value the dialog was opened with and is the user's from then on,
 * whatever a refresh brings. Running workflows that use the environment see the saved value at their next step.
 */
@Composable
private fun ValueDialog(edit: ValueEdit, vm: ResourcesViewModel) {
    var text by remember(edit.envOid, edit.property, edit.entry.name) { mutableStateOf(edit.entry.value) }
    val tooLong = text.length > VALUE_MAX
    AlertDialog(
        onDismissRequest = vm::dismissValue,
        title = { Text("${edit.property}.${edit.entry.name}", Modifier.testTag("value-title")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Value") },
                    isError = tooLong,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth().testTag("value-input"),
                )
                edit.entry.loadedValue?.takeIf { it != edit.entry.value }?.let {
                    Text(
                        "Designer’s value: ${it.ifEmpty { "(empty)" }}", Modifier.testTag("value-designer"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (tooLong) Text("At most $VALUE_MAX characters", Modifier.testTag("value-problem"), color = MaterialTheme.colorScheme.error)
                Text(
                    "Running workflows that use this environment see the new value at their next step.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.saveValue(text) }, enabled = !tooLong, modifier = Modifier.testTag("value-save")) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = vm::dismissValue, modifier = Modifier.testTag("dismiss")) { Text("Cancel") } },
    )
}

/**
 * Change shares / count / names (Commander's `CapacityDialog`): the current value to edit, what is in use, Mission
 * Designer's value for reference, and what happens to what is in use. Save runs the change; the new room goes to
 * waiting runs at once.
 */
@Composable
private fun CapacityDialog(r: ResourceView, cap: CapacityView, vm: ResourcesViewModel) {
    var text by remember(r.key) { mutableStateOf(capacityStartText(cap)) }
    val check = checkCapacity(r.key, cap, text)
    val named = cap.kind == CapacityKind.NAMES
    AlertDialog(
        onDismissRequest = vm::dismissCapacity,
        title = { Text("${cap.title} for “${r.name}”", Modifier.testTag("capacity-title")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "This device’s own setting. Loading the workflow or environment again does not change it.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { t -> text = if (named) t else t.filter(Char::isDigit).take(10) },
                    label = { Text(if (named) "Names, one per line" else cap.word) },
                    isError = check.problem != null,
                    singleLine = !named,
                    minLines = if (named) 4 else 1,
                    keyboardOptions = if (named) KeyboardOptions.Default else KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().testTag("capacity-input"),
                )
                val small = MaterialTheme.typography.bodySmall
                val muted = MaterialTheme.colorScheme.onSurfaceVariant
                if (named) {
                    if (cap.heldNames.isNotEmpty()) Text("In use now: ${cap.heldNames.joinToString(", ")}", style = small, color = muted)
                    cap.designerNames?.let {
                        Text("Designer’s names: ${it.joinToString(", ").ifEmpty { "(none)" }}", Modifier.testTag("capacity-designer"), style = small, color = muted)
                    }
                } else {
                    Text("In use now: ${cap.inUse}", Modifier.testTag("capacity-in-use"), style = small, color = muted)
                    cap.designerLimit?.let { Text("Designer’s value: $it", Modifier.testTag("capacity-designer"), style = small, color = muted) }
                }
                check.problem?.let { Text(it, Modifier.testTag("capacity-problem"), color = MaterialTheme.colorScheme.error) }
                check.note?.let { Text(it, Modifier.testTag("capacity-note"), style = MaterialTheme.typography.bodyMedium) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { check.verb?.let(vm::saveCapacity) },
                enabled = check.verb != null,
                modifier = Modifier.testTag("capacity-save"),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = vm::dismissCapacity, modifier = Modifier.testTag("dismiss")) { Text("Cancel") } },
    )
}

/**
 * Release untracked capacity (Commander's `ReleaseResourceDialog`): a counted resource asks how many units (1 to the
 * untracked count; a binary type releases 1), a named pool which untracked name. The line below says what Confirm does.
 */
@Composable
private fun UntrackedDialog(r: ResourceView, vm: ResourcesViewModel) {
    val units = r.untracked.units
    var amountText by remember(r.key) { mutableStateOf(units.toString()) }
    var name by remember(r.key) { mutableStateOf(r.untracked.names.firstOrNull()) }
    val amount = if (r.amountChoosable) amountText.toIntOrNull()?.takeIf { it in 1..units } else 1
    val verb = if (r.isNamedPool) name?.let { RegistryVerb.ReleaseUntracked(r.key, null, it) }
        else amount?.let { RegistryVerb.ReleaseUntracked(r.key, it, null) }
    AlertDialog(
        onDismissRequest = vm::dismissUntracked,
        title = { Text("Release untracked capacity") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (r.isNamedPool) {
                    r.untracked.names.forEach { n ->
                        Row(
                            Modifier.fillMaxWidth().selectable(selected = n == name, role = Role.RadioButton, onClick = { name = n })
                                .testTag("untracked-name:$n"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = n == name, onClick = null)
                            Text(n, Modifier.padding(start = 8.dp))
                        }
                    }
                } else if (r.amountChoosable) {
                    OutlinedTextField(
                        value = amountText,
                        onValueChange = { t -> amountText = t.filter(Char::isDigit).take(6) },
                        label = { Text("Units (1 to $units)") },
                        isError = amount == null,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth().testTag("untracked-amount"),
                    )
                }
                verb?.let { Text(confirmText(it, r.name, null), Modifier.testTag("confirm-text")) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { verb?.let { vm.confirmUntracked(it.amount, it.poolName) } },
                enabled = verb != null,
                modifier = Modifier.testTag("confirm"),
            ) { Text("Confirm") }
        },
        dismissButton = { TextButton(onClick = vm::dismissUntracked, modifier = Modifier.testTag("dismiss")) { Text("Cancel") } },
    )
}

@Composable
private fun ResourceCard(r: ResourceView, vm: ResourcesViewModel) {
    Card(Modifier.fillMaxWidth().testTag("resource:${r.key}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(r.name, Modifier.testTag("name:${r.key}"), style = MaterialTheme.typography.titleMedium)
            Text(r.type, Modifier.testTag("type:${r.key}"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(r.state, Modifier.testTag("state:${r.key}"), style = MaterialTheme.typography.bodyMedium)
            r.capacityLine?.let {
                Text(it, Modifier.testTag("capacity-set:${r.key}"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            ChipList("Held by", r.holders) { h ->
                ChipRow(h.label, "holder:${r.key}:${h.id}", "Release", "release:${r.key}:${h.id}") {
                    vm.ask(RegistryVerb.ReleaseHolder(r.key, h.id), r.name, h.runtimeLabel)
                }
            }
            ChipList("Waiting", r.waiters) { w ->
                ChipRow(w.label, "waiter:${r.key}:${w.id}", "Cancel wait", "cancel-wait:${r.key}:${w.id}") {
                    vm.ask(RegistryVerb.CancelWaiter(r.key, w.id), r.name, w.runtimeLabel, w.granted)
                }
            }

            if (r.untracked.units > 0) {
                ChipRow(untrackedText(r), "untracked:${r.key}", "Release", "release-untracked:${r.key}") { vm.askUntracked(r) }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                r.capacity?.let { cap ->
                    TextButton(onClick = { vm.askCapacity(r) }, modifier = Modifier.testTag("change:${r.key}")) { Text(cap.buttonLabel) }
                }
                if (r.isSync) {
                    TextButton(onClick = { vm.ask(RegistryVerb.ClearSync(r.key), r.name) }, modifier = Modifier.testTag("clear:${r.key}")) { Text("Clear") }
                } else {
                    TextButton(onClick = { vm.ask(RegistryVerb.Reset(r.key), r.name) }, modifier = Modifier.testTag("reset:${r.key}")) { Text("Reset") }
                }
            }
        }
    }
}

@Composable
private fun ChipList(title: String, chips: List<ChipView>, row: @Composable (ChipView) -> Unit) {
    Text(title, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (chips.isEmpty()) Text("—", style = MaterialTheme.typography.bodyMedium) else chips.forEach { row(it) }
}

@Composable
private fun ChipRow(label: String, labelTag: String, verb: String, verbTag: String, onVerb: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).testTag(labelTag), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = onVerb, modifier = Modifier.testTag(verbTag)) { Text(verb) }
    }
}
