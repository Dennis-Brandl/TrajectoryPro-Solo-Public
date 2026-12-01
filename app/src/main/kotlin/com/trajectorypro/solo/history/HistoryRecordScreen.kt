package com.trajectorypro.solo.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

const val RECORD_LOAD_FAILED = "Could not load the record"

/** One finished run's record (`history/{historyId}`): header, starting parameters, step log and outputs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryRecordScreen(vm: HistoryRecordViewModel, onBack: () -> Unit) {
    val load by vm.load.collectAsStateWithLifecycle()
    val view = (load as? RecordLoad.Loaded)?.view
    Column(Modifier.fillMaxSize().testTag("screen:history-record")) {
        TopAppBar(
            modifier = Modifier.testTag("appbar"),
            navigationIcon = {
                IconButton(onClick = onBack, modifier = Modifier.testTag("record-back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            },
            title = {
                Text(view?.title ?: "History", Modifier.testTag("record-title"), maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
        )
        when (load) {
            RecordLoad.Loading -> Text("Loading…", Modifier.padding(16.dp))
            RecordLoad.Failed -> Text(RECORD_LOAD_FAILED, Modifier.padding(16.dp).testTag("record-error"))
            is RecordLoad.Loaded -> view?.let { Record(it) }
        }
    }
}

@Composable
private fun Record(v: RecordView) {
    LazyColumn(Modifier.fillMaxSize().testTag("record-list"), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                v.header.forEach { (label, value) ->
                    Row {
                        Text(label, Modifier.width(112.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(value, Modifier.testTag("value:$label"), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Text(
                    v.zoneLine, Modifier.padding(top = 4.dp).testTag("record-zone"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item(key = "params") { Section("Starting parameters", v.startingParams, "record-params") }
        item(key = "log-h") { Heading("Step log") }
        itemsIndexed(v.log, key = { i, e -> "log:$i:${e.key}" }) { _, e -> LogRow(e) }
        item(key = "outputs") { Section("Outputs", v.outputs, "record-outputs") }
    }
}

@Composable
private fun Heading(text: String) =
    Text(text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))

@Composable
private fun Section(title: String, body: String, tag: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Heading(title)
        Text(body, Modifier.testTag(tag), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun LogRow(e: LogEntry) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            e.time, Modifier.testTag("log-time:${e.key}"),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(e.text, Modifier.weight(1f, fill = false).testTag("log-name:${e.key}"), style = MaterialTheme.typography.bodyLarge)
            e.result?.let { Text(it, Modifier.testTag("log-result:${e.key}"), style = MaterialTheme.typography.labelLarge) }
        }
        e.inLine?.let { Text(it, Modifier.testTag("log-in:${e.key}"), style = MaterialTheme.typography.bodySmall) }
        e.outLine?.let { Text(it, Modifier.testTag("log-out:${e.key}"), style = MaterialTheme.typography.bodySmall) }
        e.enteredLine?.let { Text(it, Modifier.testTag("log-entered:${e.key}"), style = MaterialTheme.typography.bodySmall) }
        e.signatures.forEach { (id, line) ->
            Text(line, Modifier.testTag("sig:$id"), style = MaterialTheme.typography.bodySmall)
        }
        HorizontalDivider(Modifier.padding(top = 6.dp))
    }
}
