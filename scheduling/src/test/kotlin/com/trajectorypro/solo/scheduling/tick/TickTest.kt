package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.ENABLED_AT
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.SECOND
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.at
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.wf
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** [ScheduleTick]: the result it reports and when the app must wake it (S6). */
internal class TickTest {
    private val s = TickFixture()
    private val tick = ScheduleTick(s.ctx)
    private val one = """[{"workflow":${wf("Blend Batch")}}]"""

    /** Moved from fire.test.ts. */
    @Test
    fun `runScheduleTick reports the slots fired`() {
        s.enable(DAILY_0800, one)
        assertEquals(TickResult(chains = 0, catchup = 0, fired = 1, lost = 0, finished = 0, recorded = 0, zoneChanges = 0), tick.run(at("08:00")))
        assertEquals(TickResult(0, 0, 0, 0, 0, 0, 0), tick.run(at("08:00") + 5 * SECOND))
    }

    @Test
    fun nextWakeAtIsTheEarliestActiveSlotOrNowWhileWorkIsPending() {
        assertNull(tick.nextWakeAt(ENABLED_AT))

        val daily = s.enable(DAILY_0800, one)
        val paused = s.enable(DAILY_0700, one)
        s.setRuntime(paused) { it.copy(status = "paused") }
        assertEquals(at("08:00"), tick.nextWakeAt(ENABLED_AT))

        // A catch-up being carried out.
        s.setRuntime(daily) { it.copy(catchupMode = "all") }
        assertEquals(ENABLED_AT, tick.nextWakeAt(ENABLED_AT))
        s.setRuntime(daily) { it.copy(catchupMode = null) }

        // A start_requested row (Resume's "start" for a held chain) is work for the next tick.
        tick.run(at("08:00"))
        val run = s.runs(daily).getValue("Blend Batch")
        s.memory.transaction {
            insertItemRun(ItemRunRow(
                UUID.randomUUID().toString(), run.occurrenceId, "other-item", run.id, null, null,
                "start_requested", null, null, null, null, at("08:00"), null, null,
            ))
        }
        assertEquals(at("08:01"), tick.nextWakeAt(at("08:01")))
    }

    @Test
    fun aLostRunIsConfirmedByItsOwnWake() {
        val id = s.enable(TickFixture.ONCE, one)
        tick.run(at("08:00"))
        val run = s.runs(id).getValue("Blend Batch")
        s.endings.forget(run.workflowInstanceId!!)

        // The first look, a minute after the last scan.
        tick.run(at("08:01"))
        assertEquals(at("08:01"), s.runs(id).getValue("Blend Batch").lostSeenAt)
        assertEquals(at("08:02"), tick.nextWakeAt(at("08:01")))

        // The wake it asked for, with nothing else going on: lost, and the once Runtime finishes.
        val r = tick.run(at("08:02"))
        assertEquals(1, r.lost)
        assertEquals(1, r.finished)
        assertEquals("lost", s.statuses(id)["Blend Batch"])
        assertEquals("finished", s.rowOf(id).status)
        assertNull(tick.nextWakeAt(at("08:02")))
    }

    companion object {
        const val DAILY_0800 = """{"type":"daily","every":1,"times":["08:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""
        const val DAILY_0700 = """{"type":"daily","every":1,"times":["07:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""
    }
}
