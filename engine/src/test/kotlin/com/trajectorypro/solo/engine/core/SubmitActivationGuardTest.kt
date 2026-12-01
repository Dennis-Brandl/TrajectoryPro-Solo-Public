package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

/** Final review item 4: submit's optional activation token rejects a stale submit after a cycle re-entry. */
internal class SubmitActivationGuardTest : EngineTestBase() {
    private val loop = wf(
        "wf-loop",
        listOf(
            step("s1", "START"), step("m1", "MATH"),
            step("gate", "YES_NO", """"yes_no_config":{"yes_value":"true","no_value":"false"}"""), step("e1", "END"),
        ),
        listOf(
            conn("s1", "m1"), conn("m1", "gate"),
            """{"from_step_id":"gate","to_step_id":"e1","source_handle_id":"true"}""",
            """{"from_step_id":"gate","to_step_id":"m1","source_handle_id":"false"}""",
        ),
    )

    private fun press(button: String) = UserAction("button_press", buttonOutput = button)

    @Test
    fun aStaleTokenIsRejectedAndDoesNotCompleteTheNextIteration() {
        val id = run(loop)
        val first = engine.waitingSteps(id).single()
        advance(5)
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "gate", press("false"), expectedStepRowId = first.stepRowId, expectedStartedAt = first.startedAt))
        engine.pumpUntilQuiet()

        val second = engine.waitingSteps(id).single()
        assertEquals(first.stepRowId, second.stepRowId, "cycle re-entry reuses the row id")
        assertNotEquals(first.startedAt, second.startedAt, "with a new started_at")

        // The same answer delivered twice (a double tap / a stale screen): rejected, nothing written.
        val traceBefore = allTrace(id)
        val stale = engine.submit(id, "gate", press("true"), expectedStepRowId = first.stepRowId, expectedStartedAt = first.startedAt)
        assertEquals("STEP_NOT_WAITING", (stale as SubmitOutcome.Rejected).code)
        val wrongRow = engine.submit(id, "gate", press("true"), expectedStepRowId = "some-other-row")
        assertEquals("STEP_NOT_WAITING", (wrongRow as SubmitOutcome.Rejected).code)
        engine.pumpUntilQuiet()
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "gate"))
        assertEquals(traceBefore, allTrace(id))

        // The current token is accepted.
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "gate", press("true"), expectedStepRowId = second.stepRowId, expectedStartedAt = second.startedAt))
        engine.pumpUntilQuiet()
        assertEquals("completed", status(id))
    }

    @Test
    fun withoutATokenBehaviourIsUnchanged() {
        val id = run(loop)
        advance(5)
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "gate", press("false")))
        engine.pumpUntilQuiet()
        assertEquals(StepState.WAITING_USER, state(id, "gate"))
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "gate", press("true")))
        engine.pumpUntilQuiet()
        assertEquals("completed", status(id))
    }
}
