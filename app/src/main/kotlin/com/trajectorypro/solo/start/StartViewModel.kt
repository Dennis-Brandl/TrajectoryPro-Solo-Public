package com.trajectorypro.solo.start

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.createSavedStateHandle
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.run.RunGateway
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Longest starting-parameter value (design call P13; the engine's cap). */
const val MAX_PARAM_LENGTH = 10_000

const val START_FAILED = "Start failed"
const val NO_PARAMETERS = "No starting parameters."
const val DISCARD_TITLE = "Discard entered parameter values?"

/** One starting parameter as the form draws it. A `property` default is only a placeholder; it is never prefilled or sent. */
data class StartParam(val id: String, val description: String?, val default: String, val isProperty: Boolean) {
    val seed: String get() = if (isProperty) "" else default
    val placeholder: String? get() = if (isProperty && default.isNotEmpty()) "Resolved at start: $default" else null
}

sealed interface StartLoad {
    data object Loading : StartLoad
    data object Failed : StartLoad
    data class Loaded(
        val name: String,
        val title: String,
        val state: String,
        val needsV2Reasons: List<String>,
        val params: List<StartParam>,
    ) : StartLoad
}

sealed interface StartEvent {
    data class Started(val instanceId: String, val runtimeLabel: String) : StartEvent
    data object Failed : StartEvent
}

/**
 * The starting-parameter screen's state (design call P13). Typed values live in the [SavedStateHandle], so they
 * survive rotation and process death. [start] runs once: while it runs, and after it succeeds, a second call does
 * nothing; after a failure it is allowed again.
 */
class StartViewModel(
    private val handle: SavedStateHandle,
    private val runs: RunGateway,
    private val library: LibraryGateway,
    private val masterId: Long,
) : ViewModel() {
    private val _load = MutableStateFlow<StartLoad>(StartLoad.Loading)
    val load: StateFlow<StartLoad> = _load

    /** Typed values by parameter id (a missing id is empty). */
    val values: StateFlow<Map<String, String>> = handle.getStateFlow<HashMap<String, String>>(VALUES, HashMap())

    private val _starting = MutableStateFlow(false)
    val starting: StateFlow<Boolean> = _starting

    private val events = Channel<StartEvent>(Channel.BUFFERED)
    val eventFlow: Flow<StartEvent> = events.receiveAsFlow()

    private var spec: JsonObject? = null
    private val inFlight = AtomicBoolean(false)

    init {
        viewModelScope.launch {
            _load.value = try {
                val rec = library.record(masterId)
                if (rec == null) {
                    StartLoad.Failed
                } else {
                    // A large spec must not jank the main thread (M4): parse it on Default.
                    val (obj, params) = withContext(Dispatchers.Default) {
                        val obj = SpecJson.json.parseToJsonElement(rec.specJson).jsonObject
                        val parsed = SpecJson.parseElement(obj)
                        obj to parsed.startingParameterSpecifications.orEmpty().map {
                            StartParam(it.id, it.description?.takeIf { d -> d.isNotBlank() }, it.defaultValue, it.valueType == "property")
                        }
                    }
                    spec = obj
                    if (handle.get<Boolean>(SEEDED) != true) {
                        handle[VALUES] = HashMap(params.associate { it.id to it.seed })
                        handle[SEEDED] = true
                    }
                    StartLoad.Loaded(rec.name, "${rec.name} v${rec.key.version}", rec.key.state, rec.needsV2Reasons, params)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "start load failed", e)
                StartLoad.Failed
            }
        }
    }

    fun edit(id: String, value: String) {
        val next = HashMap(values.value)
        next[id] = value.take(MAX_PARAM_LENGTH)
        handle[VALUES] = next
    }

    /** True when a value differs from what the form was seeded with (leaving then asks first). */
    fun hasTypedValues(): Boolean {
        val l = _load.value as? StartLoad.Loaded ?: return false
        return !_starting.value && l.params.any { values.value[it.id].orEmpty() != it.seed }
    }

    fun start() {
        val l = _load.value as? StartLoad.Loaded ?: return
        val s = spec ?: return
        if (l.needsV2Reasons.isNotEmpty() || !inFlight.compareAndSet(false, true)) return
        _starting.value = true
        val sent = l.params.mapNotNull { p -> values.value[p.id]?.takeIf { it.isNotEmpty() }?.let { p.id to it } }.toMap()
        viewModelScope.launch {
            try {
                val r = runs.start(s, sent)
                events.send(StartEvent.Started(r.instanceId, r.runtimeLabel)) // stays "starting": the screen is leaving
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "start failed", e)
                _starting.value = false
                inFlight.set(false)
                events.send(StartEvent.Failed)
            }
        }
    }

    class Factory(private val runs: RunGateway, private val library: LibraryGateway, private val masterId: Long) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            StartViewModel(extras.createSavedStateHandle(), runs, library, masterId) as T
    }

    private companion object {
        const val TAG = "Start"
        const val VALUES = "values"
        const val SEEDED = "seeded"
    }
}
