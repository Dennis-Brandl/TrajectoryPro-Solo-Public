package com.trajectorypro.solo.resources

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.trajectorypro.solo.engine.core.ResourceVerbException
import com.trajectorypro.solo.engine.core.UntrackedCapacity
import com.trajectorypro.solo.engine.core.untrackedCapacity
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import com.trajectorypro.solo.run.RegistryVerb
import com.trajectorypro.solo.run.RunGateway
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val SYNC = "sync"

/** A holder or waiter, drawn `{runtimeLabel} · {stepName}`; [id] is its registry row id; [granted]: a waiter granted but not yet consumed. */
data class ChipView(val id: Long, val runtimeLabel: String, val label: String, val granted: Boolean = false)

/** One registry resource as shown. */
data class ResourceView(
    val key: String,
    val name: String,
    val type: String,
    val state: String,
    val holders: List<ChipView>,
    val waiters: List<ChipView>,
    /** Capacity no holder or reserved grant accounts for (after a crash or a legacy hold); none: units 0. */
    val untracked: UntrackedCapacity = UntrackedCapacity(0, emptyList()),
    /** The Change shares… / count… / names… data; null for a type without any (binary exclusive, sync). */
    val capacity: CapacityView? = null,
    /** `Changed on this device, {time}` once the shares, count or names were changed here. */
    val capacityLine: String? = null,
) {
    val isSync: Boolean get() = type == SYNC
    val isNamedPool: Boolean get() = type == "named pool"
    /** A countable resource releases a chosen amount; the binary types one unit at a time. */
    val amountChoosable: Boolean get() = type == "countable use with pool limits"
}

/** The untracked line: `Untracked: {n} unit(s)`, or the names for a named pool. */
fun untrackedText(r: ResourceView): String =
    if (r.isNamedPool) "Untracked: ${r.untracked.names.joinToString(", ")}" else "Untracked: ${r.untracked.units} unit(s)"

/** The Release dialog for [resource]'s untracked capacity, open until confirmed or dismissed. */
data class UntrackedChoice(val resource: ResourceView)

sealed interface ResourcesLoad {
    data object Loading : ResourcesLoad
    data object Failed : ResourcesLoad
    /** [log]: `{time} · {verb} · {summary}`, newest first. */
    data class Loaded(val resources: List<ResourceView>, val log: List<String>) : ResourcesLoad
}

/** A verb waiting for Confirm / Cancel. */
data class PendingVerb(val verb: RegistryVerb, val name: String, val text: String)

/** The summary state words (mission-control-db `resource-summary.ts`). [waiters] may hold other resources' rows. */
fun resourceState(row: EnvResourceRow, waiters: List<EnvWaiterRow>): String = when (row.resourceType) {
    "binary exclusive use" -> if (row.inUse > 0) "In use" else "Free"
    "binary shared use with pool limits", "countable use with pool limits" -> "${row.inUse}/${row.useLimit ?: 1} in use"
    "named pool" -> "${row.availableNames.size} available, ${row.poolNames.size - row.availableNames.size} in use"
    SYNC -> {
        val mine = waiters.filter { it.key == row.key }
        "send:${mine.count { it.kind == "send" }} recv:${mine.count { it.kind == "receive" }} sync:${mine.count { it.kind == "sync" }}"
    }
    else -> row.resourceType
}

/** [granted]: Cancel wait on a granted waiter, whose reserved capacity goes back (ResourceActions.tsx ConfirmStrip). */
fun confirmText(verb: RegistryVerb, name: String, runtimeLabel: String?, granted: Boolean = false): String = when (verb) {
    is RegistryVerb.ReleaseHolder -> "Release the hold of $runtimeLabel on “$name”? The next waiter in line is granted at once."
    is RegistryVerb.Reset -> "Reset “$name” to its initial state? Every holder is dropped and queued waiters are re-granted."
    is RegistryVerb.ClearSync -> "Clear every pending Send, Receive and Synchronize on “$name”? Each waiting step fails, catchably."
    is RegistryVerb.CancelWaiter ->
        "Cancel the wait of $runtimeLabel on “$name”? That step fails, catchably." + if (granted) " Its reserved capacity is returned." else ""
    is RegistryVerb.ReleaseUntracked -> verb.poolName?.let { "Return “$it” to “$name”? No workflow holds it." }
        ?: "Release ${verb.amount ?: 1} untracked unit(s) on “$name”? No workflow holds them."
    is RegistryVerb.SetCapacity -> verb.names?.let { "Change the names of “$name” to ${it.joinToString(", ")}?" }
        ?: "Change “$name” to ${verb.useLimit}?"
}

