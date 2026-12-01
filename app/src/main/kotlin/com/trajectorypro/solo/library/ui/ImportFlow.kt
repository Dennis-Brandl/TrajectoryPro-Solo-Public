package com.trajectorypro.solo.library.ui

import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.trajectorypro.solo.SoloApplication
import com.trajectorypro.solo.library.LazyLibraryGateway
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.importing.ImportPlan
import com.trajectorypro.solo.library.importing.ImportSummary
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface ImportUiState {
    data object Idle : ImportUiState
    data object Reading : ImportUiState

    /** [categories] are the existing categories the operator may apply to the new lineages. */
    data class Review(val plan: ImportPlan, val categories: List<Category> = emptyList()) : ImportUiState
    data object Committing : ImportUiState
    data class Done(val summary: ImportSummary) : ImportUiState

    /** plan or commit threw (a refusal is an item of the plan, not an error); [message] is plain text. */
    data class Error(val message: String) : ImportUiState
}

/**
 * Drives one import: [start] plans the picked files, the dialog shows [ImportUiState.Review],
 * [confirm] commits exactly the given replace keys and categories, [dismiss] discards.
 *
 * Discarding staged blobs (dismiss in Review, and [onCleared] in Review) runs on a process-wide
 * scope that outlives this ViewModel, so it is not cancelled when the screen goes away.
 * A [start] while a plan or commit is running is queued (Plan 9): its files wait, deduplicated in arrival order, and
 * [notice] says so ([QUEUED]); they are planned as one import when the dialog next closes to Idle (after Review is
 * dismissed, or Done / Error is closed).
 * A file already part of the current import (Reading, Review or Committing) is not queued again.
 * One while in Review discards that plan first; files still queued are planned with it, ahead of it.
 * Queued files still waiting when this ViewModel is cleared are reported through [onQueueDropped] (a toast), not
 * lost silently. An exception from the gateway becomes
 * [ImportUiState.Error]; a file that exhausts the stack or heap is refused on its own by the import
 * service, so no Error escapes plan.
 */
class ImportFlow(
    private val gateway: LibraryGateway,
    private val onQueueDropped: (Int) -> Unit = {},
) : ViewModel() {
    private val _state = MutableStateFlow<ImportUiState>(ImportUiState.Idle)
    val state: StateFlow<ImportUiState> = _state

    private val _notice = MutableStateFlow<String?>(null)

    /** A one-line message for a toast ([QUEUED]); the UI calls [noticeShown] once it is shown. */
    val notice: StateFlow<String?> = _notice

    fun noticeShown() { _notice.value = null }

    /** Files that arrived while an import was Reading or Committing; read on the main thread only. */
    private val pending = LinkedHashSet<Uri>()

    /** The files of the import being read, reviewed or committed; main thread only. */
    private var active: Set<Uri> = emptySet()

    fun start(uris: List<Uri>) {
        val current = _state.value
        if (uris.isEmpty()) return
        if (current is ImportUiState.Reading || current is ImportUiState.Committing) {
            val fresh = uris.filter { it !in active }
            if (fresh.isEmpty()) return
            pending += fresh
            _notice.value = QUEUED
            return
        }
        if (current is ImportUiState.Review) {
            if (pending.isEmpty() && active.containsAll(uris)) return // the same file(s) again: keep this review
            discard(current.plan)
        }
        val files = LinkedHashSet<Uri>(pending).apply { addAll(uris) }.toList()
        pending.clear()
        active = files.toSet()
        _state.value = ImportUiState.Reading
        viewModelScope.launch {
            _state.value = try {
                val plan = gateway.plan(files)
                val cats = runCatching { gateway.categories() }.getOrDefault(emptyList())
                ImportUiState.Review(plan, cats)
            } catch (e: Exception) {
                Log.e(TAG, "plan failed", e)
                ImportUiState.Error(PLAN_FAILED)
            }
        }
    }

    fun confirm(replace: Set<EntryKey>, categories: Set<Long>) {
        val review = _state.value as? ImportUiState.Review ?: return
        _state.value = ImportUiState.Committing
        viewModelScope.launch {
            _state.value = try {
                ImportUiState.Done(gateway.commit(review.plan, replace, categories))
            } catch (e: Exception) {
                Log.e(TAG, "commit failed", e)
                ImportUiState.Error(COMMIT_FAILED)
            }
        }
    }

    /** Closes the dialog; in Review the staged files are discarded. */
    fun dismiss() {
        val current = _state.value
        if (current is ImportUiState.Reading || current is ImportUiState.Committing) return
        if (current is ImportUiState.Review) discard(current.plan)
        _state.value = ImportUiState.Idle
        active = emptySet()
        if (pending.isNotEmpty()) {
            val next = pending.toList()
            pending.clear()
            start(next)
        }
    }

    override fun onCleared() {
        (_state.value as? ImportUiState.Review)?.let { discard(it.plan) }
        if (pending.isNotEmpty()) {
            Log.w(TAG, "${pending.size} queued file(s) not imported")
            onQueueDropped(pending.size)
            pending.clear()
        }
    }

    private fun discard(plan: ImportPlan) {
        cleanupScope.launch { runCatching { gateway.cancel(plan) }.onFailure { Log.e(TAG, "cancel failed", it) } }
    }

    class Factory(private val app: SoloApplication) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = ImportFlow(LazyLibraryGateway { app.library }) { n ->
            Toast.makeText(app, queueDroppedText(n), Toast.LENGTH_LONG).show()
        } as T
    }

    companion object {
        const val PLAN_FAILED = "The files could not be read. Try again."
        const val QUEUED = "The file will be imported when this import finishes."
        fun queueDroppedText(n: Int) =
            if (n == 1) "1 queued file was not imported. Open it again." else "$n queued files were not imported. Open them again."
        const val COMMIT_FAILED = "The import failed. Nothing was changed for the workflows that did not finish."
        private const val TAG = "ImportFlow"
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
