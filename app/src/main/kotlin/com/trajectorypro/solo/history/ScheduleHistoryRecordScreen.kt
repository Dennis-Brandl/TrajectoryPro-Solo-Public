package com.trajectorypro.solo.history

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.trajectorypro.solo.schedule.ui.RunLink

/**
 * One completed schedule pass from History (port of Commander's `ScheduleHistoryRecord` in the phone layout of
 * MissionXO's `SchedulePassDetail`): the pass's header, then each workflow with its name and version, how it ended,
 * its run label, times, failure detail and starting values. A run label opens the run ([onOpenRun], instance id)
 * while it is live, else its History record ([onOpenHistory], history id).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleHistoryRecordScreen(
    vm: ScheduleHistoryRecordViewModel,
    onBack: () -> Unit,
    onOpenRun: (instanceId: String) -> Unit,
    onOpenHistory: (historyId: String) -> Unit,
) {
    val load by vm.load.collectAsStateWithLifecycle()
    val view = (load as? PassLoad.Loaded)?.view
    Column(Modifier.fillMaxSize().testTag("screen:history-pass")) {
        TopAppBar(
            modifier = Modifier.testTag("appbar"),
            navigationIcon = {
                IconButton(onClick = onBack, modifier = Modifier.testTag("pass-back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            },
            title = {
                Text(view?.title ?: PASS_FALLBACK_TITLE, Modifier.testTag("pass-title"), maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
        )
        when (load) {
            PassLoad.Loading -> Text("Loading…", Modifier.padding(16.dp))
            PassLoad.Failed -> Text(
                RECORD_LOAD_FAILED, Modifier.padding(16.dp).testTag("pass-error"), color = MaterialTheme.colorScheme.error,
            )
            is PassLoad.Loaded -> view?.let { Pass(it, onOpenRun, onOpenHistory) }
        }
    }
}

@Composable
private fun Pass(v: PassView, onOpenRun: (String) -> Unit, onOpenHistory: (String) -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize().testTag("pass-list"), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    PASS_DESCRIPTION, Modifier.padding(bottom = 6.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                v.header.forEach { (label, value) ->
                    Row {
                        Text(label, Modifier.width(96.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(value, Modifier.weight(1f).testTag("pass-value:$label"), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Text(
                    v.zoneLine, Modifier.padding(top = 4.dp).testTag("pass-zone"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        itemsIndexed(v.workflows, key = { i, _ -> "wf:$i" }) { i, w -> WorkflowCard(i, w, onOpenRun, onOpenHistory) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkflowCard(i: Int, w: PassWorkflowView, onOpenRun: (String) -> Unit, onOpenHistory: (String) -> Unit) {
    OutlinedCard(
        Modifier.fillMaxWidth().padding(start = (minOf(w.depth, 6) * 20).dp).testTag("pass-workflow:$i"),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(w.name, Modifier.weight(1f).testTag("pass-wf-name:$i"), style = MaterialTheme.typography.titleSmall)
                Text(w.result, Modifier.testTag("pass-wf-result:$i"), style = MaterialTheme.typography.labelLarge)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.Center) {
                w.label?.let { label ->
                    val open: (() -> Unit)? = when (val l = w.link) {
                        is RunLink.Live -> { { onOpenRun(l.instanceId) } }
                        is RunLink.Record -> { { onOpenHistory(l.historyId) } }
                        null -> null
                    }
                    Text(
                        label,
                        (if (open != null) Modifier.heightIn(min = 48.dp).clickable(onClickLabel = "Open $label", onClick = open) else Modifier)
                            .testTag("pass-wf-label:$i"),
                        style = MaterialTheme.typography.bodyMedium,
                        textDecoration = if (open != null) TextDecoration.Underline else null,
                    )
                }
                w.started?.let { Muted(it, "pass-wf-started:$i") }
                w.finished?.let { Muted(it, "pass-wf-finished:$i") }
            }
            w.detail?.let {
                Text(it, Modifier.testTag("pass-wf-detail:$i"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (w.values.isNotEmpty()) {
                Column(Modifier.padding(top = 4.dp)) {
                    w.values.forEach { (k, value) ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(k, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                value, Modifier.weight(1f).testTag("pass-wf-value:$i:$k"),
                                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Muted(text: String, tag: String) =
    Text(text, Modifier.testTag(tag), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
