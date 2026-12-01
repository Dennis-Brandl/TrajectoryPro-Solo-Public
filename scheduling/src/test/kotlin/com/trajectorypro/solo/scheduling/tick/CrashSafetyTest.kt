package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.NOW
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.ONCE
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.SECOND
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.wf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * S4: an ending is one transaction. A failure after the child's run is created rolls the ending back
 * whole, and a later tick (after a restart: a fresh [ScheduleTick]) chains it exactly once. On the
 * device the rollback also removes the run (Task 10); the in-memory engine store is not in the
 * schedule transaction (T6-6), so only the schedule side is asserted here.
 */
internal class CrashSafetyTest {
    private val s = TickFixture()

    @Test
    fun anEndedRunIsChainedOnceAfterARestart() {
        val id = s.enable(ONCE, """[{"workflow":${wf("Blend Batch")},"chain":[{"workflow":${wf("Move Material")},"triggerOn":["completed"]}]}]""")
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        val before = s.runs(id)
        val createdBefore = s.engine.created

        s.engine.failAfterCreate = "the process died"
        assertEquals(0, ScheduleTick(s.ctx).run(NOW).chains)

        // The child's run was created, then the unit failed: the item-run state is as it was.
        assertEquals(createdBefore + 1, s.engine.created)
        assertEquals(before, s.runs(id))
        assertEquals("started", s.statuses(id)["Blend Batch"])

        s.engine.failAfterCreate = null
        val restarted = ScheduleTick(s.ctx)
        assertEquals(1, restarted.run(NOW + SECOND).chains)

        val after = s.runs(id)
        assertEquals("finished", after.getValue("Blend Batch").status)
        val child = after.getValue("Move Material")
        assertEquals("started", child.status)
        assertEquals(child.id, s.instanceOf(child).scheduleItemRunId)

        assertEquals(0, restarted.run(NOW + 2 * SECOND).chains)
        assertEquals(setOf("Blend Batch", "Move Material"), s.runs(id).keys)
        assertEquals(createdBefore + 2, s.engine.created)
    }
}
