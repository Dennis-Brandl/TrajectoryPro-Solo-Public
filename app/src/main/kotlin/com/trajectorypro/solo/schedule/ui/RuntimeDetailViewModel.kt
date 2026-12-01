package com.trajectorypro.solo.schedule.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.trajectorypro.solo.run.RunGateway
import com.trajectorypro.solo.run.TERMINAL_STATUSES
import com.trajectorypro.solo.schedule.ScheduleGateway
import com.trajectorypro.solo.scheduling.controls.ResumeChoice
import com.trajectorypro.solo.scheduling.controls.ResumePreview
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.views.OccurrenceRunView
import com.trajectorypro.solo.scheduling.views.RuntimeItemView
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleDetail
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

sealed interface RuntimeDetailLoad {
    data object Loading : RuntimeDetailLoad
    /** No such Runtime (or it was removed): "Runtime Schedule unavailable". */
    data object Missing : RuntimeDetailLoad
    data object Failed : RuntimeDetailLoad
    /** [zone]: the Runtime's own (S2), which its times are shown in. */
    data class Loaded(val detail: RuntimeScheduleDetail, val zone: ZoneId) : RuntimeDetailLoad
}

/** The Resume dialog open: [outage] for an active Runtime with a missed window; [notice] why the count was refreshed. */
data class ResumeAsk(val preview: ResumePreview, val outage: Boolean, val notice: String? = null)

/** Where a run label leads: a live run's screen, or an ended run's History record (XO's `run.open`). */
sealed interface RunLink {
    data class Live(val instanceId: String) : RunLink
    data class Record(val historyId: String) : RunLink
}

/** A run still going opens its run screen; an ended one its History record; null when neither exists. */
suspend fun runLinkOf(runs: RunGateway, instanceId: String): RunLink? {
    val status = runs.instanceStatus(instanceId)
    if (status != null && status !in TERMINAL_STATUSES) return RunLink.Live(instanceId)
    return runs.historyOfInstance(instanceId)?.let { RunLink.Record(it.id) }
}

/**
 * One Runtime Schedule (Commander's `RuntimeScheduleDetail` + `ScheduleControls` + `OccurrenceList`): re-read on every
 * `changes` emission and after each write. [askResume]: the list sent a Resume that needs a decision here, so the
 * dialog opens on the first load. [runLink] resolves a run label; [clock] feeds the dialog's "… ago".
 */
