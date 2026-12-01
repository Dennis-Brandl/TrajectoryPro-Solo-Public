package com.trajectorypro.solo.background

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BackgroundPolicyTest {
    private val T0 = 1_760_000_000_000L
    @Test
    fun withExactAlarmsTheToleranceIsTheSetting() {
        assertEquals(15, BackgroundPolicy.lateToleranceMinutes(15, true))
        assertEquals(5, BackgroundPolicy.lateToleranceMinutes(5, true))
    }

    @Test
    fun withoutExactAlarmsTheAlarmIsInexactAndTheToleranceIsAtLeastAnHour() {
        assertEquals(60, BackgroundPolicy.lateToleranceMinutes(15, false))
        assertEquals(60, BackgroundPolicy.lateToleranceMinutes(60, false))
        assertEquals(
            AlarmPlan(1000, exact = false),
            BackgroundPolicy.alarm(WakeTargets(null, 1000), exactAllowed = false, serviceRunning = false, now = 0),
        )
    }

    @Test
    fun theServiceRunsExactlyWhileTheEngineHasTimedWork() {
        assertTrue(BackgroundPolicy.serviceNeeded(WakeTargets(5, null)))
        assertFalse(BackgroundPolicy.serviceNeeded(WakeTargets(null, 5)))
        assertFalse(BackgroundPolicy.serviceNeeded(WakeTargets(null, null)))
    }

    @Test
    fun theAlarmIsTheSchedulerWakeWhileTheServiceRunsAndTheEngineWakeIsNear() {
        assertEquals(AlarmPlan(900, true), BackgroundPolicy.alarm(WakeTargets(10, 900), true, serviceRunning = true, now = 0))
        assertNull(BackgroundPolicy.alarm(WakeTargets(10, null), true, true, now = 0))
    }

    /** C1 backstop: an engine wake a minute or more away joins the alarm even while the service runs. */
    @Test
    fun anEngineWakeThirtyMinutesAwayIsABackstopAlarmWhileTheServiceRuns() {
        val now = T0
        val engineAt = now + 30 * 60_000L
        assertEquals(
            AlarmPlan(engineAt, true),
            BackgroundPolicy.alarm(WakeTargets(engineAt, now + 60 * 60_000L), true, serviceRunning = true, now = now),
        )
        assertEquals(
            AlarmPlan(now + 10 * 60_000L, true),
            BackgroundPolicy.alarm(WakeTargets(engineAt, now + 10 * 60_000L), true, serviceRunning = true, now = now),
        )
        assertEquals(AlarmPlan(engineAt, false), BackgroundPolicy.alarm(WakeTargets(engineAt, null), false, true, now = now))
        assertEquals(
            AlarmPlan(now + 60_000L, true),
            BackgroundPolicy.alarm(WakeTargets(now + 60_000L, null), true, true, now = now),
        )
    }

    /** C1 backstop: a near engine wake (a gate re-check) stays out of the alarm while the service runs. */
    @Test
    fun anEngineWakeFiveSecondsAwayIsExcludedWhileTheServiceRuns() {
        val now = T0
        assertNull(BackgroundPolicy.alarm(WakeTargets(now + 5_000, null), true, serviceRunning = true, now = now))
        assertNull(BackgroundPolicy.alarm(WakeTargets(now + 59_999, null), true, serviceRunning = true, now = now))
        assertEquals(
            AlarmPlan(now + 600_000, true),
            BackgroundPolicy.alarm(WakeTargets(now + 5_000, now + 600_000), true, serviceRunning = true, now = now),
        )
        assertNull(BackgroundPolicy.alarm(WakeTargets(now - 5_000, null), true, serviceRunning = true, now = now)) // overdue
    }

    @Test
    fun aRefusedServiceMovesTheEngineWakeIntoTheAlarm() {
        assertEquals(AlarmPlan(10, true), BackgroundPolicy.alarm(WakeTargets(10, 900), true, serviceRunning = false, now = 0))
        assertEquals(AlarmPlan(10, true), BackgroundPolicy.alarm(WakeTargets(10, null), true, false, now = 0))
    }

    @Test
    fun nothingToWakeForArmsNothing() {
        assertNull(BackgroundPolicy.alarm(WakeTargets(null, null), true, false, now = 0))
    }

    @Test
    fun theOngoingTextCountsWorkflows() {
        assertEquals("1 workflow running", BackgroundPolicy.runningText(1))
        assertEquals("2 workflows running", BackgroundPolicy.runningText(2))
        assertEquals("Checking schedules", BackgroundPolicy.CHECKING_TEXT)
    }
}
