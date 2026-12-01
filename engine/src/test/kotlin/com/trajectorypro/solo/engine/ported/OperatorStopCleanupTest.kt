package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.UserAction
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/operator-stop-cleanup.test.ts (spec 2026-11-06 §5.1).
 *
 * Not ported: "RETURN with a parallel live action tears it down" (needs a dispatched action and
 * the ABORT/DELETE after commit — v2: no action server in v1). "child workflow's own OPERATOR_STOP
 * row is ignored" is ported with Task 13.
 */
internal class OperatorStopCleanupTest : ControlTestBase() {

    private val defaultMain = listOf(step("start", "START"), step("wait", "SCRIPT", WAIT_FOREVER), step("end", "END")) to
        chain("start", "wait", "end")
    private val defaultCleanup = listOf(
        step("c", "CATCH", """"catch_id":"cleanup""""), step("safe", "SCRIPT", SAFE_SRC), step("ret", "RETURN", ret("ABANDON")),
    ) to chain("c", "safe", "ret")

    /** START -> SCRIPT(wait, repeating) -> END, plus a cleanup network (default CATCH -> safe -> RETURN). */
    private fun buildSpec(
        oid: String, row: Boolean = true, tries: String? = null,
        main: Pair<List<String>, List<String>> = defaultMain, cleanup: Pair<List<String>, List<String>> = defaultCleanup,
        extra: String = "",
    ): JsonElement {
        val t = tries ?: if (row) """[{"mode":"OPERATOR_STOP","catch_id":"cleanup"}]""" else null
        val x = listOfNotNull(ENV_SPECS, t?.let { """"try_specifications":$it""" }, extra.ifEmpty { null }).joinToString(",")
        return spec(oid, main.first + cleanup.first, main.second + cleanup.second, x)
    }

    /** Run to the first park, Stop it as Jane Doe, pump. */
    private fun runAndStop(spec: JsonElement): String {
        val id = start(spec)
        assertEquals("running", status(id))
        accepted(engine.stop(id, actor = JANE))
        pump()
        return id
    }

    private val todayStopTrace = listOf(Triple("start", "COMPLETED", null), Triple("wait", "EXECUTING", null))
    private val startedBy = Triple(null, "OPERATOR", "Operator Stop cleanup started [by $JANE]")
    private fun ended(why: String) = Triple(null, "OPERATOR", "Operator Stop cleanup ended: $why")

    @Test
    fun noRowStopSettlesStoppedWithTodaysTrace() {
        val a = runAndStop(buildSpec("wf-norow", row = false))
        assertEquals("stopped", status(a))
        assertEquals("stopped", inst(a).finalState)
        val t = trace(a)
        assertFalse(t.any { it.second == "OPERATOR" })
        assertEquals(listOf("wait" to "CANCELLED"), stepStates(a))
        assertEquals(todayStopTrace, t)

        // An unrelated (bottom-up) workflow row only — still no Operator row: identical.
        val b = runAndStop(buildSpec("wf-norow-2", tries = """[{"mode":"ERROR","catch_id":"cleanup"}]"""))
        assertEquals("stopped", status(b))
        assertEquals(t, trace(b))
        assertEquals(stepStates(a), stepStates(b))
    }

    @Test
    fun withRowStopHaltsMainFlowRunsCleanupSettlesStopped() {
        val id = runAndStop(buildSpec("wf-row"))
        assertEquals("stopped", status(id))
        assertEquals("stopped", inst(id).finalState)
        assertEquals(listOf("running", "stopping", "stopping_cleanup", "stopped"), statuses(id))
        assertEquals(StepState.COMPLETED, state(id, "safe"))
        assertEquals(StepState.CANCELLED, state(id, "wait"))
        assertNull(row(id, "end"))
        val t = trace(id)
        assertTrue(startedBy in t)
        assertTrue(ended("RETURN reached") in t)
        // The halt itself is exactly today's (U2).
        assertEquals(todayStopTrace, t.subList(0, t.indexOfFirst { it.second == "OPERATOR" }))
        assertTrue(t.indexOfFirst { it.second == "OPERATOR" } < t.indexOfFirst { it.first == "c" })
        assertFalse(t.any { it.first == "end" })
    }

    @Test
    fun catchOutputsReasonMessageStepStepIdForAnOperatorStop() {
        val spec = buildSpec(
            "wf-outputs",
            extra = """"value_property_specifications":[{"name":"Op","entries":[{"name":"r","value":"x"},{"name":"m","value":"x"},{"name":"s","value":"x"},{"name":"i","value":"x"}]}]""",
            cleanup = listOf(
                step("c", "CATCH", """"catch_id":"cleanup","output_parameter_specifications":[{"id":"Reason","target":"Op.r"},{"id":"Message","target":"Op.m"},{"id":"Step","target":"Op.s"},{"id":"StepID","target":"Op.i"}]"""),
                step("ret", "RETURN", ret("ABANDON")),
            ) to chain("c", "ret"),
        )
        val id = runAndStop(spec)
        assertEquals("stopped", status(id))
        assertEquals("OPERATOR_STOP", prop(id, "Op.r"))
        assertEquals("Stopped by operator $JANE", prop(id, "Op.m"))
        assertEquals("", prop(id, "Op.s"))
        assertEquals("", prop(id, "Op.i"))
    }

    @Test
    fun anyReturnCommandEndsTheCleanupAsStopped() {
        for (command in listOf("COMPLETE", "RESTART", "GOTO", "RETRY")) {
            val extra = when (command) { "GOTO" -> """"goto_step_oid":"end""""; "RESTART" -> """"restart_mode":"KEEP""""; else -> "" }
            val spec = buildSpec("wf-ret-$command", cleanup = listOf(
                step("c", "CATCH", """"catch_id":"cleanup""""), step("safe", "SCRIPT", SAFE_SRC), step("ret", "RETURN", ret(command, extra)),
            ) to chain("c", "safe", "ret"))
            val id = runAndStop(spec)
            assertEquals("stopped", status(id), command)
            assertEquals("stopped", inst(id).finalState)
            assertEquals(StepState.CANCELLED, state(id, "wait"))
            assertNull(row(id, "end"))
            val t = trace(id)
            assertEquals(1, t.count { it.first == "start" })
            assertTrue(ended("RETURN reached") in t)
        }
    }

    @Test
    fun cleanupWithoutReturnOnABranchDrainedEndsStopped() {
        val spec = buildSpec("wf-drained", cleanup = listOf(
            step("c", "CATCH", """"catch_id":"cleanup""""),
            step("q", "YES_NO", """"yes_no_config":{"yes_value":"yes","no_value":"no"}"""),
            step("ret", "RETURN", ret("ABANDON")),
            step("done", "SCRIPT", SAFE_SRC),
        ) to listOf(conn("c", "q"), conn("q", "ret", "yes"), conn("q", "done", "no")))
        val id = runAndStop(spec)
        assertEquals("stopping_cleanup", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "q"))

        submit(id, "q", UserAction("button_press", buttonOutput = "no"))
        pump()

        assertEquals("stopped", status(id))
        assertEquals(StepState.COMPLETED, state(id, "done"))
        assertNull(row(id, "ret"))
        assertTrue(ended("cleanup finished") in trace(id))
    }

    @Test
    fun cleanupWithAPilotUserStep() {
        val spec = buildSpec("wf-pilot", cleanup = listOf(
            step("c", "CATCH", """"catch_id":"cleanup""""), step("ack", "USER_INTERACTION"), step("ret", "RETURN", ret("ABANDON")),
        ) to chain("c", "ack", "ret"))
        val id = runAndStop(spec)
        assertEquals("stopping_cleanup", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "ack"))

        submit(id, "ack")
        pump()

        assertEquals("stopped", status(id))
        assertEquals(StepState.COMPLETED, state(id, "ack"))
        assertEquals(StepState.COMPLETED, state(id, "ret"))
    }

    @Test
    fun stopFromPausedWithARowRunsCleanup() {
        val spec = buildSpec("wf-paused", main = listOf(step("start", "START"), step("ui", "USER_INTERACTION"), step("end", "END")) to
            chain("start", "ui", "end"))
        val id = start(spec)
        accepted(engine.pause(id))
        pump()
        assertEquals("paused", status(id))

        accepted(engine.stop(id, actor = JANE))
        pump()

        assertEquals("stopped", status(id))
        assertEquals(StepState.CANCELLED, state(id, "ui"))
        assertEquals(StepState.COMPLETED, state(id, "safe"))
        assertTrue(startedBy in trace(id))
    }

    private val waitAllMain = listOf(step("start", "START"), step("wa", "WAIT ALL"), step("end", "END")) to emptyList<String>()

    @Test
    fun parkedWaitAllWithARowHaltFinishesAndCleanupRuns() {
        val spec = buildSpec("wf-wa-row", main = waitAllMain)
        val id = seedInstance(spec, "stopping")
        insertStep(id, "wf-wa-row", "wa", "WAIT ALL", StepState.EXECUTING)

        assertTrue(engine.runOnce())
        pump()

        assertEquals(StepState.CANCELLED, state(id, "wa"))
        assertEquals(StepState.COMPLETED, state(id, "safe"))
        assertEquals("stopped", status(id))
        val t = trace(id)
        assertTrue(Triple(null, "OPERATOR", "Operator Stop cleanup started (by system)") in t)
        assertTrue(ended("RETURN reached") in t)
    }

    // DIVERGENCE (Solo v1): reference operator-stop-cleanup.test.ts:460 asserts the wedge (runOnce false,
    // still 'stopping', the join EXECUTING, no trace). Solo cancels the parked WAIT ALL without a row
    // too and the run settles 'stopped' (CONFORMANCE.md section 4, Controls).
    @Test
    fun parkedWaitAllWithoutARowUnchanged() {
        val spec = buildSpec("wf-wa-norow", main = waitAllMain, row = false)
        val id = seedInstance(spec, "stopping")
        insertStep(id, "wf-wa-norow", "wa", "WAIT ALL", StepState.EXECUTING)

        assertTrue(engine.runOnce())
        pump()
        assertEquals("stopped", status(id))
        assertEquals(StepState.CANCELLED, state(id, "wa"))
        assertEquals(emptyList<Any>(), operatorTrace(id), "no Operator Stop row: no cleanup network runs")
    }

    /** Final review item 2: START -> PARALLEL -> a, b -> WAIT ALL -> END; submit a; stop settles in one pump. */
    @Test
    fun stopOverAParkedWaitAllWithoutARowSettlesStoppedInOnePump() {
        val spec = spec(
            "wf-par-wa",
            listOf(step("s", "START"), step("p", "PARALLEL"), step("a", "USER_INTERACTION"), step("b", "USER_INTERACTION"), step("j", "WAIT ALL"), step("e", "END")),
            listOf(conn("s", "p"), conn("p", "a"), conn("p", "b"), conn("a", "j"), conn("b", "j"), conn("j", "e")),
        )
        val id = start(spec)
        submit(id, "a")
        pump()
        assertEquals(StepState.EXECUTING, state(id, "j"), "the join is parked waiting for b")

        accepted(engine.stop(id))
        pump()
        assertEquals("stopped", status(id))
        assertEquals(StepState.CANCELLED, state(id, "b"))
        assertEquals(StepState.CANCELLED, state(id, "j"))
    }

    @Test
    fun bottomUpAbortNeverFiresAnOperatorAbortRow() {
        val main = listOf(step("start", "START"), step("ui", "USER_INTERACTION"), step("end", "END")) to chain("start", "ui", "end")
        val results = ArrayList<Triple<String, Any, Any>>()
        for ((oid, tries) in listOf("wf-u5-row" to """[{"mode":"OPERATOR_ABORT","catch_id":"cleanup"}]""", "wf-u5-norow" to null)) {
            val spec = if (tries != null) buildSpec(oid, main = main, tries = tries) else buildSpec(oid, main = main, row = false)
            val id = start(spec)
            submit(id, "ui", UserAction("fail", failureMode = "ABORT", error = "boom"))
            pump()
            results.add(Triple(status(id), trace(id), stepStates(id)))
        }
        assertEquals("errored", results[0].first)
        assertEquals(results[1], results[0])
    }

    // ── U1 / C3: only the root's rows fire (Task 13) ──

    private fun stopChildSpec(oid: String, childRow: Boolean): JsonElement = spec(
        oid,
        listOf(step("p-start", "START"), stepL("ChildRef", "proxy", "WORKFLOW PROXY"), step("p-end", "END")),
        chain("p-start", "proxy", "p-end"),
        children(childSpec(
            "ChildRef", "$oid-child",
            listOf(
                step("c-start", "START"), step("c-wait", "SCRIPT", WAIT_FOREVER), step("c-end", "END"),
                step("cc", "CATCH", """"catch_id":"cleanup""""), step("c-safe", "SCRIPT", SAFE_SRC), step("c-ret", "RETURN", ret("ABANDON")),
            ),
            chain("c-start", "c-wait", "c-end") + chain("cc", "c-safe", "c-ret"),
            if (childRow) """"try_specifications":[{"mode":"OPERATOR_STOP","catch_id":"cleanup"}]""" else "",
        )),
    )

    @Test
    fun childWorkflowsOwnOperatorStopRowIsIgnored() {
        val a = runAndStop(stopChildSpec("wf-child-row", true))
        val b = runAndStop(stopChildSpec("wf-child-norow", false))
        assertEquals("stopped", status(a))
        assertEquals("stopped", status(b))
        assertNull(row(a, "c-safe"))
        assertEquals(trace(b), trace(a))
        assertEquals(stepStates(b), stepStates(a))
    }
}
