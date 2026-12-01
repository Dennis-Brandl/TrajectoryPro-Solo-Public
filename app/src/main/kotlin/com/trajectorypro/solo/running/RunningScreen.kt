package com.trajectorypro.solo.running

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.trajectorypro.solo.engine.core.LiveRun
import kotlinx.coroutines.delay

const val EMPTY_RUNNING = "Nothing is running. Start a workflow from Available."
private const val LOAD_FAILED = "Could not load this screen."
private const val CLOCK_REFRESH_MS = 30_000L

/** The Running tab: live runs grouped by whether they wait for you. [onOpen] opens the run screen. */
@Composable
fun RunningScreen(vm: RunningViewModel, onOpen: (instanceId: String) -> Unit) {
    val load by vm.load.collectAsStateWithLifecycle()
    val now by vm.now.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // The pending confirmation, kept across rotation as (instanceId, control name).
    var pendingId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingControl by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(vm) { vm.toastFlow.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() } }
    LaunchedEffect(vm) {
        while (true) {
            delay(CLOCK_REFRESH_MS)
            vm.refreshClock()
        }
    }

    Box(Modifier.fillMaxSize().testTag("screen:running")) {
        when (val l = load) {
            RunningLoad.Loading -> Text("Loading…", Modifier.padding(16.dp))
            RunningLoad.Failed -> Text(LOAD_FAILED, Modifier.padding(16.dp).testTag("running-error"))
            is RunningLoad.Loaded -> if (l.waiting.isEmpty() && l.running.isEmpty()) {
                Text(EMPTY_RUNNING, Modifier.padding(24.dp).align(Alignment.Center).testTag("running-empty"))
            } else {
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(16.dp)) {
                    group("waiting", "Waiting for you", l.waiting, now, onOpen, vm) { id, c -> pendingId = id; pendingControl = c.name }
                    group("running", "Running", l.running, now, onOpen, vm) { id, c -> pendingId = id; pendingControl = c.name }
                }
            }
        }
    }

    val control = pendingControl?.let { RunControl.valueOf(it) }
    val run = (load as? RunningLoad.Loaded)?.let { l -> (l.waiting + l.running).firstOrNull { it.instanceId == pendingId } }
    if (control != null && run != null) {
        ControlConfirmDialog(
            control,
            onConfirm = { reason -> pendingId = null; pendingControl = null; vm.control(run, control, reason) },
            onDismiss = { pendingId = null; pendingControl = null },
        )
    }
}

private fun LazyListScope.group(
    tag: String,
    title: String,
    runs: List<LiveRun>,
    now: Long,
    onOpen: (String) -> Unit,
    vm: RunningViewModel,
    askConfirm: (String, RunControl) -> Unit,
) {
    if (runs.isEmpty()) return
    item(key = "h:$tag") {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp).testTag("group:$tag"))
    }
    items(runs, key = { "r:${it.instanceId}" }) { run ->
        RunRow(run, now, onOpen) { c -> if (c.confirms) askConfirm(run.instanceId, c) else vm.control(run, c) }
    }
}

@Composable
private fun RunRow(run: LiveRun, now: Long, onOpen: (String) -> Unit, onControl: (RunControl) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val items = availableControls(run.status, run.hasStopCleanup, run.hasAbortCleanup)
    Card(Modifier.fillMaxWidth().clickable { onOpen(run.instanceId) }.testTag("run:${run.instanceId}")) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${run.masterName} v${run.masterVersion}",
                        Modifier.weight(1f, fill = false).testTag("title:${run.instanceId}"),
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    StatusBadge(run)
                }
                val steps = run.activeSteps.joinToString(", ") { it.stepName }
                if (steps.isNotEmpty()) Text(steps, Modifier.testTag("steps:${run.instanceId}"), style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${run.runtimeLabel} · ${elapsedText(run.startedAt, now)}",
                    Modifier.testTag("meta:${run.instanceId}"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                run.scheduleLabel?.let { label -> // S9: a scheduled run names its schedule and occurrence
                    Text(
                        label, Modifier.testTag("schedule:${run.instanceId}"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (items.isNotEmpty()) Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.testTag("menu:${run.instanceId}")) {
                    Icon(Icons.Default.MoreVert, contentDescription = "More actions")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    items.forEach { c ->
                        DropdownMenuItem(
                            text = { Text(c.label) },
                            onClick = { menu = false; onControl(c) },
                            modifier = Modifier.testTag("item:${c.label}"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(run: LiveRun) {
    val scheme = MaterialTheme.colorScheme
    val (bg, fg) = when (run.status) {
        "running" -> scheme.primaryContainer to scheme.onPrimaryContainer
        "paused" -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        "stopping", "aborting", "stopping_cleanup", "aborting_cleanup", "aborted", "errored" -> scheme.errorContainer to scheme.onErrorContainer
        else -> scheme.surfaceVariant to scheme.onSurfaceVariant
    }
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(50)) {
        Text(
            statusWord(run.status),
            Modifier.padding(horizontal = 8.dp, vertical = 2.dp).testTag("status:${run.instanceId}"),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
