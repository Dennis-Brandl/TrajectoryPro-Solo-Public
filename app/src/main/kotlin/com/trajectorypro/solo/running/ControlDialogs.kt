package com.trajectorypro.solo.running

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Dialog copy per confirming control (single-user wording). */
private class Copy(val title: String, val body: String, val button: String)

private fun copyOf(c: RunControl): Copy? = when (c) {
    RunControl.STOP -> Copy("Stop this runtime?", "The runtime stops after its current work.", "Stop runtime")
    RunControl.ABORT -> Copy("Abort this runtime?", "The runtime is aborted and cannot be resumed.", "Abort runtime")
    RunControl.STOP_NOW -> Copy("Stop now?", "Skip the cleanup and stop now. The cleanup steps will be halted.", "Stop now")
    RunControl.ABORT_NOW -> Copy("Abort now?", "Skip the cleanup and abort now. The cleanup steps will be halted.", "Abort now")
    else -> null
}

/** The confirmation for [control]; [onConfirm] gets the raw reason (empty for the now-verbs). */
@Composable
fun ControlConfirmDialog(control: RunControl, onConfirm: (reason: String) -> Unit, onDismiss: () -> Unit) {
    val copy = copyOf(control) ?: return
    var reason by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(copy.title, Modifier.testTag("confirm-title")) },
        text = {
            Column {
                Text(copy.body)
                if (control.takesReason) {
                    OutlinedTextField(
                        value = reason,
                        onValueChange = { reason = it.take(MAX_REASON_LENGTH) },
                        label = { Text("Reason (optional)") },
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("reason"),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(reason) }, modifier = Modifier.testTag("confirm")) {
                Text(copy.button, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("cancel")) { Text("Cancel") } },
    )
}
