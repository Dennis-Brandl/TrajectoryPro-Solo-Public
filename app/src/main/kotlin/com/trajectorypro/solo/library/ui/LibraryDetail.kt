package com.trajectorypro.solo.library.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.importing.DeleteOutcome
import com.trajectorypro.solo.library.importing.Messages
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.MasterSummary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

private fun importedOn(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

/**
 * One lineage: its text, every version (newest first) with delete, and the categories checklist.
 * Each version has Start (Plan 5); the default version also has Schedule (Plan 6), when [onSchedule] is given. [categories] is every category; [onCategoriesChanged]
 * tells the screen to reload it after one is created here.
 */
@Composable
fun LibraryDetail(
    gateway: LibraryGateway,
    lineage: LineageView,
    categories: List<Category>,
    onCategoriesChanged: () -> Unit,
    /** Shows a plain error ([LOAD_ERROR] or [SAVE_ERROR]); a failed call never ends the process. */
    onError: (String) -> Unit,
    onBack: () -> Unit,
    /** Opens the Start screen of the version with this master id. */
    onStart: (Long) -> Unit = {},
    /** Opens a new Master Schedule with this lineage as its first item; null hides Schedule. */
    onSchedule: (() -> Unit)? = null,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val def = lineage.defaultVersion
    // Reloaded whenever the lineage changes (the list re-emits after every delete or commit).
    val versions by produceState(emptyList<MasterSummary>(), lineage) {
        guarded(onError = { onError(LOAD_ERROR) }) { value = gateway.versions(lineage.oid) }
    }
    var checked by remember(lineage.oid) { mutableStateOf<Set<Long>>(emptySet()) }
    LaunchedEffect(lineage.oid, lineage.categories) {
        guarded(onError = { onError(LOAD_ERROR) }) { checked = gateway.categoriesOf(lineage.oid) }
    }
    var deleting by remember { mutableStateOf<MasterSummary?>(null) }
    var refused by remember { mutableStateOf<String?>(null) }
    var newCategory by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(onClick = onBack, modifier = Modifier.testTag("detail-back")) { Text("Back") }
        Text(def.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("detail-name"))
        def.libraryName?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
        def.description?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

        HorizontalDivider()
        Text("Versions", style = MaterialTheme.typography.titleMedium)
        versions.forEach { v -> VersionRow(
                v, isDefault = v.id == def.id, onStart = { onStart(v.id) }, onDelete = { deleting = v },
                onSchedule = onSchedule.takeIf { v.id == def.id },
            ) }

        HorizontalDivider()
        Text("Categories", style = MaterialTheme.typography.titleMedium)
        categories.forEach { c ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = c.id in checked,
                    onCheckedChange = { on ->
                        val before = checked
                        val next = if (on) checked + c.id else checked - c.id
                        checked = next
                        scope.launch {
                            guarded(onError = { checked = before; onError(SAVE_ERROR) }) { gateway.setCategories(lineage.oid, next) }
                        }
                    },
                    modifier = Modifier.testTag("category-check:${c.id}"),
                )
                Text(c.name)
            }
        }
        TextButton(onClick = { newCategory = true }, modifier = Modifier.testTag("detail-new-category")) { Text("New category…") }
    }

    deleting?.let { v ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this version?") },
            text = { Text("Delete version ${v.key.version} ${v.key.state} of ${v.name}? This cannot be undone.") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("confirm-delete"),
                    onClick = {
                        deleting = null
                        scope.launch {
                            guarded(onError = { onError(SAVE_ERROR) }) {
                                val outcome = gateway.delete(v.id)
                                if (outcome is DeleteOutcome.Refused) refused = outcome.message
                            }
                        }
                    },
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
    refused?.let { msg ->
        AlertDialog(
            onDismissRequest = { refused = null },
            title = { Text("Not deleted") },
            text = { Text(msg, modifier = Modifier.testTag("delete-refused")) },
            confirmButton = { TextButton(onClick = { refused = null }) { Text("OK") } },
        )
    }
    if (newCategory) {
        CategoryNameDialog(
            title = "New category", initial = "", confirmLabel = "Create",
            onSubmit = { name ->
                val id = gateway.createCategory(name)
                val next = checked + id
                checked = next
                gateway.setCategories(lineage.oid, next)
                onCategoriesChanged()
            },
            onDismiss = { newCategory = false },
        )
    }
}

@Composable
private fun VersionRow(v: MasterSummary, isDefault: Boolean, onStart: () -> Unit, onDelete: () -> Unit, onSchedule: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth().testTag("version:${v.id}"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("v${v.key.version} · ${v.key.state}", style = MaterialTheme.typography.bodyLarge)
                Text("Imported ${importedOn(v.importedAt)}", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(
                onClick = onStart, enabled = v.needsV2Reasons.isEmpty(),
                modifier = Modifier.testTag("start-version:${v.id}"),
            ) { Text(if (isDefault) "Start" else "Start this version") }
            // A Needs-v2 workflow cannot be scheduled either: Enable refuses it (S1).
            if (onSchedule != null) {
                TextButton(
                    onClick = onSchedule, enabled = v.needsV2Reasons.isEmpty(),
                    modifier = Modifier.testTag("library-schedule"),
                ) { Text("Schedule") }
            }
            TextButton(onClick = onDelete, modifier = Modifier.testTag("delete-version:${v.id}")) { Text("Delete") }
        }
        if (v.needsV2Reasons.isNotEmpty()) {
            Text(Messages.NEEDS_V2_BADGE, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
            Text(Messages.NEEDS_V2_RUN, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("needs-v2:${v.id}"))
            v.needsV2Reasons.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
        }
        v.warnings.forEach { Text("Warning: $it", style = MaterialTheme.typography.bodySmall) }
    }
}
