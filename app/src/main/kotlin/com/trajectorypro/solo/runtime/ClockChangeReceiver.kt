package com.trajectorypro.solo.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Runs the scheduler when the wall clock is set or the phone's zone changes (S2): the in-process wake
 * timer is a coroutine `delay` on the monotonic clock, so neither moves it. [EngineRuntime.wakeFor]
 * settles at once (pump, tick, arm): the tick follows the new zone before an old-zone instant can
 * fire, and the timer is re-armed against the new wall clock. Registered by [com.trajectorypro.solo.SoloApplication]
 * on its context, so it works while the process lives; a dead process is woken by the coordinator's alarm (B4).
 */
class ClockChangeReceiver(
    private val scope: CoroutineScope,
    private val runtime: () -> EngineRuntime,
) : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in ACTIONS) return
        scope.launch {
            val rt = try {
                runtime()
            } catch (e: Exception) {
                Log.e(TAG, "no runtime to wake for $action", e)
                return@launch
            }
            rt.wakeFor(action)
        }
    }

    companion object {
        private const val TAG = "SoloClock"
        val ACTIONS = setOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)

        fun filter() = IntentFilter().apply { ACTIONS.forEach(::addAction) }
    }
}
