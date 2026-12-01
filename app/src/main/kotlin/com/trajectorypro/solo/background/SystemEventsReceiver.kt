package com.trajectorypro.solo.background

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.trajectorypro.solo.SoloApplication

/**
 * Boot, app update and exact-alarm permission changes. Alarms do not survive a reboot or an update, so each
 * wakes the runtime (its tick re-arms them), through the service when Android allows it; the permission broadcast first re-reads [ExactAlarmState].
 * A slot that passed while the phone was off fires once, late, inside the tolerance: the tick's unique keys
 * make a repeated broadcast harmless.
 */
class SystemEventsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in ACTIONS) return
        val app = context.applicationContext as SoloApplication
        app.exactAlarms.refresh()
        // Boot and update may start a foreground service from the background (B6); the permission change may not.
        if (action != PERMISSION_CHANGED && WakeRunner.startServiceWake(app, action)) return
        WakeRunner.wakeAsync(this, app, action)
    }

    private companion object {
        const val PERMISSION_CHANGED = "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
        val ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            PERMISSION_CHANGED,
        )
    }
}
