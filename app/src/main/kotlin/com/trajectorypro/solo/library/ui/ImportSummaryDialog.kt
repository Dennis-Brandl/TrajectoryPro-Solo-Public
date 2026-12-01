package com.trajectorypro.solo.library.ui

import android.widget.Toast
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.library.importing.Decision
import com.trajectorypro.solo.library.importing.ImportStatus
import com.trajectorypro.solo.library.importing.ImportSummary
import com.trajectorypro.solo.library.importing.Messages
import com.trajectorypro.solo.library.importing.PlanItem
import com.trajectorypro.solo.library.importing.SummaryItem
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category

/** The dialog for [flow]'s current state; nothing is shown while Idle. */
@Composable
fun ImportSummaryDialog(flow: ImportFlow) {
    val state by flow.state.collectAsState()
    val notice by flow.notice.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(notice) {
        notice?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            flow.noticeShown()
        }
    }
    ImportSummaryDialog(state, flow::confirm, flow::dismiss)
}

@Composable
fun ImportSummaryDialog(
    state: ImportUiState,
    onConfirm: (replace: Set<EntryKey>, categories: Set<Long>) -> Unit,
    onDismiss: () -> Unit,
) {
    when (state) {
        ImportUiState.Idle -> Unit
        ImportUiState.Reading, ImportUiState.Committing -> AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = { Text(if (state == ImportUiState.Reading) "Reading files" else "Importing") },
            text = { CircularProgressIndicator() },
        )
        is ImportUiState.Review -> ReviewDialog(state, onConfirm, onDismiss)
        is ImportUiState.Done -> DoneDialog(state.summary, onDismiss)
        is ImportUiState.Error -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Import workflows") },
            text = { Text(state.message) },
            confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewDialog(
    state: ImportUiState.Review,
    onConfirm: (Set<EntryKey>, Set<Long>) -> Unit,
    onDismiss: () -> Unit,
) {
    var replace by remember { mutableStateOf(emptySet<EntryKey>()) }
    var chosen by rememberSaveable { mutableStateOf(emptySet<Long>()) }
    val importable = state.plan.items.any { it.decision is Decision.New } || replace.isNotEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import workflows") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                state.plan.items.forEach { item ->
                    ReviewItem(item, item.key in replace) { checked ->
                        val key = item.key ?: return@ReviewItem
                        replace = if (checked) replace + key else replace - key
                    }
                }
                if (state.categories.isNotEmpty()) {
                    Text("Categories for new workflows", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.categories.forEach { c: Category ->
                            FilterChip(
                                selected = c.id in chosen,
                                onClick = { chosen = if (c.id in chosen) chosen - c.id else chosen + c.id },
                                label = { Text(c.name) },
                                modifier = Modifier.testTag("category:${c.id}"),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(replace, chosen) }, enabled = importable) { Text("Import") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ReviewItem(item: PlanItem, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Column(Modifier.testTag("item:${item.workflowName}")) {
        Text(item.workflowName.ifEmpty { item.file.orEmpty() }, style = MaterialTheme.typography.titleSmall)
        item.key?.let { Text("Version ${it.version} ${it.state}", style = MaterialTheme.typography.bodySmall) }
        when (val d = item.decision) {
            Decision.New -> Text("New")
            Decision.Identical -> Text(Messages.IDENTICAL)
            is Decision.ReplaceOffered -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = onChecked,
                        enabled = d.liveRuns == 0,
                        modifier = Modifier.testTag("replace:${item.key?.oid}"),
                    )
                    Text("Replace")
                }
                if (d.liveRuns > 0) Text(Messages.replaceBlocked(d.liveRuns), style = MaterialTheme.typography.bodySmall)
            }
            Decision.RefusedReleased -> Text(item.key?.let { Messages.released(it.version, it.state) } ?: "")
            is Decision.Invalid -> Text(Messages.invalid(d.message))
            Decision.TooLarge -> Text(Messages.SPEC_TOO_LARGE)
            Decision.DuplicateInPackage -> Text(Messages.DUPLICATE_IN_PACKAGE)
            is Decision.FileRefused -> Text(Messages.refusal(d.reason))
        }
        if (item.needsV2Reasons.isNotEmpty()) Text(Messages.NEEDS_V2_BADGE, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun DoneDialog(summary: ImportSummary, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import finished") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                summary.items.forEach { DoneItem(it) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
    )
}

@Composable
private fun DoneItem(item: SummaryItem) {
    var open by rememberSaveable { mutableStateOf(false) }
    val hasDetails = item.needsV2Reasons.isNotEmpty() || item.warnings.isNotEmpty() ||
        item.envWarnings.isNotEmpty() || item.envConflicts.isNotEmpty()
    Column(Modifier.testTag("done:${item.name}")) {
        Text(item.name, style = MaterialTheme.typography.titleSmall)
        Text(statusLabel(item.status), style = MaterialTheme.typography.bodySmall)
        item.message?.let { Text(it) }
        if (hasDetails) {
            TextButton(onClick = { open = !open }) { Text("Details") }
            if (open) Column(Modifier.padding(start = 8.dp)) {
                if (item.needsV2Reasons.isNotEmpty()) {
                    Text(Messages.NEEDS_V2_BADGE, style = MaterialTheme.typography.labelMedium)
                    item.needsV2Reasons.forEach { Text(it) }
                }
                item.warnings.forEach { Text(it) }
                item.envWarnings.forEach { Text(it) }
                item.envConflicts.forEach { Text(it.message) }
            }
        }
    }
}

private fun statusLabel(s: ImportStatus) = when (s) {
    ImportStatus.LOADED -> "Loaded"
    ImportStatus.ALREADY_PRESENT -> "Already loaded"
    ImportStatus.REPLACED -> "Replaced"
    ImportStatus.REFUSED -> "Not imported"
    ImportStatus.FAILED -> "Failed"
}
