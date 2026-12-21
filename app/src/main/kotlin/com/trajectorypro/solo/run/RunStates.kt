package com.trajectorypro.solo.run

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.engine.core.ActiveStep
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.running.MAX_REASON_LENGTH
import com.trajectorypro.solo.running.statusWord
import kotlinx.coroutines.delay

/** Pilot `state.ts` step state words (Global Constraints; WAITING_USER reworded for one user). Unknown: itself. */
fun stepStateWord(state: String): String = when (state) {
    "IDLE" -> "Not started"
    StepState.READY -> "Ready"
    StepState.EXECUTING -> "Executing"
    StepState.WAITING_ACTION -> "Waiting for action"
    StepState.WAITING_USER -> "Waiting for you"
    StepState.PAUSED -> "Paused"
    StepState.WAITING_GATE -> "Waiting on gate"
    StepState.WAITING_PROPERTIES -> "Reading action properties"
    StepState.WAITING_SCRIPT -> "Running script"
    StepState.COMPLETED -> "Completed"
    StepState.ERRORED -> "Errored"
    StepState.ABORTED -> "Aborted"
    StepState.CANCELLED -> "Cancelled"
    else -> state
}

/**
 * A gate's countdown (Pilot `gate-timer-text.ts`): `Opens in m:ss` under an hour, else the two largest units
 * (`1 h 52 min`, `2 d 3 h`); `Opening…` once it is due. Whole seconds round up, so it never reads 0:00 early.
 */
fun gateTimerText(remainingMs: Long): String {
    if (remainingMs <= 0) return RunCopy.OPENING
    val secs = (remainingMs + 999) / 1000
    if (secs < 3600) return "Opens in ${secs / 60}:${(secs % 60).toString().padStart(2, '0')}"
    val days = secs / 86_400
    val hours = (secs % 86_400) / 3600
    val minutes = (secs % 3600) / 60
    return if (days > 0) "Opens in $days d $hours h" else "Opens in $hours h $minutes min"
}

private const val TICK_MS = 1_000L

/**
 * The run's timed gates and repeating scripts (P15), each with `Continue now` and an optional reason.
 */
@Composable
internal fun WaitingState(
    steps: List<ActiveStep>,
    onAsking: (Boolean) -> Unit = {},
    onContinue: (stepRowId: String, reason: String) -> Unit,
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(TICK_MS - now % TICK_MS)
            now = System.currentTimeMillis()
        }
    }
    // The step whose reason is open, kept across rotation.
    var asking by rememberSaveable { mutableStateOf<String?>(null) }
    // [onAsking]: a reason is open on a step that still waits (the screen holds its swipe and its pull meanwhile).
    val open = asking != null && steps.any { it.stepRowId == asking }
    LaunchedEffect(open) { onAsking(open) }
    LazyColumn(
        Modifier.fillMaxSize().testTag("run-waiting"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(steps, key = { it.stepRowId }) { s ->
            Card(Modifier.widthIn(max = 720.dp).fillMaxWidth().testTag("waiting:${s.stepRowId}")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(s.stepName, style = MaterialTheme.typography.titleMedium)
                    Text(stepStateWord(s.state), Modifier.testTag("state:${s.stepRowId}"), style = MaterialTheme.typography.bodyMedium)
                    val wake = s.wakeAt
                    if (s.stepType == StepType.GATE && wake != null) {
                        Text(gateTimerText(wake - now), Modifier.testTag("timer:${s.stepRowId}"), style = MaterialTheme.typography.bodySmall)
                    }
                    if (asking == s.stepRowId) {
                        ContinueReason(
                            onConfirm = { reason -> asking = null; onContinue(s.stepRowId, reason) },
                            onCancel = { asking = null },
                        )
                    } else {
                        OutlinedButton(onClick = { asking = s.stepRowId }, modifier = Modifier.testTag("continue:${s.stepRowId}")) {
                            Text(RunCopy.CONTINUE_NOW)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContinueReason(onConfirm: (String) -> Unit, onCancel: () -> Unit) {
    var reason by rememberSaveable { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = reason,
            onValueChange = { reason = it.take(MAX_REASON_LENGTH) },
            label = { Text(RunCopy.REASON) },
            modifier = Modifier.fillMaxWidth().testTag("reason"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onConfirm(reason) }, modifier = Modifier.testTag("confirm")) { Text(RunCopy.CONFIRM) }
            TextButton(onClick = onCancel, modifier = Modifier.testTag("cancel")) { Text(RunCopy.STOP_CANCEL) }
        }
    }
}

/** A centred line of state copy (Loading, Working, Gone, Failed). */
@Composable
internal fun StateMessage(text: String, tag: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, Modifier.testTag(tag), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}

/** `This run has finished: {status word}` and `View in History` (shown once the record is written). */
@Composable
internal fun FinishedState(finished: RunUi.Finished, onHistory: (String) -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            RunCopy.finished(statusWord(finished.finalState)),
            Modifier.testTag("run-finished"),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        finished.historyId?.let { id ->
            Button(onClick = { onHistory(id) }, modifier = Modifier.testTag("view-history")) { Text(RunCopy.VIEW_IN_HISTORY) }
        }
    }
}
