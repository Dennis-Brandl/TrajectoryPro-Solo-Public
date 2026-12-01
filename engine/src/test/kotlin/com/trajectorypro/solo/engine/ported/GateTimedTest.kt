package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.UserAction
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/gate-timed.test.ts (spec 2026-10-13 §3), including the pause/resume
 * re-arm cases (Task 12). The GOTO re-entry
 * case is ported with Task 11 (its ACTION PROXY only parks and is failed by a submitted `fail`).
 */
internal class GateTimedTest : DueWorkTestBase() {

    /** START -> GATE(gate_config) -> END, with a Flag.Value property the condition modes read. */
    private fun gateSpec(oid: String, gateConfig: String): JsonElement = linear(
        oid,
        step("g", "GATE", """"gate_config":$gateConfig,"input_parameter_specifications":[{"id":"f","default_value":"Flag.Value","value_type":"property"}]"""),
        """"value_property_specifications":[{"name":"Flag","entries":[{"name":"Value","value":"closed"}]}]""",
    )

    @Test
    fun timerParksUntilTheDeadlineOpensExactlyAtItAndRecordsTheCause() {
        val id = start(gateSpec("wf-timer", """{"mode":"timer","delay_seconds":240}"""))
        val parked = row(id, "g")!!
        assertEquals(StepState.WAITING_GATE, parked.state)
        assertEquals(T0, parked.startedAt)
        assertEquals(at(240), parked.wakeAt)

        advance(239); pump()
        assertEquals(StepState.WAITING_GATE, state(id, "g"))

        advance(1); pump()
        assertEquals("completed", status(id))
        assertEquals(listOf("EXECUTING" to null, "OPENED" to "timer (4 min)", "COMPLETED" to null), traceOf(id, "g"))
    }

    @Test
    fun conditionOrTimerReChecksOnItsCycleNeverSleepsPastTheDeadlineOpensOnTheTimer() {
        val id = start(gateSpec("wf-cot-timer", """{"mode":"condition_or_timer","delay_seconds":5,"cycle_seconds":2,"source":"return f === 'open';"}"""))
        assertEquals(at(2), row(id, "g")!!.wakeAt)

        advance(2); pump()
        assertEquals(at(4), row(id, "g")!!.wakeAt)

        advance(2); pump()
        assertEquals(at(5), row(id, "g")!!.wakeAt, "min(now + 2 = start+6, deadline = start+5)")

        advance(1); pump()
        assertEquals("completed", status(id))
        assertEquals(listOf("EXECUTING" to null, "OPENED" to "timer (5 s)", "COMPLETED" to null), traceOf(id, "g"))
    }

    @Test
    fun conditionOrTimerTheConditionOpensItBeforeTheDeadline() {
        val id = start(gateSpec("wf-cot-cond", """{"mode":"condition_or_timer","delay_seconds":600,"cycle_seconds":2,"source":"return f === 'open';"}"""))
        setProps(id, "Flag.Value" to "open")
        advance(2); pump()
        assertEquals("completed", status(id))
        assertEquals(listOf("EXECUTING" to null, "OPENED" to "condition", "COMPLETED" to null), traceOf(id, "g"))
    }

    @Test
    fun conditionOrTimerAScriptErrorBeforeTheDeadlineStillFailsTheStep() {
        val id = start(gateSpec("wf-cot-err", """{"mode":"condition_or_timer","delay_seconds":600,"source":"throw new Error('boom');"}"""))
        assertEquals("errored", status(id))
        assertEquals(StepState.ERRORED, state(id, "g"))
    }

    @Test
    fun aPlainConditionGateWritesNoOpenedRow() {
        val id = start(gateSpec("wf-plain", """{"cycle_seconds":2,"source":"return true;"}"""))
        assertEquals(listOf("EXECUTING" to null, "COMPLETED" to null), traceOf(id, "g"))
    }

    @Test
    fun aPausedInstanceNeverEvaluatesATimerGateEvenPastItsDeadline() {
        // Resume (re-arm + open) is Task 12; the status-gated claim (§5.7) is what this covers.
        val id = start(gateSpec("wf-pause-past", """{"mode":"timer","delay_seconds":10}"""))
        setStatus(id, "paused")
        advance(20); pump()
        assertEquals("paused", status(id))
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
    }

