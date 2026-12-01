package com.trajectorypro.solo.schedule.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.schedule.ScheduleGateway
import com.trajectorypro.solo.scheduling.definition.DefinitionProblem
import com.trajectorypro.solo.scheduling.enable.EnablePreview
import com.trajectorypro.solo.scheduling.enable.PREVIEW_FIRE_TIMES
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Enable confirmation (port of Commander's `EnableDialog.tsx`; reference design §5.3, §10): the first starts in the
 * phone's zone and every warning, from the same preview Enable runs, then Enable through [gateway]. A refusal with
 * problems (`ENABLE_INVALID`) lists every one and leaves the dialog open; any other refusal goes to [onError] with its
 * message, the dialog still open. When a copy of the Master is on, the dialog says so and Enable replaces it (cancel
 * and enable in one step; a refusal leaves it on). Shared by the Schedules tab and the editor (Save and Enable).
 */
@Composable
fun EnableDialog(
    gateway: ScheduleGateway,
    masterId: String,
    masterName: String,
    onClose: () -> Unit,
    onEnabled: (RuntimeScheduleRow) -> Unit,
    onError: (String) -> Unit = {},
    /** Save and Enable's change reason, recorded with the cancel when a copy that is on is replaced. */
    reason: String? = null,
) {
    var preview by remember(masterId) { mutableStateOf<EnablePreview?>(null) }
    var refused by remember(masterId) { mutableStateOf<List<DefinitionProblem>>(emptyList()) }
    var busy by remember(masterId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(gateway, masterId) {
        try {
            preview = gateway.previewEnable(masterId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(scheduleErrorText(e, ScheduleCopy.PREVIEW_FAILED))
        }
    }

    val p = preview
    val previewProblems = p?.problems.orEmpty()
    val problems = previewProblems + refused.filter { r -> previewProblems.none { it.path == r.path && it.message == r.message } }

    fun enable() {
        busy = true
        refused = emptyList()
        scope.launch {
            try {
                // A copy already on is cancelled and replaced in the same step (reference f4066543).
                onEnabled(gateway.enable(masterId, replace = preview?.live != null, reason = reason))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val found = (e as? ScheduleError)?.problems.orEmpty()
                if (found.isNotEmpty()) refused = found else onError(scheduleErrorText(e, ScheduleCopy.ENABLE_FAILED))
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.testTag("enable-dialog"),
        title = { Text(ScheduleCopy.enableTitle(masterName), Modifier.testTag("enable-title")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(ScheduleCopy.ENABLE_BODY)
                p?.live?.let { live ->
                    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = MaterialTheme.shapes.small) {
                        Text(ScheduleCopy.replaceLive(live.label, p.revision), Modifier.fillMaxWidth().padding(12.dp).testTag("enable-replace"))
                    }
                }
                if (p == null) {
                    Text(
                        ScheduleCopy.CHECKING, Modifier.testTag("enable-checking"),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (p != null && p.firstStarts.isNotEmpty()) {
                    Column(Modifier.testTag("enable-starts"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(ScheduleCopy.FIRST_FIRE_TIMES, fontWeight = FontWeight.Medium)
                        p.firstStarts.take(PREVIEW_FIRE_TIMES).forEachIndexed { i, t ->
                            Text(formatInZone(t.toEpochMilli(), p.zone), Modifier.testTag("enable-start:$i"))
                        }
                        Text(
                            ScheduleCopy.enableZone(p.zone.id), Modifier.testTag("enable-zone"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (p != null && p.warnings.isNotEmpty()) {
                    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = MaterialTheme.shapes.small) {
                        Column(Modifier.fillMaxWidth().padding(12.dp).testTag("enable-warnings")) {
                            Text(ScheduleCopy.WARNINGS, fontWeight = FontWeight.Medium)
                            p.warnings.forEachIndexed { i, w -> Text(w, Modifier.testTag("enable-warning:$i")) }
                        }
                    }
                }
                if (problems.isNotEmpty()) {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.small) {
                        Column(Modifier.fillMaxWidth().padding(12.dp).testTag("enable-problems")) {
                            Text(ScheduleCopy.CANNOT_ENABLE, fontWeight = FontWeight.Medium)
                            problems.forEachIndexed { i, pr ->
                                Text(ScheduleCopy.problem(describePath(pr.path), pr.message), Modifier.testTag("enable-problem:$i"))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { enable() },
                enabled = !busy && p != null && p.problems.isEmpty(),
                modifier = Modifier.testTag("enable-confirm"),
            ) { Text(p?.live?.let { ScheduleCopy.cancelAndEnable(it.label) } ?: ScheduleCopy.ENABLE_SCHEDULE) }
        },
        dismissButton = {
            TextButton(onClick = onClose, modifier = Modifier.testTag("enable-cancel")) { Text(ScheduleCopy.CANCEL) }
        },
    )
}
