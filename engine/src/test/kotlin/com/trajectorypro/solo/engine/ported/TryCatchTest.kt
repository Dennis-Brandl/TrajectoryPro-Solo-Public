package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.testkit.ConformanceSuite
import com.trajectorypro.solo.engine.core.StepState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/try-catch.test.ts. Its fixture loop over the 12 `exec-try-catch-*`
 * fixtures is ExecutionConformanceTest (same status + final-property assertions); the hand-rolled
 * cases follow. ACTION PROXY steps park WAITING_ACTION without dispatch (v1's gateway), exactly
 * like the reference's non-dispatching invoker, and are failed by a submitted `fail`.
 */
internal class TryCatchTest : EngineTestBase() {
    private val envSpecs = """"environment_specifications":[{"local_id":"env","oid":"env-1","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[{"action_oid":"act-1","action_name":"DoThing","action_library":"lib-1"}]}]"""
    private val action = """"action_proxy_config":{"action_oid":"act-1","environment_oid":"env-1"}"""
    private val tryC1 = """"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""

    @Test
    fun tryErrorTriggerIdledWithAfterActionAndCatchWritesMessageReasonStepStepId() {
        val f = ConformanceSuite.load("execution").first { it.testId == "exec-try-catch-007" }
        val id = run(f.workflow)
        val ua = f.userActions[0]
        submit(id, ua.stepOid, ua.action, 3, ua.failureMode, ua.error)

        val trace = allTrace(id)
        assertTrue(Triple("s2", "IDLE", 3) in trace, "idled WITH the after_action index: $trace")
        assertFalse(trace.any { it.first == "s2" && it.second == "ERRORED" }, "failure swallowed, never traced ERRORED")
        assertEquals("aborted", status(id))
        val p = props(id)
        assertEquals("ERROR", p["FailureContext.Mode"])
        assertEquals("thermocouple failure", p["FailureContext.Message"])
        assertEquals("Action", p["FailureContext.Step"])
        assertEquals("s2", p["FailureContext.StepID"])
    }

    @Test
    fun catchReentryASecondFailureOnAStillActiveCatchAbortsTheWorkflow() {
        val spec = wf(
            "wf-reentry",
            listOf(
                step("s1", "START"), step("p1", "PARALLEL"),
                step("triggerA", "ACTION PROXY", "$action,$tryC1"), step("triggerB", "ACTION PROXY", "$action,$tryC1"),
                step("wa", "WAIT ALL"), step("e1", "END"),
                step("c1", "CATCH", """"catch_id":"C1""""), step("ack", "USER_INTERACTION"),
                step("r1", "RETURN", """"return_config":{"command":"ABANDON"}"""),
            ),
            listOf(conn("s1", "p1"), conn("p1", "triggerA"), conn("p1", "triggerB"), conn("triggerA", "wa"), conn("triggerB", "wa"),
                conn("wa", "e1"), conn("c1", "ack"), conn("ack", "r1")),
            envSpecs,
        )
        val id = run(spec)
        fail(id, "triggerA", "ERROR", "first failure", 0)

        assertEquals(StepState.WAITING_USER, state(id, "ack"))
        assertEquals(StepState.WAITING_ACTION, state(id, "triggerB"))
        assertEquals("running", status(id))

        fail(id, "triggerB", "ERROR", "second failure", 1)
        assertTrue(Triple("triggerB", "ERRORED", 1) in allTrace(id))
        assertEquals(StepState.ERRORED, state(id, "triggerB"))
        assertEquals("CATCH_REENTRY on C1", row(id, "triggerB")!!.error)
        assertEquals("aborted", status(id))
    }

    private fun branchSpec(command: String) = wf(
        "wf-return-${command.lowercase()}",
        listOf(
            step("s1", "START"), step("p1", "PARALLEL"),
            step("trigger", "ACTION PROXY", "$action,$tryC1"), step("sibling", "USER_INTERACTION"),
            step("wa", "WAIT ALL"), step("e1", "END"),
            step("c1", "CATCH", """"catch_id":"C1""""), step("r1", "RETURN", """"return_config":{"command":"$command"}"""),
        ),
        listOf(conn("s1", "p1"), conn("p1", "trigger"), conn("p1", "sibling"), conn("trigger", "wa"), conn("sibling", "wa"),
            conn("wa", "e1"), conn("c1", "r1")),
        envSpecs,
    )

    @Test
    fun returnCompleteForceCompletesTheTriggerWithoutClearingTheSiblingBranch() {
        val id = run(branchSpec("COMPLETE"))
        fail(id, "trigger", "ERROR", "boom", 0)
        assertEquals(StepState.WAITING_USER, state(id, "sibling"))
        assertEquals("running", status(id))
        submit(id, "sibling", idx = 1)
        assertEquals("completed", status(id))
    }

    @Test
    fun returnAbandonIdlesTheActiveSiblingBranchAndAbortsTheInstance() {
        val id = run(branchSpec("ABANDON"))
        fail(id, "trigger", "ERROR", "boom", 0)
        assertNull(row(id, "sibling"), "idled = row deleted")
        assertTrue(Triple("sibling", "IDLE", null) in allTrace(id))
        assertEquals("aborted", status(id))
    }
}