    @Test
    fun anExpiredBoundGateOpensWithoutFetching() {
        // v1 has no property fetch at all; a bound gate parks due now and the due pickup evaluates it.
        // An expired timed gate acts without its script, so the instance completes.
        val id = engine.createInstance(
            gateSpec(
                "wf-bound-expired",
                """{"mode":"condition_or_timer","delay_seconds":3,"cycle_seconds":60,"source":"return false;","action_property_bindings":[{"parameter_id":"f","environment_oid":"env-x","property":"P.V"}]}""",
            ),
            emptyMap(),
        )
        for (i in 0 until 50) { if (state(id, "g") == StepState.WAITING_GATE) break; engine.runOnce() }
        val parked = row(id, "g")!!
        assertEquals(StepState.WAITING_GATE, parked.state)
        assertEquals(T0, parked.wakeAt, "a bound gate parks due now")
        store.transaction { upsertStep(parked.copy(startedAt = at(-10), wakeAt = T0)) }
        pump()
        assertEquals("completed", status(id))
    }

    @Test
    fun loopReEntryByGotoReAnchorsTheTimerToTheNewStartedAtAndWaitsTheFullDelayAgain() {
        val id = start(spec(
            "wf-timer-loop",
            listOf(
                step("s", "START"),
                step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":60}"""),
                step("t", "ACTION PROXY", """"action_proxy_config":{"action_oid":"act-1","environment_oid":"env-1"},"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                step("e", "END"),
                step("c1", "CATCH", """"catch_id":"C1""""),
                step("r1", "RETURN", """"return_config":{"command":"GOTO","goto_step_oid":"g"}"""),
            ),
            listOf(conn("s", "g"), conn("g", "t"), conn("t", "e"), conn("c1", "r1")),
            """"environment_specifications":[{"local_id":"env","oid":"env-1","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[{"action_oid":"act-1","action_name":"DoThing","action_library":"lib-1"}]}]""",
        ))
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
        advance(60); pump()
        assertEquals(StepState.WAITING_ACTION, state(id, "t"), "pass 1: the timer opened")

        advance(30) // re-enter 30 s later
        val reentry = clock.nowMs()
        engine.submit(id, "t", UserAction("fail", failureMode = "ERROR", error = "boom"), 0)
        pump()
        val again = row(id, "g")!!
        assertEquals(StepState.WAITING_GATE, again.state, "not opening immediately")
        assertEquals(reentry, again.startedAt)
        assertEquals(reentry + 60_000, again.wakeAt)

        advance(59); pump()
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
        advance(1); pump()
        assertEquals(StepState.COMPLETED, state(id, "g"))
    }

    @Test
    fun pausePastTheDeadlineResumeOpensTheTimerGate() {
        val id = start(gateSpec("wf-pause-past-resume", """{"mode":"timer","delay_seconds":10}"""))
        assertEquals(com.trajectorypro.solo.engine.core.SubmitOutcome.Accepted, engine.pause(id))
        pump()
        assertEquals("paused", status(id))
        advance(20); pump()
        assertEquals("paused", status(id)) // gates never evaluate while paused
        var woke = 0
        engine.onWake = { woke++ }
        assertEquals(com.trajectorypro.solo.engine.core.SubmitOutcome.Accepted, engine.resume(id))
        pump()
        assertEquals("completed", status(id))
        assertTrue(woke > 0, "resume stored a wake_at: onWake fired")
    }

    @Test
    fun pauseShortOfTheDeadlineResumeReArmsTheTimerToItsDeadlineWallClock() {
        val id = start(gateSpec("wf-pause-short", """{"mode":"timer","delay_seconds":100}"""))
        engine.pause(id)
        pump()
        advance(10)
        engine.resume(id)
        pump()
        val r = row(id, "g")!!
        assertEquals(StepState.WAITING_GATE, r.state)
        assertEquals(at(100), r.wakeAt)
        assertEquals(at(100), engine.nextWakeAt())
        advance(90); pump()
        assertEquals("completed", status(id))
    }
}
