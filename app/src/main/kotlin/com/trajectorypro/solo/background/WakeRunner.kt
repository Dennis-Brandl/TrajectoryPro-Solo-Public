package com.trajectorypro.solo.background

import android.content.BroadcastReceiver
import android.util.Log
import com.trajectorypro.solo.SoloApplication
import java.util.concurrent.atomic.AtomicInteger
import com.trajectorypro.solo.runtime.EngineRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long a receiver may hold its `goAsync` result: the system allows about a minute. */
internal const val RECEIVER_BUDGET_MS = 50_000L

/** The goAsync path both background receivers share: wake the runtime within the budget, then finish. */
internal object WakeRunner {
    private const val TAG = "SoloWake"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val finished = AtomicInteger()

    /** How many wakes have finished (test seam: lets a test wait for a delivered broadcast). */
    internal fun finishedCountForTest(): Int = finished.get()

    /**
     * [BroadcastReceiver.goAsync], wake the runtime for [reason] on IO and wait until the coordinator armed the next
     * alarm (I2), then `finish()`; a throwing runtime is logged.
     */
    fun wakeAsync(receiver: BroadcastReceiver, app: SoloApplication, reason: String) {
        val pending = receiver.goAsync() // null when not delivered by the system (a test calling onReceive)
        scope.launch {
            try {
                wakeAndAwait(app, reason, RECEIVER_BUDGET_MS)
            } finally {
                pending?.finish()
                finished.incrementAndGet()
            }
        }
    }

    /**
     * M4: [ServiceControl.wake] for a receiver; any exception (not only a refusal, which returns false) is logged and
     * counts as not started, so the receiver falls back to [wakeAsync] instead of crashing.
     */
    fun startServiceWake(app: SoloApplication, reason: String): Boolean =
        runCatching { app.services.wake(reason) }
            .onFailure { Log.e(TAG, "service start for $reason failed; waking under goAsync", it) }
            .getOrDefault(false)

    /** M5: wake with no receiver to hold (the service could not enter the foreground); best effort. */
    fun wakeDetached(app: SoloApplication, reason: String) {
        scope.launch { wakeAndAwait(app, reason, RECEIVER_BUDGET_MS) }
    }

    /**
     * [EngineRuntime.wakeFor] then [SoloApplication.awaitBackgroundApplied], within [budgetMs]; never throws (logs).
     * Shared by the receivers and [RunService].
     */
    suspend fun wakeAndAwait(app: SoloApplication, reason: String, budgetMs: Long) {
        try {
            withTimeoutOrNull(budgetMs) {
                app.runtime.wakeFor(reason)
                app.awaitBackgroundApplied()
                true
            } ?: Log.w(TAG, "wake for $reason ran past its budget")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "wake for $reason failed", e)
        }
    }
}
