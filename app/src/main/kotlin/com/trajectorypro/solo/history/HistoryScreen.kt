package com.trajectorypro.solo.history

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

const val EMPTY_HISTORY = "No finished runs yet."
const val HISTORY_CAPPED = "Showing the newest 500 runs."
private const val LOAD_FAILED = "Could not load this screen."

/**
 * The History tab: search, Result and category chips, and the finished runs and schedule passes grouped by day.
 * [onOpen] opens a run's record, [onOpenPass] a pass's.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HistoryScreen(vm: HistoryViewModel, onOpen: (historyId: String) -> Unit, onOpenPass: (passId: String) -> Unit = {}) {
    val load by vm.load.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    val category by vm.category.collectAsStateWithLifecycle()
    val categories by vm.categories.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize().testTag("screen:history")) {
        OutlinedTextField(
            value = query,
            onValueChange = { vm.query.value = it },
            singleLine = true,
            placeholder = { Text("Search by workflow") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("history-search"),
        )
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ResultFilter.entries.forEach { f ->
                FilterChip(
                    selected = result == f, onClick = { vm.result.value = f }, label = { Text(f.label) },
                    modifier = Modifier.testTag("result:${f.tag}"),
                )
            }
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = category == CategoryChoice.All, onClick = { vm.category.value = CategoryChoice.All },
                label = { Text("All") }, modifier = Modifier.testTag("category:all"),
            )
            FilterChip(
                selected = category == CategoryChoice.Uncategorized, onClick = { vm.category.value = CategoryChoice.Uncategorized },
                label = { Text("Uncategorized") }, modifier = Modifier.testTag("category:uncategorized"),
            )
            categories.forEach { c ->
                FilterChip(
                    selected = category == CategoryChoice.Only(c.id), onClick = { vm.category.value = CategoryChoice.Only(c.id) },
                    label = { Text(c.name) }, modifier = Modifier.testTag("category:${c.id}"),
                )
            }
        }
        Box(Modifier.fillMaxSize()) {
            when (val l = load) {
                HistoryLoad.Loading -> Text("Loading…", Modifier.padding(16.dp))
                HistoryLoad.Failed -> Text(LOAD_FAILED, Modifier.padding(16.dp).testTag("history-error"))
                is HistoryLoad.Loaded -> LazyColumn(
                    Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(16.dp),
                ) {
                    if (l.capped) item(key = "cap") {
                        Text(
                            HISTORY_CAPPED, Modifier.testTag("history-cap"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (l.groups.isEmpty()) item(key = "empty") {
                        Text(EMPTY_HISTORY, Modifier.padding(top = 16.dp).testTag("history-empty"))
                    }
                    l.groups.forEachIndexed { i, g ->
                        item(key = "day:$i:${g.label}") {
                            Text(g.label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp).testTag("day:$i"))
                        }
                        items(g.rows, key = { it.key }) { row ->
                            when (row) {
                                is HistoryRowView -> HistoryRow(row, onOpen)
                                is PassRowView -> PassRow(row, onOpenPass)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(row: HistoryRowView, onOpen: (String) -> Unit) {
    Card(Modifier.fillMaxWidth().clickable { onOpen(row.id) }.testTag("history:${row.id}")) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    row.title, Modifier.weight(1f, fill = false).testTag("htitle:${row.id}"),
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(row.result, Modifier.testTag("hresult:${row.id}"), style = MaterialTheme.typography.labelLarge)
            }
            Text(
                row.meta, Modifier.testTag("hmeta:${row.id}"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            row.scheduleLabel?.let { label -> // S9: a scheduled run names its schedule and occurrence
                Text(
                    label, Modifier.testTag("hschedule:${row.id}"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** A schedule pass (MissionXO's pass row): an outlined card, "Schedule {name}", Done / Problems, and its outcome line. */
@Composable
private fun PassRow(row: PassRowView, onOpen: (String) -> Unit) {
    OutlinedCard(
        Modifier.fillMaxWidth().clickable(onClickLabel = "Open schedule pass") { onOpen(row.id) }
            .semantics { contentDescription = "Schedule pass ${row.passTitle}" }
            .testTag("history-pass:${row.id}"),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    row.title, Modifier.weight(1f, fill = false).testTag("ptitle:${row.id}"),
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    row.result, Modifier.testTag("presult:${row.id}"), style = MaterialTheme.typography.labelLarge,
                    color = if (row.problems) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                row.meta, Modifier.testTag("pmeta:${row.id}"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
