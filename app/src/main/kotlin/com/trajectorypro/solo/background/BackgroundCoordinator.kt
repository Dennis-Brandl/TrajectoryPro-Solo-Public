package com.trajectorypro.solo.background

import android.util.Log
import com.trajectorypro.solo.run.RunGateway
import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.schedule.ScheduleGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Applies the background policy after every runtime change: on each [EngineRuntime.wakes] or [EngineRuntime.changes]
 * emission, each [exactAllowed], [visible] and [ServiceControl.running] change, one pass
 *  1. reads the live runs and the needs-attention count;
 *  2. keeps [RunService] up exactly while the engine has timed work (B3), calling [ServiceControl.keep] when it has not
 *     kept it yet, the ongoing text changed or the service is not running (M6; the service renews its own wake lock,
 *     C1). Otherwise it calls [ServiceControl.stop] if this coordinator had kept the service (a start still on its way
 *     counts), again on each pass until a stop is accepted (T7). A service running only for a
 *     wake (B6) is left alone: it stops itself when the wake is done. [ServiceControl.running] is an input so a
 *     service the system killed and restarted is kept again while timed work exists;
 *  3. sets the one wake alarm (B4), with the engine's wake when the service is neither started nor running (a
 *     refused re-start of a running service, or a throwing [ServiceControl.keep], still counts as up when it runs), or
 *     when it is at least a minute away (the C1 backstop); then releases the wake paths waiting in [awaitApplied] (I2);
 *  4. updates the step and attention notifications (B7). While [Notices.enabled] is false nothing is applied: a
 *     visible pass still records the waiting steps as seen, and a hidden pass is skipped, so no step is recorded as
 *     posted while nothing can be shown.
 *
 * Passes are serial (one collector) and conflated, so [stepNotices] and the instance memory of [alarms] and [notices]
 * are never used concurrently. A failing pass is logged and the next emission runs a new one. It never calls the
 * engine or the scheduler (single writer); the caller runs it on [kotlinx.coroutines.Dispatchers.IO].
 */
class BackgroundCoordinator(
    private val runtime: EngineRuntime,
    private val runs: RunGateway,
    private val schedules: ScheduleGateway,
    private val alarms: WakeAlarms,
    private val services: ServiceControl,
    private val notices: Notices,
    private val exactAllowed: StateFlow<Boolean>,
    private val visible: StateFlow<Boolean>,
    private val stepNotices: StepNotices = StepNotices(),
    /** Wall-clock now for the backstop alarm (the runtime's targets are wall-clock instants). */
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** True from a [ServiceControl.keep] that returned true until a [ServiceControl.stop] that returned true. */
    private var kept = false

    /** The text of the last accepted keep (M6: keep again only when it changes). */
    private var keptText: String? = null

    /** Whether this coordinator applies the policy for [runtime]. */
    fun isFor(runtime: EngineRuntime): Boolean = this.runtime === runtime

    /** The targets of the last pass that set the alarm (I2). */
    private val applied = MutableStateFlow<WakeTargets?>(null)

    /**
     * I2: suspends until a pass has set the alarm for [target], or for the runtime's current targets when [target] was
     * superseded (a later pass), or [timeoutMs] passed. True when applied. A wake path calls it after
     * [EngineRuntime.wakeFor] so it never lets go before the next alarm is armed.
     */
    suspend fun awaitApplied(target: WakeTargets, timeoutMs: Long = 5_000): Boolean =
        withTimeoutOrNull(timeoutMs) { applied.first { it == target || (it != null && it == runtime.wakes.value) } } != null

    fun start(scope: CoroutineScope): Job = scope.launch {
        // filterNotNull: no pass before the runtime's first arm, so a cold start never cancels the stored alarm (I3).
        combine(runtime.wakes.filterNotNull(), runtime.changes.onStart { emit(Unit) }, exactAllowed, visible, services.running) { wakes, _, _, _, _ -> wakes }
            .conflate()
            .collect { wakes ->
                try {
                    pass(wakes)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "background pass failed", e)
                }
            }
    }

    private suspend fun pass(wakes: WakeTargets) {
        val liveRuns = runs.liveRuns()
        val attention = schedules.needsAttentionCount()
        val serviceUp = if (BackgroundPolicy.serviceNeeded(wakes)) {
            val text = BackgroundPolicy.runningText(liveRuns.size)
            if (kept && text == keptText && services.running.value) {
                true // M6: already kept with this text; the service renews its own wake lock (C1)
            } else {
                val started = try {
                    services.keep(text)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "service start failed", e)
                    false
                }
                if (started) {
                    kept = true
                    keptText = text
                }
                started || services.running.value
            }
        } else {
            if (kept) {
                val stopped = try {
                    services.stop()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "service stop failed", e)
                    false
                }
                if (stopped) { // T7: a refused stop is asked again on the next pass
                    kept = false
                    keptText = null
                }
            }
            false
        }
        alarms.set(BackgroundPolicy.alarm(wakes, exactAllowed.value, serviceRunning = serviceUp, now = now()))
        applied.value = wakes
        val isVisible = visible.value
        when {
            notices.enabled() -> notices.apply(stepNotices.next(liveRuns, attention, isVisible))
            isVisible -> stepNotices.next(liveRuns, attention, visible = true) // seen, nothing to show
        }
    }

    private companion object {
        const val TAG = "SoloBackground"
    }
}
