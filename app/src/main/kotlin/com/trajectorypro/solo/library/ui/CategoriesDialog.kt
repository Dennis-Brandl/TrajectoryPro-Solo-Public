package com.trajectorypro.solo.library.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.CategoryNameException
import com.trajectorypro.solo.library.store.MAX_CATEGORY_NAME
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

const val CATEGORY_TAKEN = "A category with that name already exists."
const val CATEGORY_RESERVED = "Choose a different name."

/**
 * The inline error for a refused category name (L9). Name taken and the reserved `Uncategorized`
 * have their own copy; the length rule never reaches here because the confirm button stays disabled.
 */
fun categoryNameError(e: CategoryNameException): String {
    val m = e.message.orEmpty()
    return when {
        m.contains("already exists") -> CATEGORY_TAKEN
        m.contains("reserved") -> CATEGORY_RESERVED
        else -> m
    }
}

/**
 * A name field with a confirm button. [onSubmit] gets the trimmed name; a [CategoryNameException]
 * it throws shows inline and keeps the dialog open, and so does any other failure (as [SAVE_ERROR]).
 */
@Composable
fun CategoryNameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onSubmit: suspend (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val trimmed = text.trim()
    val valid = trimmed.isNotEmpty() && trimmed.length <= MAX_CATEGORY_NAME
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it; error = null },
                singleLine = true,
                label = { Text("Category name") },
                isError = error != null,
                supportingText = error?.let { { Text(it, modifier = Modifier.testTag("category-error")) } },
                modifier = Modifier.fillMaxWidth().testTag("category-name"),
            )
        },
        confirmButton = {
            TextButton(
                enabled = valid && !busy,
                modifier = Modifier.testTag("category-confirm"),
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            onSubmit(trimmed)
                            onDismiss()
                        } catch (e: CategoryNameException) {
                            error = categoryNameError(e)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            android.util.Log.e("Library", "category save failed", e)
                            error = SAVE_ERROR
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Create, rename and delete categories; deleting asks first and leaves the workflows alone.
 * Create and rename failures show inline in the name dialog. [onDelete] should report its own
 * failures (the Library screen wraps it in [guarded] to show [SAVE_ERROR]); one that still throws
 * is only logged here, never allowed to end the process.
 */
@Composable
fun CategoriesDialog(
    categories: List<Category>,
    onCreate: suspend (String) -> Unit,
    onRename: suspend (Long, String) -> Unit,
    onDelete: suspend (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    var creating by rememberSaveable { mutableStateOf(false) }
    var renamingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var deletingId by rememberSaveable { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Categories") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (categories.isEmpty()) Text("No categories yet.", style = MaterialTheme.typography.bodyMedium)
                categories.forEach { c ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(c.name, Modifier.weight(1f).padding(end = 8.dp))
                        TextButton(onClick = { renamingId = c.id }, modifier = Modifier.testTag("rename:${c.id}")) { Text("Rename") }
                        TextButton(onClick = { deletingId = c.id }, modifier = Modifier.testTag("delete-category:${c.id}")) { Text("Delete") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { creating = true }, modifier = Modifier.testTag("new-category")) { Text("New category") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )

    if (creating) CategoryNameDialog("New category", "", "Create", onCreate, onDismiss = { creating = false })
    categories.firstOrNull { it.id == renamingId }?.let { c ->
        CategoryNameDialog("Rename category", c.name, "Rename", { onRename(c.id, it) }, onDismiss = { renamingId = null })
    }
    categories.firstOrNull { it.id == deletingId }?.let { c ->
        AlertDialog(
            onDismissRequest = { deletingId = null },
            title = { Text("Delete category?") },
            text = { Text("Delete \"${c.name}\"? The workflows in it stay in the library.") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("confirm-delete-category"),
                    onClick = { deletingId = null; scope.launch { guarded(onError = {}) { onDelete(c.id) } } },
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deletingId = null }) { Text("Cancel") } },
        )
    }
}

/**
 * [CategoriesDialog] on its own, for a screen that does not otherwise hold the category list (Settings):
 * it reads the categories from [gateway], reads them again after every change, and reports a failed
 * read ([LOAD_ERROR]) or delete ([SAVE_ERROR]) in a dialog of its own.
 */
@Composable
fun CategoriesManager(gateway: LibraryGateway, onDismiss: () -> Unit) {
    var rev by remember { mutableIntStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val categories by produceState(emptyList<Category>(), gateway, rev) {
        guarded(onError = { errorMessage = LOAD_ERROR }) { value = gateway.categories() }
    }
    CategoriesDialog(
        categories = categories,
        onCreate = { gateway.createCategory(it); rev++ },
        onRename = { id, name -> gateway.renameCategory(id, name); rev++ },
        onDelete = { id -> guarded(onError = { errorMessage = SAVE_ERROR }) { gateway.deleteCategory(id); rev++ } },
        onDismiss = onDismiss,
    )
    errorMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { errorMessage = null },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { errorMessage = null }) { Text("OK") } },
        )
    }
}
