package com.trajectorypro.solo.background

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.StateFlow

/** The app's way to [RunService]. */
interface ServiceControl {
    /** Keep the service up and show [runningText]; false when Android refused the start. */
    fun keep(runningText: String): Boolean

    /** Start for one wake (design call B6); false when refused. */
    fun wake(reason: String): Boolean

    /** Ask the service to stop keeping; it stops itself once no wake is in flight. False when the ask was refused. */
    fun stop(): Boolean

    val running: StateFlow<Boolean>
}

/**
 * [ServiceControl] over `startForegroundService`; an Android 12+ refusal is logged and returned as false. [starter]
 * is a seam so a test can make the start refuse.
 */
class AndroidServiceControl(
    context: Context,
    private val starter: (Context, Intent) -> Unit = { c, i -> ContextCompat.startForegroundService(c, i) },
) : ServiceControl {
    private val context = context.applicationContext

    /** A refused [keep] is logged once until a [keep] succeeds again (the coordinator calls it on every pass). */
    @Volatile private var keepRefusedLogged = false

    override fun keep(runningText: String): Boolean {
        val previous = RunService.presetText(runningText)
        val started = try {
            start(
                Intent(context, RunService::class.java).setAction(RunService.ACTION_KEEP).putExtra(RunService.EXTRA_TEXT, runningText)
                    .putExtra(RunService.EXTRA_SEQ, RunService.nextKeepSeq()),
                logRefusal = !keepRefusedLogged,
            )
        } catch (e: Exception) {
            RunService.restoreText(previous)
            throw e
        }
        if (!started) RunService.restoreText(previous)
        keepRefusedLogged = !started
        return started
    }

    override fun wake(reason: String): Boolean = start(
        Intent(context, RunService::class.java).setAction(RunService.ACTION_WAKE).putExtra(RunService.EXTRA_REASON, reason),
    )

    /**
     * T7: first marks every keep sent so far as superseded (a keep still on its way then does not keep). A live
     * in-process [RunService] gets the stop directly on the main thread ([RunService.requestStop]); only when there
     * is none is [RunService.ACTION_STOP] sent through `startForegroundService` (the service calls `startForeground`,
     * then decides). Never `stopService`, which could cut off a wake in flight. A refused send is logged and returns
     * false, so the coordinator keeps the service counted as kept and asks again on its next pass.
     */
    override fun stop(): Boolean {
        RunService.supersedeKeeps()
        if (RunService.requestStop()) return true
        val sent = start(Intent(context, RunService::class.java).setAction(RunService.ACTION_STOP), logRefusal = false)
        if (!sent) Log.w(TAG, "stop refused while no service is live; asked again on the next pass")
        return sent
    }

    override val running: StateFlow<Boolean> get() = RunService.RUNNING

    private fun start(intent: Intent, logRefusal: Boolean = true): Boolean = try {
        starter(context, intent)
        true
    } catch (e: Exception) {
        if (Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException) {
            if (logRefusal) Log.w(TAG, "foreground service start refused", e)
            false
        } else {
            throw e
        }
    }

    private companion object {
        const val TAG = "SoloService"
    }
}
