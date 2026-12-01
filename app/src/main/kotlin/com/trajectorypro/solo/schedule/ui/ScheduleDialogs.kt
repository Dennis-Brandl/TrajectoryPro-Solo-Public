package com.trajectorypro.solo.schedule.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.scheduling.controls.HeldChainView
import com.trajectorypro.solo.scheduling.controls.MissedChoice
import com.trajectorypro.solo.scheduling.controls.ResumeChoice
import com.trajectorypro.solo.scheduling.controls.ResumePreview
import java.time.ZoneId

// The Schedules confirmations: Resume (Task 13), Cancel and Remove (shared by the list and the detail), Delete Master.

/**
 * Port of Commander's `ResumeDialog.tsx` (reference design §7.3). Nothing is chosen by default when more than one
 * start was missed; exactly one preselects "Start it". "Start all" is off above the limit, with its reason. Held
 * chains start ticked; an unticked one is sent as skipped. [outage] is the same dialog for an active Runtime with a
 * missed window (Needs attention), without the pause heading. [notice] is shown above the choices (why the count
 * was refreshed). A refreshed [preview] with a different count clears the choice made on the old one. [now] feeds
 * the "… ago" of the first line; times are in [zone], the Runtime's own.
 */
@Composable
fun ResumeDialog(
    label: String,
    name: String,
    zone: ZoneId,
    preview: ResumePreview,
    outage: Boolean,
    notice: String?,
    now: Long,
    busy: Boolean,
    onConfirm: (ResumeChoice) -> Unit,
    onClose: () -> Unit,
) {
    val count = preview.missedCount
    // A refreshed preview with a different count voids a choice made on the old one.
    var missed by remember(count) { mutableStateOf(if (count == 1) MissedChoice.ALL else null) }
    val ticked = remember(preview.held.map { it.id }) { mutableStateMapOf<String, Boolean>() }
    fun isTicked(h: HeldChainView) = ticked[h.id] ?: true
    val needsChoice = count > 0 && missed == null

    val submit = {
        // Always the count shown, so the scheduler refuses if it has changed since.
        onConfirm(
            ResumeChoice(
                missed = if (count > 0) missed else null,
                startHeld = preview.held.filter { isTicked(it) }.map { it.id }.toSet(),
                skipHeld = preview.held.filterNot { isTicked(it) }.map { it.id }.toSet(),
                expectedMissedCount = count,
            ),
        )
    }

    val first = preview.missedFirst
    val last = preview.missedLast
    val range = if (first != null && last != null) ScheduleCopy.missedRange(formatSlot(first, zone), formatSlot(last, zone)) else ""
    val pausedAt = preview.pausedAt

    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.testTag("resume-dialog"),
        title = { Text(ScheduleCopy.resumeTitle(outage, label, name), Modifier.testTag("resume-title")) },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (!outage && pausedAt != null) ScheduleCopy.pausedLine(formatLongSlot(pausedAt, zone), preview.pausedBy, agoText(pausedAt, now))
                    else ScheduleCopy.CHOOSE_MISSED,
                    Modifier.testTag("resume-subtitle"),
                )
                notice?.let {
                    Text(it, Modifier.testTag("resume-notice"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                if (count > 0) {
                    Text(
                        ScheduleCopy.missedCount(if (preview.missedMore) ScheduleCopy.OVER_500 else "$count", range),
                        Modifier.padding(top = 8.dp).testTag("resume-count"), fontWeight = FontWeight.Medium,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val choices = if (count == 1) {
                        listOf(Triple(MissedChoice.ALL, ScheduleCopy.START_IT, true), Triple(MissedChoice.SKIP, ScheduleCopy.SKIP_IT, true))
                    } else {
                        listOf(
                            Triple(MissedChoice.ALL, ScheduleCopy.startAll(count, preview.startAllAllowed), preview.startAllAllowed),
                            Triple(MissedChoice.LATEST, ScheduleCopy.startLatest(last?.let { formatSlot(it, zone) }), true),
                            Triple(MissedChoice.SKIP, ScheduleCopy.SKIP_ALL, true),
                        )
                    }
                    choices.forEach { (value, text, enabled) ->
                        MissedRadio(value, text, selected = missed == value, enabled = enabled) { missed = value }
                    }
                    if (!preview.startAllAllowed) {
                        Text(
                            ScheduleCopy.START_ALL_OFF, Modifier.testTag("resume-start-all-off"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (preview.held.isNotEmpty()) {
                    Text(
                        ScheduleCopy.heldCount(preview.held.size), Modifier.padding(top = 8.dp).testTag("resume-held-count"),
                        fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium,
                    )
                    preview.held.forEach { h ->
                        val ended = h.fromFinishedAt?.let { ScheduleCopy.heldEnded(h.fromFinalState, formatInZone(it, zone)) }
                        val on = isTicked(h)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .toggleable(value = on, role = Role.Checkbox, onValueChange = { ticked[h.id] = it })
                                .testTag("resume-held:${h.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = on, onCheckedChange = null)
                            Text(
                                h.name + ScheduleCopy.heldFrom(h.fromRunLabel, ended),
                                Modifier.padding(start = 8.dp).testTag("resume-held-text:${h.id}"), style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = submit, enabled = !needsChoice && !busy, modifier = Modifier.testTag("resume-confirm")) {
                Text(if (outage) ScheduleCopy.APPLY else ScheduleCopy.RESUME)
            }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.testTag("resume-cancel")) { Text(ScheduleCopy.CANCEL) } },
    )
}

@Composable
private fun MissedRadio(value: MissedChoice, text: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .testTag("resume-missed:${value.wire}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(
            text, Modifier.padding(start = 8.dp).testTag("resume-missed-text:${value.wire}"), style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        )
    }
}

/** Port of Commander's `CancelDialog.tsx` (reference design §7.2): Cancel needs a confirmation and a reason. */
@Composable
fun CancelScheduleDialog(label: String, name: String, onConfirm: (reason: String) -> Unit, onClose: () -> Unit, busy: Boolean = false) {
    var reason by rememberSaveable { mutableStateOf("") }
    val trimmed = reason.trim()
    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.testTag("cancel-dialog"),
        title = { Text(ScheduleCopy.cancelTitle(label, name)) },
        text = {
            Column {
                Text(ScheduleCopy.CANCEL_BODY)
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it.take(ScheduleCopy.MAX_CANCEL_REASON) },
                    label = { Text(ScheduleCopy.REASON) },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("cancel-reason"),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(trimmed) }, enabled = trimmed.isNotEmpty() && !busy, modifier = Modifier.testTag("cancel-confirm")) {
                Text(ScheduleCopy.CANCEL_CONFIRM)
            }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.testTag("cancel-back")) { Text(ScheduleCopy.BACK) } },
    )
}

/** Port of Commander's `RemoveRuntimeSchedule.tsx` confirmation: takes an ended Runtime Schedule off the list. */
@Composable
fun RemoveScheduleDialog(label: String, name: String, onConfirm: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.testTag("remove-dialog"),
        title = { Text(ScheduleCopy.removeTitle(label, name)) },
        text = { Text(ScheduleCopy.REMOVE_BODY) },
        confirmButton = { TextButton(onClick = onConfirm, modifier = Modifier.testTag("remove-confirm")) { Text(ScheduleCopy.REMOVE_CONFIRM) } },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.testTag("remove-keep")) { Text(ScheduleCopy.KEEP_IT) } },
    )
}

/** Port of `MasterScheduleList.tsx`'s Delete confirmation. */
@Composable
fun DeleteMasterDialog(name: String, onConfirm: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.testTag("delete-master-dialog"),
        title = { Text(ScheduleCopy.deleteTitle(name), Modifier.testTag("delete-master-title")) },
        text = { Text(ScheduleCopy.DELETE_BODY) },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("delete-master-confirm")) {
                Text(ScheduleCopy.DELETE_CONFIRM, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.testTag("delete-master-cancel")) { Text(ScheduleCopy.CANCEL) } },
    )
}
