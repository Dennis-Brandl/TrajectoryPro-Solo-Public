package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Solo-side contract of the due-work API (Task 10 interfaces): `runDue()`, `nextWakeAt()`, and the
 * `onWake` hook (no reference counterpart: the reference polls / LISTENs; Plan 7 arms an alarm).
 */
internal class DueWorkApiTest : DueWorkTestBase() {
    private fun gateAt(oid: String, cycle: Int) = linear(
        oid, step("g", "GATE", """"gate_config":{"cycle_seconds":$cycle,"source":"return false;"}"""),
    )

    @Test
    fun runDueRunsEveryDueRowAndNothingElse() {
        val a = start(gateAt("wf-a", 2))
        val b = start(gateAt("wf-b", 7))
        assertEquals(at(2), row(a, "g")!!.wakeAt)
        assertEquals(at(7), row(b, "g")!!.wakeAt)

        advance(3)
        engine.runDue()
        assertEquals(at(5), row(a, "g")!!.wakeAt, "a was due: re-armed one cycle from now")
        assertEquals(at(7), row(b, "g")!!.wakeAt, "b was not due: untouched")

        advance(10)
        engine.runDue()
        assertEquals(at(15), row(a, "g")!!.wakeAt, "due at 5, evaluated at 13, re-armed one 2 s cycle on")
        assertEquals(at(20), row(b, "g")!!.wakeAt, "due at 7, evaluated at 13, re-armed 7 s on")
    }

    @Test
    fun nextWakeAtIsTheEarliestPendingWakeOfARunningInstance() {
        assertNull(engine.nextWakeAt())
        val a = start(gateAt("wf-a", 2))
        start(gateAt("wf-b", 7))
        assertEquals(at(2), engine.nextWakeAt())
        advance(2); engine.runDue()
        assertEquals(at(4), engine.nextWakeAt())
        // A paused instance's rows do not count (nothing evaluates while paused).
        setStatus(a, "paused")
        assertEquals(at(7), engine.nextWakeAt())
    }

    @Test
    fun nextWakeAtIsNullOnceNothingIsWaiting() {
        val id = start(linear("wf-t", step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":30}""")))
        assertEquals(at(30), engine.nextWakeAt())
        advance(30); engine.runDue()
        assertEquals("completed", status(id))
        assertNull(engine.nextWakeAt())
    }

    @Test
    fun onWakeFiresWhenAUnitStoresAWakeAt() {
        var fired = 0
        engine.onWake = { fired++ }
        start(gateAt("wf-a", 2)) // activation parks the gate and stores a wake_at
        assertTrue(fired >= 1, "park stores a wake")
        val afterPark = fired
        advance(2); engine.runDue() // the FALSE evaluation re-arms
        assertTrue(fired > afterPark, "re-arm stores a wake")
        val afterRearm = fired
        engine.runDue() // nothing due
        assertEquals(afterRearm, fired)
    }

    @Test
    fun onWakeDoesNotFireForARunWithNoTimers() {
        var fired = 0
        engine.onWake = { fired++ }
        start(linear("wf-plain", step("g", "GATE", """"gate_config":{"source":"return true;"}""")))
        assertEquals(0, fired)
    }

    @Test
    fun dueRowsAreEvaluatedOldestWakeFirstAcrossInstances() {
        // Two instances due at once: the unit claims oldest updated_at first (deterministic order),
        // and runDue keeps going until both ran.
        val a = start(gateAt("wf-a", 2))
        advance(1)
        val b = start(gateAt("wf-b", 2))
        advance(10)
        engine.runDue()
        assertEquals(StepState.WAITING_GATE, state(a, "g"))
        assertEquals(at(13), row(a, "g")!!.wakeAt)
        assertEquals(at(13), row(b, "g")!!.wakeAt)
    }
}