class RuntimeDetailViewModel(
    private val gateway: ScheduleGateway,
    val runtimeId: String,
    askResume: Boolean,
    private val runLink: suspend (instanceId: String) -> RunLink?,
    private val clock: () -> Long,
) : ViewModel() {
    private val _load = MutableStateFlow<RuntimeDetailLoad>(RuntimeDetailLoad.Loading)
    val load: StateFlow<RuntimeDetailLoad> = _load

    private val _resume = MutableStateFlow<ResumeAsk?>(null)
    val resume: StateFlow<ResumeAsk?> = _resume

    /** A control is being sent: its buttons are off. */
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    /** The item whose Disable is being sent. */
    private val _busyItem = MutableStateFlow<String?>(null)
    val busyItem: StateFlow<String?> = _busyItem

    private val toasts = Channel<String>(Channel.BUFFERED)
    val toastFlow: Flow<String> = toasts.receiveAsFlow()

    private val links = Channel<RunLink>(Channel.BUFFERED)
    val linkFlow: Flow<RunLink> = links.receiveAsFlow()

    /** Remove succeeded: the Runtime is off the list, so the screen goes back. */
    private val gone = Channel<Unit>(Channel.CONFLATED)
    val goneFlow: Flow<Unit> = gone.receiveAsFlow()

    private var pendingAsk = askResume

    fun now(): Long = clock()

    init {
        viewModelScope.launch {
            try {
                gateway.changes.onStart { emit(Unit) }.collect { reload() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "change feed failed", e)
                if (_load.value is RuntimeDetailLoad.Loading) _load.value = RuntimeDetailLoad.Failed
            }
        }
    }

    private suspend fun reload() {
        try {
            val d = gateway.runtime(runtimeId)
            if (d == null) {
                _load.value = RuntimeDetailLoad.Missing
                return
            }
            val zone = runCatching { ZoneId.of(d.view.zone) }.getOrElse { gateway.zone() }
            _load.value = RuntimeDetailLoad.Loaded(d, zone)
            if (pendingAsk) {
                pendingAsk = false
                val s = d.view.status
                if (s == RuntimeScheduleStatus.PAUSED || (s == RuntimeScheduleStatus.ACTIVE && d.view.needsAttention.missedWindow)) {
                    startResume(outage = s == RuntimeScheduleStatus.ACTIVE)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "runtime schedule failed", e)
            if (_load.value !is RuntimeDetailLoad.Loaded) _load.value = RuntimeDetailLoad.Failed // a refresh failure keeps it
        }
    }

    /** One write: [block] true when it went through. Its failure is a toast; the detail is re-read either way. */
    private fun write(fallback: String, busyFlag: MutableStateFlow<Boolean>? = _busy, block: suspend () -> Unit, after: () -> Unit = {}) {
        viewModelScope.launch {
            busyFlag?.value = true
            try {
                block()
                after()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, fallback, e)
                toasts.send(scheduleErrorText(e, fallback))
            } finally {
                busyFlag?.value = false
            }
            reload()
        }
    }

    fun pause() = write(ScheduleCopy.PAUSE_FAILED, block = { gateway.pause(runtimeId) })

    /** Nothing missed and nothing held: no choice to make, so Resume goes straight through (`ScheduleControls`). */
    fun startResume(outage: Boolean) = write(ScheduleCopy.RESUME_FAILED, block = {
        val preview = gateway.resumePreview(runtimeId)
        if (preview.missedCount == 0 && preview.held.isEmpty()) gateway.resume(runtimeId, ResumeChoice())
        else _resume.value = ResumeAsk(preview, outage)
    })

    /**
     * The count the person chose from can go stale while the dialog sits open. The scheduler refuses then; its message
     * is shown over a fresh preview so the choice is made again on the real count.
     */
    fun confirmResume(choice: ResumeChoice) {
        viewModelScope.launch {
            _busy.value = true
            try {
                gateway.resume(runtimeId, choice)
                _resume.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = (e as? ScheduleError)?.message
                if (msg != null && msg.startsWith(ScheduleCopy.COUNT_CHANGED_PREFIX)) {
                    try {
                        val fresh = gateway.resumePreview(runtimeId)
                        _resume.value = _resume.value?.copy(preview = fresh, notice = msg)
                    } catch (e2: CancellationException) {
                        throw e2
                    } catch (e2: Exception) {
                        Log.e(TAG, "resume preview failed", e2)
                        toasts.send(scheduleErrorText(e2, ScheduleCopy.RESUME_FAILED))
                    }
                } else {
                    Log.e(TAG, "resume failed", e)
                    toasts.send(scheduleErrorText(e, ScheduleCopy.RESUME_FAILED))
                }
            } finally {
                _busy.value = false
            }
            reload()
        }
    }

    fun closeResume() { _resume.value = null }

    fun cancel(reason: String, onDone: () -> Unit) =
        write(ScheduleCopy.CANCEL_FAILED, block = { gateway.cancel(runtimeId, reason.trim()) }, after = onDone)

    fun remove() = write(ScheduleCopy.REMOVE_FAILED, block = { gateway.remove(runtimeId) }, after = { gone.trySend(Unit) })

    fun toggle(item: RuntimeItemView) {
        val disabled = !item.disabled
        viewModelScope.launch {
            _busyItem.value = item.id
            try {
                gateway.setItemDisabled(runtimeId, item.id, disabled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val fallback = if (disabled) ScheduleCopy.DISABLE_FAILED else ScheduleCopy.REENABLE_FAILED
                Log.e(TAG, fallback, e)
                toasts.send(scheduleErrorText(e, fallback))
            } finally {
                _busyItem.value = null
            }
            reload()
        }
    }

    /** §7.2 Dismiss: the named failed / lost item runs, or all of them ([ids] null). */
    fun dismiss(ids: List<String>?) = write(ScheduleCopy.DISMISS_FAILED, busyFlag = null, block = { gateway.acknowledge(runtimeId, ids) })

    fun openRun(run: OccurrenceRunView) {
        val id = run.instanceId ?: return
        viewModelScope.launch {
            try {
                val link = runLink(id)
                if (link == null) toasts.send(ScheduleCopy.RUN_NOT_FOUND) else links.send(link)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "run link failed", e)
                toasts.send(ScheduleCopy.RUN_NOT_FOUND)
            }
        }
    }

    class Factory(
        private val gateway: ScheduleGateway,
        private val runtimeId: String,
        private val askResume: Boolean,
        private val runLink: suspend (String) -> RunLink?,
        private val clock: () -> Long = System::currentTimeMillis,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            RuntimeDetailViewModel(gateway, runtimeId, askResume, runLink, clock) as T
    }

    private companion object { const val TAG = "RuntimeDetail" }
}
