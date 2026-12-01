package com.trajectorypro.solo.background

/** The next instants the runtime must wake for: the engine's timed work and the scheduler's next slot. */
data class WakeTargets(val engineAt: Long?, val schedulerAt: Long?)

data class AlarmPlan(val at: Long, val exact: Boolean)

/** Pure background decisions (design calls B3 and B4); no Android types. */
object BackgroundPolicy {
    const val INEXACT_TOLERANCE_MINUTES = 60

    fun lateToleranceMinutes(setting: Int, exactAllowed: Boolean): Int =
        if (exactAllowed) setting else maxOf(setting, INEXACT_TOLERANCE_MINUTES)

    /** B3: the service runs exactly while the engine has timed work. */
    fun serviceNeeded(t: WakeTargets): Boolean = t.engineAt != null

    /** An engine wake at least this far ahead joins the alarm even while the service runs (the C1 backstop). */
    const val BACKSTOP_MIN_MS = 60_000L

    /**
     * B4: one alarm at the scheduler's wake. The engine's wake joins when the service cannot run, and, as a backstop,
     * while it runs when that wake is at least [BACKSTOP_MIN_MS] after [now] (a long timer must not depend on the wake
     * lock alone; a near gate re-check never re-arms the alarm every second).
     */
    fun alarm(t: WakeTargets, exactAllowed: Boolean, serviceRunning: Boolean, now: Long): AlarmPlan? {
        val engine = t.engineAt?.takeIf { !serviceRunning || it - now >= BACKSTOP_MIN_MS }
        val at = listOfNotNull(t.schedulerAt, engine).minOrNull() ?: return null
        return AlarmPlan(at, exactAllowed)
    }

    /** M8: the ongoing text of a service started only for a wake (an alarm, a boot). */
    const val CHECKING_TEXT = "Checking schedules"

    fun runningText(liveRuns: Int): String =
        if (liveRuns == 1) "1 workflow running" else "$liveRuns workflows running"
}
