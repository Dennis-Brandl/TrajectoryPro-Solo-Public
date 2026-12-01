package com.trajectorypro.solo.schedule.ui

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import com.trajectorypro.solo.schedule.ScheduleGateway
import com.trajectorypro.solo.scheduling.definition.DefinitionParse
import com.trajectorypro.solo.scheduling.definition.DefinitionProblem
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.parseScheduleDefinition
import com.trajectorypro.solo.scheduling.masters.MasterScheduleView
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

sealed interface EditorLoad {
    data object Loading : EditorLoad
    /** No such Master (deleted meanwhile). */
    data object Missing : EditorLoad
    data object Failed : EditorLoad
    data object Ready : EditorLoad
}

/** The Master Save and Enable enables: its [id] and [name], the change [reason], and whether it was just [saved]. */
data class EnableTarget(val id: String, val name: String, val reason: String?, val saved: Boolean)

/**
 * The Master Schedule editor's state (Commander's `MasterScheduleEditor` component state): the [EditorState] tree
 * as Compose state, the library's workflows, the problems of the last Save, and the Save / Enable steps. [masterId]
 * null starts a new Master, its first item [workflowOid] when given (Schedule from a library workflow). Save
 * validates with :scheduling's `parseScheduleDefinition` first, so a definition problem shows at its field without a
 * write; :scheduling still refuses what it refuses (`ScheduleError.problems`). [clock] feeds the preview and today.
 *
 * Process death (R16): every edit writes the draft (`toDefinition(state)`), whether it is dirty and the Master id
 * into [handle]. A recreated editor over the same handle restores a dirty draft of the same Master in place of the
 * stored one (and in place of a prefill), so the discard prompt still guards it.
 */
