package com.trajectorypro.solo.start

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.trajectorypro.solo.library.importing.Messages

/** Shared copy: the screen could not load. */
private const val LOAD_FAILED = "Could not load this screen."

/**
 * The starting-parameter screen. [onStarted] receives the new run's instance id (the host replaces this screen with
 * the run screen); [onBack] leaves without starting. This screen draws its own header: the shell shows none here.
 */
@Composable
fun StartScreen(vm: StartViewModel, onStarted: (instanceId: String) -> Unit, onBack: () -> Unit) {
    val load by vm.load.collectAsStateWithLifecycle()
    val values by vm.values.collectAsStateWithLifecycle()
    val starting by vm.starting.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmLeave by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(vm) {
        vm.eventFlow.collect { e ->
            when (e) {
                is StartEvent.Started -> {
                    Toast.makeText(context, "${e.runtimeLabel} started", Toast.LENGTH_SHORT).show()
                    onStarted(e.instanceId)
                }
                StartEvent.Failed -> Toast.makeText(context, START_FAILED, Toast.LENGTH_SHORT).show()
            }
        }
    }
    val leave = { if (vm.hasTypedValues()) confirmLeave = true else onBack() }
    BackHandler(onBack = leave)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = leave, modifier = Modifier.testTag("start-back")) { Text("Back") }
        when (val l = load) {
            StartLoad.Loading -> Text("Loading…")
            StartLoad.Failed -> Text(LOAD_FAILED, Modifier.testTag("start-error"))
            is StartLoad.Loaded -> {
                Text(l.title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("start-title"))
                if (l.needsV2Reasons.isNotEmpty()) {
                    Text(Messages.NEEDS_V2_RUN, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("start-needs-v2"))
                    l.needsV2Reasons.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                }
                Text("${l.name} needs", style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("start-heading"))
                if (l.params.isEmpty()) Text(NO_PARAMETERS, Modifier.testTag("start-none"))
                l.params.forEach { p ->
                    OutlinedTextField(
                        value = values[p.id].orEmpty(),
                        onValueChange = { vm.edit(p.id, it) },
                        label = { Text(p.id) },
                        // The hint is a line under the field: a Material placeholder hides while the label rests inside it.
                        supportingText = listOfNotNull(p.description, p.placeholder).takeIf { it.isNotEmpty() }
                            ?.let { lines -> { Text(lines.joinToString("\n")) } },
                        modifier = Modifier.fillMaxWidth().testTag("param:${p.id}"),
                    )
                }
                Button(
                    onClick = vm::start,
                    enabled = !starting && l.needsV2Reasons.isEmpty(),
                    modifier = Modifier.fillMaxWidth().testTag("start-button"),
                ) { Text("Start") }
            }
        }
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(DISCARD_TITLE) },
            confirmButton = {
                TextButton(onClick = { confirmLeave = false; onBack() }, modifier = Modifier.testTag("discard")) { Text("Discard") }
            },
            dismissButton = { TextButton(onClick = { confirmLeave = false }, modifier = Modifier.testTag("keep")) { Text("Keep") } },
        )
    }
}
