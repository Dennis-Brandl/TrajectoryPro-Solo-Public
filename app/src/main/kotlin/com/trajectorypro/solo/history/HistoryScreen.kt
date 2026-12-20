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
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import kotlinx.coroutines.launch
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
 * [onOpen] opens a run's record, [onOpenPass] a pass's. A row swiped left is deleted after a question; "Delete older
 * records" deletes the rows of the current search that finished before a date (design 2026-12-19).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HistoryScreen(vm: HistoryViewModel, onOpen: (historyId: String) -> Unit, onOpenPass: (passId: String) -> Unit = {}) {
    val load by vm.load.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    val category by vm.category.collectAsStateWithLifecycle()
    val categories by vm.categories.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    /** The list key of the row whose delete is being asked about. */
    var pendingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var olderOpen by rememberSaveable { mutableStateOf(false) }
    // Not saved: a delete still running when the screen is rebuilt (rotation) finishes without it, and a saved
    // "busy" would leave the dialog locked.
    var busy by remember { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    fun finished(outcome: DeleteOutcome) {
        busy = false
        error = when (outcome) {
            DeleteOutcome.DONE -> null
            DeleteOutcome.NOTHING_REMOVED -> DELETE_FAILED
            DeleteOutcome.PARTLY_REMOVED -> DELETE_PARTLY_FAILED
        }
    }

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
        TextButton(
            onClick = { olderOpen = true },
            modifier = Modifier.align(Alignment.End).padding(horizontal = 8.dp).testTag("delete-older"),
        ) { Text(DELETE_OLDER) }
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
                            val askDelete = { pendingKey = row.key }
                            SwipeToDelete(onDelete = askDelete) {
                                when (row) {
                                    is HistoryRowView -> HistoryRow(row, onOpen, askDelete)
                                    is PassRowView -> PassRow(row, onOpenPass, askDelete)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingKey?.let { key ->
        DeleteRecordDialog(
            busy = busy,
            onConfirm = {
                // A row that left the list meanwhile is already gone: nothing to delete.
                val entry = (load as? HistoryLoad.Loaded)?.groups?.firstNotNullOfOrNull { g -> g.rows.firstOrNull { it.key == key } }
                if (entry == null) {
                    pendingKey = null
                } else {
                    busy = true
                    scope.launch {
                        val outcome = vm.delete(entry)
                        pendingKey = null
                        finished(outcome)
                    }
                }
            },
            onDismiss = { pendingKey = null },
        )
    }
    if (olderOpen) {
        DeleteOlderDialog(
            today = vm.today(),
            searchKey = Triple(query, result, category),
            busy = busy,
            count = vm::countOlder,
            onConfirm = { day ->
                busy = true
                scope.launch {
                    val outcome = vm.deleteOlder(day)
                    olderOpen = false
                    finished(outcome)
                }
            },
            onDismiss = { olderOpen = false },
        )
    }
    error?.let { DeleteErrorDialog(it, onDismiss = { error = null }) }
}

/**
 * A row that can be swiped left to ask for its delete. The row never leaves by the swipe itself: it snaps back and
 * [onDelete] opens the question. Screen readers get the same as a "Delete" action on the row itself ([deleteAction]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeToDelete(onDelete: () -> Unit, content: @Composable () -> Unit) {
    val ask by rememberUpdatedState(onDelete)
    val state = rememberSwipeToDismissBoxState()
    val scope = rememberCoroutineScope()
    SwipeToDismissBox(
        state = state,
        enableDismissFromStartToEnd = false,
        onDismiss = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) ask()
            scope.launch { state.reset() } // the row comes back; the question decides
        },
        backgroundContent = {
            // Drawn only while swiping, so it never shows around the card's rounded corners.
            if (state.dismissDirection == SwipeToDismissBoxValue.EndToStart) {
                Box(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.errorContainer, CardDefaults.shape).padding(horizontal = 16.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer) }
            }
        },
    ) { content() }
}

/** The "Delete" action a screen reader offers on a row (the row is the node it focuses). */
private fun Modifier.deleteAction(onDelete: () -> Unit): Modifier =
    semantics { customActions = listOf(CustomAccessibilityAction("Delete") { onDelete(); true }) }

@Composable
private fun HistoryRow(row: HistoryRowView, onOpen: (String) -> Unit, onDelete: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable { onOpen(row.id) }.deleteAction(onDelete).testTag("history:${row.id}")) {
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
private fun PassRow(row: PassRowView, onOpen: (String) -> Unit, onDelete: () -> Unit) {
    OutlinedCard(
        Modifier.fillMaxWidth().clickable(onClickLabel = "Open schedule pass") { onOpen(row.id) }
            .semantics { contentDescription = "Schedule pass ${row.passTitle}" }
            .deleteAction(onDelete)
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