class MasterEditorViewModel(
    private val handle: SavedStateHandle,
    val gateway: ScheduleGateway,
    private val masterId: String?,
    private val workflowOid: String?,
    val clock: () -> Long,
) : ViewModel() {
    /** The phone's zone (S2). */
    val zone: ZoneId = gateway.zone()

    fun today(): LocalDate = Instant.ofEpochMilli(clock()).atZone(zone).toLocalDate()

    var load by mutableStateOf<EditorLoad>(EditorLoad.Loading)
        private set
    /** The Master being edited; null for a new one. */
    var master by mutableStateOf<MasterScheduleView?>(null)
        private set
    /** A dirty draft of this same editor saved before the process died, read before anything is written. */
    private val restored: EditorState? =
        if (handle.get<Boolean>(KEY_DIRTY) == true && handle.get<String>(KEY_MASTER) == masterId) {
            handle.get<String>(KEY_DRAFT)?.let { d ->
                runCatching { stateFromDraft(Json.parseToJsonElement(d).jsonObject, today()) }
                    .onFailure { Log.w(TAG, "saved editor draft unreadable; starting over", it) }.getOrNull()
            }
        } else null

    private var current by mutableStateOf(fromDefinition(null, today()))
    var state: EditorState
        get() = current
        private set(v) { current = v; persist(); readVersions() }
    private var initial: JsonObject = toDefinition(current)
    /** The picker's workflows; null until loaded (nothing is called "not found" before). */
    var options by mutableStateOf<List<CatalogWorkflow>?>(null)
        private set
    /** Each item lineage's stored versions (the Version menu), by oid; a lineage appears once its read succeeds. */
    var versions by mutableStateOf<Map<String, List<CatalogWorkflow>>>(emptyMap())
        private set
    private val versionReads = HashSet<String>()
    var problems by mutableStateOf<List<DefinitionProblem>>(emptyList())
        private set
    var saving by mutableStateOf(false)
        private set
    /** Save asks why first on an existing Master; the reason goes to its change history. */
    var askingReason by mutableStateOf(false)
        private set
    /** Set by Save and Enable, so the save that follows the reason also enables. */
    private var enableAfter = false
    /** The Enable dialog Save and Enable opens: what was saved (or is stored), with the change reason. */
    var enableTarget by mutableStateOf<EnableTarget?>(null)
        private set

    private val toasts = Channel<String>(Channel.BUFFERED)
    val toastFlow: Flow<String> = toasts.receiveAsFlow()
    private val dones = Channel<Unit>(Channel.CONFLATED)
    /** Emits once the editor's work is done (saved, or enabled): the screen closes. */
    val doneFlow: Flow<Unit> = dones.receiveAsFlow()

    val dirty: Boolean get() = toDefinition(state) != initial
    /** Nothing changed on an existing Master: there is nothing to send. */
    val nothingToSave: Boolean get() = master != null && !dirty
    val warnings: List<EditorWarning> get() = options?.let { warningsFor(state.items, it, versions) }.orEmpty()

    private fun persist() {
        handle[KEY_DRAFT] = toDefinition(current).toString()
        handle[KEY_DIRTY] = dirty
        handle[KEY_MASTER] = masterId
    }

    init {
        if (masterId == null && restored != null) state = restored
        viewModelScope.launch {
            if (masterId != null) {
                try {
                    val m = gateway.master(masterId)
                    if (m == null) {
                        load = EditorLoad.Missing
                        return@launch
                    }
                    master = m
                    initial = toDefinition(fromDefinition(m.definition, today()))
                    state = restored ?: fromDefinition(m.definition, today())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "loading Master $masterId failed", e)
                    load = EditorLoad.Failed
                    return@launch
                }
            }
            load = EditorLoad.Ready
            val loaded = try {
                gateway.workflowOptions()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "loading workflow options failed", e)
                toasts.send(ScheduleCopy.OPTIONS_FAILED)
                emptyList()
            }
            options = loaded
            prefill(loaded)
            readVersions()
        }
    }

    /** Reads the stored versions of each item's lineage not read yet; a failed read is tried again on the next edit. */
    private fun readVersions() {
        if (options == null) return
        val oids = LinkedHashSet<String>()
        fun visit(list: List<EditorItem>) {
            for (it in list) {
                if (it.workflowOid != "") oids += it.workflowOid
                visit(it.chain)
            }
        }
        visit(current.items)
        for (oid in oids) {
            if (!versionReads.add(oid)) continue
            viewModelScope.launch {
                try {
                    val rows = gateway.workflowVersions(oid)
                    versions = versions + (oid to rows)
                } catch (e: CancellationException) {
                    versionReads.remove(oid)
                    throw e
                } catch (e: Exception) {
                    versionReads.remove(oid)
                    Log.w(TAG, "loading versions of $oid failed", e)
                }
            }
        }
    }

    /** Schedule from a library workflow: a new Master's first item is that workflow, unless it cannot be chosen. */
    private fun prefill(options: List<CatalogWorkflow>) {
        if (masterId != null || workflowOid == null || restored != null || state.items.isNotEmpty()) return
        val wf = options.firstOrNull { it.oid == workflowOid } ?: return
        if (wf.needsV2) return
        // The prefill is where the new Master starts: an untouched one is not an edit to discard.
        initial = toDefinition(state.copy(items = listOf(changeWorkflow(newItem(), wf, options))).also { current = it })
        persist()
    }

    fun edit(fn: (EditorState) -> EditorState) { state = fn(state) }
    fun setItems(fn: (List<EditorItem>) -> List<EditorItem>) { state = state.copy(items = fn(state.items)) }

    fun addChild(parentKey: String?) = setItems { items ->
        if (parentKey == null) items + newItem()
        else mapItem(items, parentKey) { p -> p.copy(chain = p.chain + newItem(triggerOn = listOf("completed"))) }
    }

    private fun parsed(): ScheduleDefinition? = when (val r = parseScheduleDefinition(toDefinition(state))) {
        is DefinitionParse.Ok -> r.value
        is DefinitionParse.Invalid -> { problems = r.problems; null }
    }

    /** Save: a new Master saves now (its change history records "Initial version"); an existing one asks why first. */
    fun requestSave() {
        if (nothingToSave || saving) return
        problems = emptyList()
        val def = parsed() ?: return
        if (master == null) save(def, null) else askingReason = true
    }

    fun cancelReason() { askingReason = false; enableAfter = false }

    /**
     * Save and Enable (reference e40f542b): with nothing to save it only enables what is stored; otherwise it saves as
     * Save does (an existing Master asks why first), then opens the Enable dialog for what was saved.
     */
    fun requestSaveAndEnable() {
        if (saving) return
        val m = master
        if (m != null && nothingToSave) {
            enableTarget = EnableTarget(m.id, m.definition.name, reason = null, saved = false)
            return
        }
        problems = emptyList()
        val def = parsed() ?: return
        enableAfter = true
        if (m == null) save(def, null) else askingReason = true
    }

    /** The Enable dialog was closed without enabling: what was saved stays saved, and a save closes the editor. */
    fun enableClosed() {
        val t = enableTarget ?: return
        enableTarget = null
        if (t.saved) viewModelScope.launch { toasts.send(ScheduleCopy.saved(t.name)); dones.send(Unit) }
    }

    fun confirmReason(reason: String) {
        if (saving) return
        val def = parsed() ?: run { askingReason = false; return }
        save(def, reason)
    }

    private fun save(def: ScheduleDefinition, reason: String?) {
        saving = true
        val warned = warnings.size
        viewModelScope.launch {
            try {
                val saved = gateway.saveMaster(master?.id, def, reason)
                askingReason = false
                if (enableAfter) {
                    enableAfter = false
                    if (warned > 0) toasts.send(ScheduleCopy.savedWithWarnings(warned))
                    enableTarget = EnableTarget(saved.id, saved.definition.name, reason, saved = true)
                    return@launch
                }
                toasts.send(ScheduleCopy.saved(saved.definition.name))
                if (warned > 0) toasts.send(ScheduleCopy.savedWithWarnings(warned))
                dones.send(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                askingReason = false
                enableAfter = false
                val found = (e as? ScheduleError)?.problems.orEmpty()
                if (found.isNotEmpty()) problems = found else toasts.send(scheduleErrorText(e, ScheduleCopy.SAVE_FAILED))
            } finally {
                saving = false
            }
        }
    }

    /** The Enable dialog's success (SchedulesPane's toast: "Saved and enabled" after a save); the editor closes. */
    fun enabled(row: RuntimeScheduleRow) {
        val saved = enableTarget?.saved == true
        enableTarget = null
        viewModelScope.launch {
            toasts.send(if (saved) ScheduleCopy.savedAndEnabled(row.label) else ScheduleCopy.enabled(row.label))
            dones.send(Unit)
        }
    }

    fun toast(text: String) { viewModelScope.launch { toasts.send(text) } }

    class Factory(
        private val gateway: ScheduleGateway,
        private val masterId: String?,
        private val workflowOid: String?,
        private val clock: () -> Long = System::currentTimeMillis,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            MasterEditorViewModel(extras.createSavedStateHandle(), gateway, masterId, workflowOid, clock) as T
    }

    private companion object {
        const val TAG = "MasterEditor"
        const val KEY_DRAFT = "masterEditor.draft"
        const val KEY_DIRTY = "masterEditor.dirty"
        const val KEY_MASTER = "masterEditor.masterId"
    }
}
