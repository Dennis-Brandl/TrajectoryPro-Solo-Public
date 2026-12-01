// Port of MissionCommander src/components/schedules/ChangeReasonDialog.tsx (Copyright 2026 Dennis L. Brandl,
// Apache License 2.0).

package com.trajectorypro.solo.schedule.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.scheduling.masters.MAX_CHANGE_REASON

/**
 * Asks why a Master Schedule is being saved. The reason, the time and who saved it go into the Master's change
 * history (S8). [version] is the version this save makes; [onConfirm] gets the trimmed reason.
 */
@Composable
fun ChangeReasonDialog(version: Int, busy: Boolean, onConfirm: (String) -> Unit, onClose: () -> Unit, initial: String = "") {
    var reason by rememberSaveable { mutableStateOf(initial) }
    val trimmed = reason.trim()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.testTag("change-reason-dialog"),
        title = { Text(ScheduleCopy.saveVersion(version)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(ScheduleCopy.REASON_BODY)
                OutlinedTextField(
                    value = reason, onValueChange = { reason = it.take(MAX_CHANGE_REASON) }, label = { Text(ScheduleCopy.REASON_LABEL) },
                    minLines = 3, modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("change-reason"),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (trimmed != "") onConfirm(trimmed) }, enabled = !busy && trimmed != "",
                modifier = Modifier.testTag("change-reason-confirm"),
            ) { Text(ScheduleCopy.saveVersion(version)) }
        },
        dismissButton = {
            TextButton(onClick = onClose, modifier = Modifier.testTag("change-reason-back")) { Text(ScheduleCopy.BACK_TO_EDITING) }
        },
    )
}