fun verbSuccessText(verb: RegistryVerb, name: String): String = when (verb) {
    is RegistryVerb.ReleaseHolder -> "Released a hold on “$name”"
    is RegistryVerb.Reset -> "Reset “$name”"
    is RegistryVerb.ClearSync -> "Cleared “$name”"
    is RegistryVerb.CancelWaiter -> "Cancelled a wait on “$name”"
    is RegistryVerb.ReleaseUntracked -> "Released untracked capacity on “$name”"
    is RegistryVerb.SetCapacity -> "Changed “$name”"
}

fun verbFailText(verb: RegistryVerb): String = when (verb) {
    is RegistryVerb.ReleaseHolder -> "Release failed"
    is RegistryVerb.Reset -> "Reset failed"
    is RegistryVerb.ClearSync -> "Clear failed"
    is RegistryVerb.CancelWaiter -> "Cancel failed"
    is RegistryVerb.ReleaseUntracked -> "Release failed"
    is RegistryVerb.SetCapacity -> "Change failed"
}

/**
 * The toast for a failed verb. The engine's own message is shown, except for an untracked release the engine refused
 * because the untracked capacity changed since the screen read it: its message names keys and internal verbs.
 */
fun verbFailureText(verb: RegistryVerb, name: String, e: Throwable): String = when {
    verb is RegistryVerb.ReleaseUntracked && (e as? ResourceVerbException)?.code == "NOTHING_TO_RELEASE" ->
        "Nothing to release on “$name”: it changed since the screen was shown"
    else -> e.message?.takeIf { it.isNotBlank() } ?: verbFailText(verb)
}

/** A logged engine verb in the Resources screen's own words. */
fun logVerbWord(verb: String): String = when (verb) {
    "release-holder", "release" -> "Release"
    "reset" -> "Reset"
    "clear-sync" -> "Clear"
    "cancel-waiter" -> "Cancel wait"
    "set-capacity" -> "Change"
    else -> verb
}

private val LOG_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private val SET_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** What a run is called on this screen: its runtime label and its steps' names by oid. */
private class RunNames(val runtimeLabel: String, val steps: Map<String, String>)

