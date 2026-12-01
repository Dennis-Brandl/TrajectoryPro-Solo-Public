package com.trajectorypro.solo.background

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/** The one wake alarm (design call B4): [set] arms it at a plan's instant, or cancels it for null. */
interface WakeAlarms {
    fun set(plan: AlarmPlan?)
}

/** The platform calls behind [AndroidWakeAlarms]; a seam so a test can make the exact call refuse. */
interface AlarmApi {
    fun exact(at: Long, pi: PendingIntent)
    fun inexact(at: Long, pi: PendingIntent)
    fun cancel(pi: PendingIntent)
}

/** [AlarmManager] with `RTC_WAKEUP` alarms that fire in Doze. */
class SystemAlarmApi(context: Context) : AlarmApi {
    private val manager = context.getSystemService(AlarmManager::class.java)
    override fun exact(at: Long, pi: PendingIntent) = manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
    override fun inexact(at: Long, pi: PendingIntent) = manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
    override fun cancel(pi: PendingIntent) = manager.cancel(pi)
}

/**
 * One [PendingIntent] (request code 0) to [WakeReceiver], replaced on each [set] and cancelled for null. An exact
 * alarm the system refuses (the permission was revoked since it was read) falls back to an inexact one at the same
 * instant. A plan equal to the last one set in this process is skipped.
 */
class AndroidWakeAlarms(
    private val context: Context,
    private val api: AlarmApi = SystemAlarmApi(context),
) : WakeAlarms {
    private var last: AlarmPlan? = null
    private var haveLast = false

    private var lastIntent: Intent? = null

    /** The intent the last [set] armed (test seam; the platform does not let a test read a PendingIntent's extras). */
    internal fun lastIntentForTest(): Intent? = lastIntent

    /**
     * The alarm's intent. [WakeReceiver.EXTRA_EXACT] says whether the alarm armed was exact, so the receiver
     * knows it may start the service (B6). Extras are ignored by `filterEquals`, so request code 0 still finds it.
     */
    private fun pendingIntent(exact: Boolean): PendingIntent {
        val intent = Intent(context, WakeReceiver::class.java)
            .setAction(WakeReceiver.ACTION_ALARM)
            .putExtra(WakeReceiver.EXTRA_EXACT, exact)
        lastIntent = intent
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    @Synchronized
    override fun set(plan: AlarmPlan?) {
        if (haveLast && plan == last) return
        if (plan == null) {
            val pi = pendingIntent(exact = false)
            api.cancel(pi)
            pi.cancel() // also drops the PendingIntent itself, so a FLAG_NO_CREATE lookup finds nothing
        } else if (plan.exact) {
            try {
                api.exact(plan.at, pendingIntent(exact = true))
            } catch (e: SecurityException) {
                Log.w(TAG, "exact alarm refused, using an inexact one", e)
                api.inexact(plan.at, pendingIntent(exact = false))
            }
        } else {
            api.inexact(plan.at, pendingIntent(exact = false))
        }
        last = plan
        haveLast = true
    }

    private companion object {
        const val TAG = "SoloAlarms"
    }
}
