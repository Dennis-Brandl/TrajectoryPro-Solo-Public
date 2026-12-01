package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.MINUTE
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.at
import com.trajectorypro.solo.scheduling.tick.TickZoneTest.Companion.DAILY_0700
import com.trajectorypro.solo.scheduling.tick.TickZoneTest.Companion.ONE
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The phone's clock is set back (a manual change, a network time correction). Review focus 1. */
internal class ClockBackwardsTest {
    private val s = TickFixture()
    private val tick = ScheduleTick(s.ctx)

    @Test
    fun aClockSetBackNeverRefiresASlot() {
        val id = s.enable(DAILY_0700, ONE)

        assertEquals(1, tick.run(at("07:00")).fired)
        assertEquals(0, tick.run(at("06:30")).fired)
        assertEquals(0, tick.run(at("07:05")).fired)

        assertEquals(1, s.occurrences(id).count { it.scheduledAt == at("07:00") })
        assertEquals(1, s.occurrences(id).size)
        assertEquals(at("07:00", "10"), s.rowOf(id).nextFireAt)
    }

    @Test
    fun aClockThatMovedBackwardsScansForLostRunsAtOnce() {
        val id = s.enable(DAILY_0700, ONE)
        tick.run(at("07:00"))
        val run = s.runs(id).getValue("Blend Batch")
        s.endings.forget(run.workflowInstanceId!!)

        // Within the minute going forwards: no scan.
        tick.run(at("07:00") + 30_000)
        assertNull(s.runs(id).getValue("Blend Batch").lostSeenAt)

        // Ten minutes back: the scan does not wait the minute out.
        tick.run(at("07:00") - 10 * MINUTE)
        assertEquals(at("07:00") - 10 * MINUTE, s.runs(id).getValue("Blend Batch").lostSeenAt)
    }
}
