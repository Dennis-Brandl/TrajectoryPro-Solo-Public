package com.trajectorypro.solo.resources

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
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

const val EMPTY_RESOURCES = "No shared resources yet."
private const val LOAD_FAILED = "Could not load this screen."

/**
 * Resources (opened from Settings): every shared resource with its holders and waiters, the verbs that apply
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
            title = { Text("Resources") },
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
                    if (l.resources.isEmpty()) item(key = "empty") {
                        Text(EMPTY_RESOURCES, Modifier.padding(vertical = 8.dp).testTag("resources-empty"))
                    }
                    items(l.resources, key = { "r:${it.key}" }) { r -> ResourceCard(r, vm) }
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