/** oid -> `local_id` (else the oid) of every step of a raw spec tree (root and `children`, any depth). */
private fun stepNames(spec: JsonObject?, into: HashMap<String, String> = HashMap()): Map<String, String> {
    if (spec == null) return into
    for (s in spec["steps"] as? JsonArray ?: JsonArray(emptyList())) {
        val o = s as? JsonObject ?: continue
        val oid = (o["oid"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
        into[oid] = (o["local_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.ifEmpty { null } ?: oid
    }
    for (c in spec["children"] as? JsonArray ?: JsonArray(emptyList())) stepNames(c as? JsonObject, into)
    return into
}

/**
 * The Resources screen: the environment registry, re-read on every `changes` emission and after every verb, with
 * each holder and waiter named by its run's runtime label and step name (a run that finished is named from its
 * history; names are cached per instance). A verb is asked ([ask]), then confirmed ([confirm]) or dropped
 * ([dismiss]); its result is a toast ([toastFlow]). [zone] decides the log's times.
 */
class ResourcesViewModel(private val runs: RunGateway, private val zone: () -> ZoneId) : ViewModel() {
    private val _load = MutableStateFlow<ResourcesLoad>(ResourcesLoad.Loading)
    val load: StateFlow<ResourcesLoad> = _load

    private val _pending = MutableStateFlow<PendingVerb?>(null)
    val pending: StateFlow<PendingVerb?> = _pending

    private val toasts = Channel<String>(Channel.BUFFERED)
    val toastFlow: Flow<String> = toasts.receiveAsFlow()

    private val refreshes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val names = HashMap<String, RunNames>()

    init {
        viewModelScope.launch {
            try {
                merge(runs.changes, refreshes).onStart { emit(Unit) }.collectLatest { reload() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "change feed failed", e)
                if (_load.value is ResourcesLoad.Loading) _load.value = ResourcesLoad.Failed
            }
        }
    }

    private suspend fun reload() {
        try {
            val reg = runs.registry()
            _load.value = ResourcesLoad.Loaded(views(reg), logLines(reg))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "registry failed", e)
            if (_load.value !is ResourcesLoad.Loaded) _load.value = ResourcesLoad.Failed // a refresh failure keeps the list
        }
    }

    private suspend fun views(reg: EnvResourceRegistry): List<ResourceView> {
        val all = HashMap(names)
        val missing = (reg.holders.map { it.instanceId } + reg.waiters.map { it.instanceId }).distinct().filter { it !in names }
        if (missing.isNotEmpty()) {
            val live = runs.liveRuns().associate { it.instanceId to it.runtimeLabel }
            for (id in missing) {
                val label = live[id] ?: runs.historyOfInstance(id)?.runtimeLabel
                val n = RunNames(label ?: id, stepNames(runs.instanceSpec(id)))
                all[id] = n
                if (label != null) names[id] = n // a run not found yet is asked again next time
            }
        }
        fun chip(rowId: Long, instanceId: String, stepOid: String, granted: Boolean = false): ChipView {
            val n = all.getValue(instanceId)
            return ChipView(rowId, n.runtimeLabel, "${n.runtimeLabel} · ${n.steps[stepOid] ?: stepOid}", granted)
        }
        val setTime = SET_TIME.withZone(zone())
        return reg.resources.values.sortedWith(compareBy({ it.name }, { it.key })).map { r ->
            val cap = capacityView(reg, r)
            ResourceView(
                key = r.key, name = r.name, type = r.resourceType, state = resourceState(r, reg.waiters),
                holders = reg.holders.filter { it.key == r.key }.sortedBy { it.id }.map { chip(it.id, it.instanceId, it.stepOid) },
                waiters = reg.waiters.filter { it.key == r.key }.sortedBy { it.id }.map { chip(it.id, it.instanceId, it.stepOid, it.granted) },
                untracked = reg.untrackedCapacity(r.key),
                capacity = cap,
                capacityLine = cap?.setAt?.let { "Changed on this device, ${setTime.format(Instant.ofEpochMilli(it))}" },
            )
        }
    }

    private fun logLines(reg: EnvResourceRegistry): List<String> {
        val f = LOG_TIME.withZone(zone())
        return reg.log.asReversed().map { "${f.format(Instant.ofEpochMilli(it.at))} · ${logVerbWord(it.verb)} · ${it.summary}" }
    }

    /** Ask to run [verb] on the resource [name]; [runtimeLabel] names the holder or waiter it acts on; [granted] the waiter was granted. */
    fun ask(verb: RegistryVerb, name: String, runtimeLabel: String? = null, granted: Boolean = false) {
        _pending.value = PendingVerb(verb, name, confirmText(verb, name, runtimeLabel, granted))
    }

    fun dismiss() { _pending.value = null }

    private val _untracked = MutableStateFlow<UntrackedChoice?>(null)
    /** The open untracked-release dialog, if any. */
    val untracked: StateFlow<UntrackedChoice?> = _untracked

    /** Open the Release dialog for [r]'s untracked capacity. */
    fun askUntracked(r: ResourceView) { if (r.untracked.units > 0) _untracked.value = UntrackedChoice(r) }

    fun dismissUntracked() { _untracked.value = null }

    /** Release [amount] untracked units (counted) or the untracked name [poolName] (named pool) of the open dialog's resource. */
    fun confirmUntracked(amount: Int?, poolName: String?) {
        val c = _untracked.value ?: return
        _untracked.value = null
        run(RegistryVerb.ReleaseUntracked(c.resource.key, amount, poolName), c.resource.name)
    }

    private val _capacity = MutableStateFlow<ResourceView?>(null)
    /** The resource whose Change… dialog is open, if any. */
    val capacity: StateFlow<ResourceView?> = _capacity

    /** Open the Change shares… / count… / names… dialog for [r]. */
    fun askCapacity(r: ResourceView) { if (r.capacity != null) _capacity.value = r }

    fun dismissCapacity() { _capacity.value = null }

    /** Save the open dialog's [verb] (from [checkCapacity]); the dialog itself is the confirmation. */
    fun saveCapacity(verb: RegistryVerb.SetCapacity) {
        val r = _capacity.value ?: return
        _capacity.value = null
        run(verb, r.name)
    }

    /** Run the pending verb, toast its result and re-read the registry. */
    fun confirm() {
        val p = _pending.value ?: return
        _pending.value = null
        run(p.verb, p.name)
    }

    private fun run(verb: RegistryVerb, name: String) {
        val p = PendingVerb(verb, name, "")
        viewModelScope.launch {
            val result = try {
                runs.registryVerb(p.verb)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "verb failed", e)
                Result.failure(e)
            }
            toasts.send(
                result.fold(
                    onSuccess = { verbSuccessText(p.verb, p.name) },
                    onFailure = { e -> verbFailureText(p.verb, p.name, e) },
                ),
            )
            refreshes.tryEmit(Unit)
        }
    }

    class Factory(private val runs: RunGateway, private val zone: () -> ZoneId = ZoneId::systemDefault) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T = ResourcesViewModel(runs, zone) as T
    }

    private companion object { const val TAG = "Resources" }
}
