package com.trajectorypro.solo.background

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.trajectorypro.solo.SoloApplication

/**
 * The alarm [AndroidWakeAlarms] arms. It wakes the runtime under `goAsync` (design call B5); an exact alarm starts
 * [RunService] instead (B6), and the tick runs inside it.
 */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_ALARM) return
        val app = context.applicationContext as SoloApplication
        if (intent.getBooleanExtra(EXTRA_EXACT, false) && WakeRunner.startServiceWake(app, "alarm")) return
        WakeRunner.wakeAsync(this, app, "alarm")
    }

    companion object {
        const val ACTION_ALARM = "com.trajectorypro.solo.ALARM"
        const val EXTRA_EXACT = "exact"
    }
}
