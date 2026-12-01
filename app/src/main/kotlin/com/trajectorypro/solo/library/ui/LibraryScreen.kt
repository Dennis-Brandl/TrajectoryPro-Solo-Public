package com.trajectorypro.solo.library.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.importing.Messages
import com.trajectorypro.solo.library.search.matches
import com.trajectorypro.solo.voice.VoiceButton
import com.trajectorypro.solo.voice.VoiceMessage
import com.trajectorypro.solo.voice.rememberSpeechSource
import com.trajectorypro.solo.library.store.Category
import kotlinx.coroutines.flow.catch

const val EMPTY_LIBRARY = "No workflows yet. Import a .WFmasterX, .WFmaster or .WFlibX file."

/** Category filter: everything, lineages with no category, or one category. */
sealed interface CategoryFilter {
    data object All : CategoryFilter
    data object Uncategorized : CategoryFilter
    data class Only(val id: Long) : CategoryFilter
}

/**
 * L10: every term must be in the folded name, description, library name or category names of the
 * lineage's default version; then the chip filter. Keeps the repository order (folded name).
 */
fun filterLineages(all: List<LineageView>, query: String, filter: CategoryFilter): List<LineageView> = all.filter { l ->
    val inCategory = when (filter) {
        CategoryFilter.All -> true
        CategoryFilter.Uncategorized -> l.categories.isEmpty()
        is CategoryFilter.Only -> l.categories.any { it.id == filter.id }
    }
    val d = l.defaultVersion
    inCategory && matches(query, listOf(d.name, d.description.orEmpty(), d.libraryName.orEmpty()) + l.categories.map { it.name })
}

private const val UNCATEGORIZED_ID = -1L

/** The plain Library screen (Plan 5 folds it into the Available tab). */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(
    gateway: LibraryGateway,
    importFlow: ImportFlow,
    onStart: (Long) -> Unit = {},
    /** Opens a new Master Schedule with this lineage as its first item (Plan 6); null hides Schedule. */
    onSchedule: ((oid: String) -> Unit)? = null,
) {
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val lineageFlow = remember(gateway) {
        gateway.lineages.catch { android.util.Log.e("Library", "lineages failed", it); errorMessage = LOAD_ERROR }
    }
    val lineages by lineageFlow.collectAsState(initial = emptyList())
    var categoryRev by remember { mutableIntStateOf(0) }
    val categories by produceState(emptyList<Category>(), lineages, categoryRev) {
        guarded(onError = { errorMessage = LOAD_ERROR }) { value = gateway.categories() }
    }
    var query by rememberSaveable { mutableStateOf("") }
    val speech = rememberSpeechSource()
    var voiceMessage by remember { mutableStateOf<String?>(null) }
    var filterId by rememberSaveable { mutableStateOf<Long?>(null) } // null = All
    var selectedOid by rememberSaveable { mutableStateOf<String?>(null) }
    var showCategories by rememberSaveable { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(OpenWorkflowFiles()) { uris -> importFlow.start(uris) }

    val fid = filterId
    val filter = when (fid) {
        null -> CategoryFilter.All
        UNCATEGORIZED_ID -> CategoryFilter.Uncategorized
        else -> CategoryFilter.Only(fid)
    }
    // A filter on a deleted category falls back to All.
    if (filter is CategoryFilter.Only && categories.none { it.id == filter.id } && categories.isNotEmpty()) filterId = null

    val selected = selectedOid?.let { oid -> lineages.firstOrNull { it.oid == oid } }
    if (selectedOid != null && selected == null && lineages.isNotEmpty()) selectedOid = null // its last version was deleted

    if (selected != null) {
        LibraryDetail(
            gateway, selected, categories,
            onCategoriesChanged = { categoryRev++ }, onError = { errorMessage = it }, onBack = { selectedOid = null }, onStart = onStart,
            onSchedule = onSchedule?.let { f -> { f(selected.oid) } },
        )
    } else {
        run {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        placeholder = { Text("Search") },
                        trailingIcon = { VoiceButton(speech, { query = it }, onMessage = { voiceMessage = it }) },
                        supportingText = voiceMessage?.let { m -> { VoiceMessage(m, padded = false) } },
                        modifier = Modifier.weight(1f).testTag("search"),
                    )
                    TextButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.testTag("import")) { Text("Import") }
                    Box {
                        TextButton(
                            onClick = { menuOpen = true },
                            modifier = Modifier.semantics { contentDescription = "More options" }.testTag("overflow"),
                        ) { Text("⋮") }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text("Categories") }, onClick = { menuOpen = false; showCategories = true })
                        }
                    }
                }
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = filterId == null, onClick = { filterId = null }, label = { Text("All") }, modifier = Modifier.testTag("chip:all"))
                    FilterChip(
                        selected = filterId == UNCATEGORIZED_ID, onClick = { filterId = UNCATEGORIZED_ID },
                        label = { Text("Uncategorized") }, modifier = Modifier.testTag("chip:uncategorized"),
                    )
                    categories.forEach { c ->
                        FilterChip(selected = filterId == c.id, onClick = { filterId = c.id }, label = { Text(c.name) }, modifier = Modifier.testTag("chip:${c.id}"))
                    }
                }
                val shown = filterLineages(lineages, query, filter)
                if (lineages.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(EMPTY_LIBRARY, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("empty"))
                    }
                } else if (shown.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) { Text("No matching workflows.") }
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(shown, key = { it.oid }) { l ->
                            LineageRow(l, onClick = { selectedOid = l.oid })
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }

    if (showCategories) {
        CategoriesDialog(
            categories = categories,
            onCreate = { gateway.createCategory(it); categoryRev++ },
            onRename = { id, name -> gateway.renameCategory(id, name); categoryRev++ },
            onDelete = { id -> guarded(onError = { errorMessage = SAVE_ERROR }) { gateway.deleteCategory(id); categoryRev++ } },
            onDismiss = { showCategories = false },
        )
    }
    errorMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { errorMessage = null },
            text = { Text(msg, modifier = Modifier.testTag("library-error")) },
            confirmButton = { TextButton(onClick = { errorMessage = null }) { Text("OK") } },
        )
    }
    // The import dialog is hosted by the app shell, so it shows on every route.
}

@Composable
private fun LineageRow(l: LineageView, onClick: () -> Unit) {
    val d = l.defaultVersion
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp).testTag("row:${l.oid}")) {
        Text(d.name, style = MaterialTheme.typography.titleMedium)
        val second = listOfNotNull(d.libraryName?.takeIf { it.isNotBlank() }, "v${d.key.version}").joinToString(" · ")
        Text(second, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
            if (d.key.state != "Effective") Badge(d.key.state)
            if (d.needsV2Reasons.isNotEmpty()) Badge(Messages.NEEDS_V2_BADGE)
            if (l.otherVersions > 0) Text("+${l.otherVersions} versions", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun Badge(text: String) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(text, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium)
    }
}
