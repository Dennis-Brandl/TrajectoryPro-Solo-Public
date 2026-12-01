package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/force-complete.test.ts (spec 2026-10-13 §5.1). The reference's
 * `source: 'pilot'` is `fromPilot = true`; the summary it returns is asserted through the trace.
 *
 * Not ported: "internal route: token-gated; actor required; status mapping" and "Pilot continue
 * route" (HTTP routes); "force an ARMED gate while its action runs" (v2 — needs a running action).
 */
internal class ForceCompleteTest : ControlTestBase() {

    private fun gateSpec(oid: String, gateConfig: String): JsonElement =
        spec(oid, listOf(step("s", "START"), step("g", "GATE", """"gate_config":$gateConfig"""), step("e", "END")), chain("s", "g", "e"), """"schemaVersion":"5.0"""")

    private val timer = """{"mode":"timer","delay_seconds":600}"""
    private val condition = """{"cycle_seconds":5,"source":"return false;"}"""
    private fun gateRow(id: String, oid: String = "g") = row(id, oid)!!
    private fun gTrace(id: String) = trace(id).filter { it.first == "g" }.map { it.second to it.third }

    @Test
    fun commanderForcesATimerGateItCompletesTheWorkflowContinuesAndTheTraceNamesWhoAndWhy() {
        val id = start(gateSpec("wf-fc-1", timer))
        accepted(engine.forceComplete(id, gateRow(id).id, reason = " line clear ", actor = "U"))
        assertEquals("completed", status(id))
        assertEquals(listOf("EXECUTING" to null, "OPERATOR" to "Forced complete: line clear [by U]", "COMPLETED" to null), gTrace(id))
        val run = store.transaction { stepRuns(id) }.single { it.stepOid == "g" }
        assertEquals("user", run.performedByKind)
        assertEquals("U", run.performedByLoginName)
    }

    @Test
    fun commanderMayForceAPlainConditionGatePilotMayNot() {
        val id = start(gateSpec("wf-fc-2a", condition))
        assertEquals("NOT_FORCEABLE", rejected(engine.forceComplete(id, gateRow(id).id, actor = "U", fromPilot = true)))
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
        accepted(engine.forceComplete(id, gateRow(id).id, reason = "override", actor = "U"))
        assertEquals("completed", status(id))
    }

    @Test
    fun pausedIsInstancePausedCheckedBeforeTheStepIsEvenLookedUp() {
        val id = start(gateSpec("wf-fc-3", timer))
        val g = gateRow(id)
        accepted(engine.pause(id))
        pump()
        assertEquals("INSTANCE_PAUSED", rejected(engine.forceComplete(id, g.id, actor = "U", fromPilot = true)))
        assertEquals("INSTANCE_PAUSED", rejected(engine.forceComplete(id, "00000000-0000-4000-8000-000000000009", actor = "U")))
    }

    @Test
    fun forceAfterTheTimerAlreadyOpenedTheGateIsRuntimeInvalidState() {
        val id = start(gateSpec("wf-fc-4", """{"mode":"timer","delay_seconds":5}"""))
        val g = gateRow(id)
        advance(5)
        engine.runDue() // the timer wins
        assertEquals("completed", status(id))
        assertEquals("RUNTIME_INVALID_STATE", rejected(engine.forceComplete(id, g.id, actor = "U", fromPilot = true)))
    }

    @Test
    fun aStepThatLeftWaitingGateOnAStillRunningInstanceIsAlreadyCompletedUnknownStepIsStepNotFound() {
        val s = spec("wf-fc-5", listOf(step("s", "START"), step("g", "GATE", """"gate_config":$timer"""), step("g2", "GATE", """"gate_config":$timer"""), step("e", "END")),
            chain("s", "g", "g2", "e"), """"schemaVersion":"5.0"""")
        val id = start(s)
        val g = gateRow(id)
        accepted(engine.forceComplete(id, g.id, actor = "U", fromPilot = true))
        assertEquals("running", status(id))
        assertEquals("ALREADY_COMPLETED", rejected(engine.forceComplete(id, g.id, actor = "U", fromPilot = true)))
        assertEquals("STEP_NOT_FOUND", rejected(engine.forceComplete(id, "00000000-0000-4000-8000-000000000009", actor = "U", fromPilot = true)))
    }

    private fun repeatSpec(oid: String, source: String): JsonElement = spec(oid, listOf(
        step("s", "START"),
        step("g", "SCRIPT", """"script_config":{"source":"$source","repeat":{"cycle_seconds":600}},"output_parameter_specifications":[{"id":"runs","target":"Result.Runs"}]"""),
        step("e", "END"),
    ), chain("s", "g", "e"), """"schemaVersion":"5.0","value_property_specifications":[{"name":"Result","entries":[{"name":"Runs","value":"none"}]}]""")

    @Test
    fun commanderAndPilotMayForceAWaitingRepeatingScriptItCompletesWithItsPendingOutputs() {
        val src = "state.n = (state.n || 0) + 1; output.runs = state.n; return false;"
        val a = start(repeatSpec("wf-fc-rs-1", src))
        val b = start(repeatSpec("wf-fc-rs-2", src))
        assertEquals(StepState.WAITING_SCRIPT, state(a, "g"))
        accepted(engine.forceComplete(a, gateRow(a).id, reason = "enough", actor = "U"))
        accepted(engine.forceComplete(b, gateRow(b).id, actor = "U", fromPilot = true))
        for (id in listOf(a, b)) {
            assertEquals("completed", status(id))
            assertEquals("1", prop(id, "Result.Runs"))
            assertNull((engineState(id)["scriptRuns"] as JsonObject)["g"])
        }
        assertEquals(listOf("EXECUTING" to null, "OPERATOR" to "Forced complete: enough [by U]", "COMPLETED" to null), gTrace(a))
    }

    @Test
    fun forceWithNoPendingOutputsCompletesAndLeavesTheOutputTargetUntouched() {
        val id = start(repeatSpec("wf-fc-rs-3", "state.seen = true; return false;"))
        accepted(engine.forceComplete(id, gateRow(id).id, reason = "skip", actor = "U"))
        assertEquals("completed", status(id))
        assertTrue(prop(id, "Result.Runs") in setOf("none", null))
    }
}
