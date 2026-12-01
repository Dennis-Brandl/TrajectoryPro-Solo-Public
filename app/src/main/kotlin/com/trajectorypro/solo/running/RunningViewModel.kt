package com.trajectorypro.solo.running

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.isUserWaiting
import com.trajectorypro.solo.run.RunGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** Longest Stop / Abort reason (design call P6). */
const val MAX_REASON_LENGTH = 500
const val RUNTIME_INVALID_STATE = "RUNTIME_INVALID_STATE"

sealed interface RunningLoad {
    data object Loading : RunningLoad
    data object Failed : RunningLoad
    data class Loaded(val waiting: List<LiveRun>, val running: List<LiveRun>) : RunningLoad
}

/** The reason as sent: at most [MAX_REASON_LENGTH] characters, null when blank. */
fun reasonToSend(typed: String): String? = typed.take(MAX_REASON_LENGTH).trim().takeIf { it.isNotEmpty() }

/** The toast for a control's result. */
fun controlToast(runtimeLabel: String, control: RunControl, outcome: SubmitOutcome): String = when (outcome) {
    SubmitOutcome.Accepted -> "$runtimeLabel ${control.toastWord}"
    is SubmitOutcome.Rejected -> if (outcome.code == RUNTIME_INVALID_STATE) outcome.message else "${control.failName} failed"
}

/**
 * The Running tab's state: every live run, re-read on each `changes` emission, split into those that wait for
 * the user and the rest. [clock] gives the current time in epoch ms (tests fake it); [refreshClock] updates [now].
 */
class RunningViewModel(private val runs: RunGateway, private val clock: () -> Long) : ViewModel() {
    private val _load = MutableStateFlow<RunningLoad>(RunningLoad.Loading)
    val load: StateFlow<RunningLoad> = _load

    private val _now = MutableStateFlow(clock())
    val now: StateFlow<Long> = _now

    private val toasts = Channel<String>(Channel.BUFFERED)
    val toastFlow: Flow<String> = toasts.receiveAsFlow()

    init {
        viewModelScope.launch {
            try {
                runs.changes.onStart { emit(Unit) }.collect { reload() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "change feed failed", e)
                if (_load.value is RunningLoad.Loading) _load.value = RunningLoad.Failed
            }
        }
    }

    private suspend fun reload() {
        try {
            val all = runs.liveRuns()
            val (waiting, rest) = all.partition { r -> r.activeSteps.any { it.isUserWaiting } }
            _now.value = clock()
            _load.value = RunningLoad.Loaded(waiting, rest)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "live runs failed", e)
            if (_load.value !is RunningLoad.Loaded) _load.value = RunningLoad.Failed // a refresh failure keeps the list
        }
    }

    fun refreshClock() { _now.value = clock() }

    /** Run [control] on [run]; [reason] is the raw typed text (Stop and Abort only). */
    fun control(run: LiveRun, control: RunControl, reason: String = "") {
        viewModelScope.launch {
            val msg = try {
                val r = if (control.takesReason) reasonToSend(reason) else null
                controlToast(run.runtimeLabel, control, runs.control(run.instanceId, control.verb, r))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "control failed", e)
                "${control.failName} failed"
            }
            toasts.send(msg)
        }
    }

    class Factory(private val runs: RunGateway, private val clock: () -> Long = System::currentTimeMillis) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T = RunningViewModel(runs, clock) as T
    }

    private companion object { const val TAG = "Running" }
}
