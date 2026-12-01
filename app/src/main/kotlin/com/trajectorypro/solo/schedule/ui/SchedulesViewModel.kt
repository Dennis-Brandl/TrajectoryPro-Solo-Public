package com.trajectorypro.solo.schedule.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.trajectorypro.solo.schedule.ScheduleGateway
import com.trajectorypro.solo.scheduling.controls.ResumeChoice
import com.trajectorypro.solo.scheduling.masters.MasterScheduleView
import com.trajectorypro.solo.scheduling.recurrence.describeRecurrence
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleView
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** One Master card. [liveRuntimeLabel]: the label of its active or paused Runtime, which Enable Schedule replaces. */
data class MasterRow(val id: String, val name: String, val revision: Int, val recurrenceText: String, val liveRuntimeLabel: String?)

sealed interface SchedulesLoad {
    data object Loading : SchedulesLoad
    data object Failed : SchedulesLoad
    data class Loaded(val runtimes: List<RuntimeScheduleView>, val masters: List<MasterRow>, val zone: ZoneId) : SchedulesLoad
}

/** B10: the exact-alarm banner shows while exact alarms are off and at least one Runtime is active or paused. */
fun showExactAlarmBanner(exactAlarmsAllowed: Boolean, runtimes: List<RuntimeScheduleView>): Boolean =
    !exactAlarmsAllowed && runtimes.any { it.status in RuntimeScheduleStatus.LIVE }

/** The Runtime menu's verbs, as the status allows (Commander's `ScheduleControls` + `RemoveRuntimeSchedule`). */
enum class RuntimeAction(val tag: String, val label: String) {
    PAUSE("pause", ScheduleCopy.PAUSE),
    RESUME("resume", ScheduleCopy.RESUME),
    /** An active Runtime with a missed window: its detail asks what happens to the missed starts. */
    DECIDE("decide", ScheduleCopy.DECIDE_MISSED),
    CANCEL("cancel", ScheduleCopy.CANCEL),
    REMOVE("remove", ScheduleCopy.REMOVE),
}

fun runtimeActions(r: RuntimeScheduleView): List<RuntimeAction> = when (r.status) {
    RuntimeScheduleStatus.ACTIVE ->
        if (r.needsAttention.missedWindow) listOf(RuntimeAction.PAUSE, RuntimeAction.DECIDE, RuntimeAction.CANCEL)
        else listOf(RuntimeAction.PAUSE, RuntimeAction.CANCEL)
    RuntimeScheduleStatus.PAUSED -> listOf(RuntimeAction.RESUME, RuntimeAction.CANCEL)
    else -> if (r.removable) listOf(RuntimeAction.REMOVE) else emptyList()
}

/** The Masters list's rows: [describeRecurrence] in [zone], and the live Runtime (S10: one per Master) of each. */
fun masterRows(masters: List<MasterScheduleView>, runtimes: List<RuntimeScheduleView>, zone: ZoneId): List<MasterRow> = masters.map { m ->
    val live = runtimes.firstOrNull { it.masterId == m.id && it.status in RuntimeScheduleStatus.LIVE }
    MasterRow(m.id, m.definition.name, m.revision, describeRecurrence(m.definition.recurrence, zone), live?.label)
}

/**
 * The Schedules tab: the Runtime Schedules and the Master Schedules, re-read on every `changes` emission and after
 * each control. [clock] (epoch ms) feeds the clock note; [refreshClock] moves it on. [exactAlarmsAllowed] feeds the
 * exact-alarm banner ([showExactAlarmBanner], design call B10).
 */
class SchedulesViewModel(
    val gateway: ScheduleGateway,
    private val clock: () -> Long,
    val exactAlarmsAllowed: StateFlow<Boolean> = MutableStateFlow(true),
) : ViewModel() {
    private val _load = MutableStateFlow<SchedulesLoad>(SchedulesLoad.Loading)
    val load: StateFlow<SchedulesLoad> = _load

    private val _now = MutableStateFlow(clock())
    val now: StateFlow<Long> = _now

    private val toasts = Channel<String>(Channel.BUFFERED)
    val toastFlow: Flow<String> = toasts.receiveAsFlow()

    /** A Runtime whose Resume needs a decision (missed starts or held chains): its detail opens the Resume dialog. */
    private val opens = Channel<String>(Channel.BUFFERED)
    val openFlow: Flow<String> = opens.receiveAsFlow()

    init {
        viewModelScope.launch {
            try {
                gateway.changes.onStart { emit(Unit) }.collect { reload() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "change feed failed", e)
                if (_load.value is SchedulesLoad.Loading) _load.value = SchedulesLoad.Failed
            }
        }
    }

    private suspend fun reload() {
        try {
            val runtimes = gateway.runtimes()
            val masters = gateway.masters()
            val zone = gateway.zone()
            _now.value = clock()
            _load.value = SchedulesLoad.Loaded(runtimes, masterRows(masters, runtimes, zone), zone)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "schedules failed", e)
            if (_load.value !is SchedulesLoad.Loaded) _load.value = SchedulesLoad.Failed // a refresh failure keeps the lists
        }
    }

    fun refreshClock() { _now.value = clock() }

    private fun write(fallback: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, fallback, e)
                toasts.send(scheduleErrorText(e, fallback))
            }
            reload()
        }
    }

    fun pause(r: RuntimeScheduleView) = write(ScheduleCopy.PAUSE_FAILED) { gateway.pause(r.id) }

    /** Nothing missed and nothing held: no choice to make, so Resume goes straight through (`ScheduleControls`). */
    fun resume(r: RuntimeScheduleView) = write(ScheduleCopy.RESUME_FAILED) {
        val preview = gateway.resumePreview(r.id)
        if (preview.missedCount == 0 && preview.held.isEmpty()) gateway.resume(r.id, ResumeChoice()) else opens.send(r.id)
    }

    /** The outage path: the detail opens the same dialog without the pause heading. */
    fun decide(r: RuntimeScheduleView) { viewModelScope.launch { opens.send(r.id) } }

    fun cancel(r: RuntimeScheduleView, reason: String) = write(ScheduleCopy.CANCEL_FAILED) { gateway.cancel(r.id, reason.trim()) }
    fun remove(r: RuntimeScheduleView) = write(ScheduleCopy.REMOVE_FAILED) { gateway.remove(r.id) }
    fun deleteMaster(id: String) = write(ScheduleCopy.DELETE_FAILED) { gateway.deleteMaster(id) }

    /** The Enable dialog's success (XO's toast). */
    fun enabled(row: RuntimeScheduleRow) {
        viewModelScope.launch {
            toasts.send(ScheduleCopy.enabled(row.label))
            reload()
        }
    }

    fun toast(text: String) { viewModelScope.launch { toasts.send(text) } }

    /** [exactAlarmsAllowed]: the app's [com.trajectorypro.solo.background.ExactAlarmState.allowed]; the default shows no banner. */
    class Factory(
        private val gateway: ScheduleGateway,
        private val exactAlarmsAllowed: StateFlow<Boolean> = MutableStateFlow(true),
        private val clock: () -> Long = System::currentTimeMillis,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            SchedulesViewModel(gateway, clock, exactAlarmsAllowed) as T
    }

    private companion object { const val TAG = "Schedules" }
}
