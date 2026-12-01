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
 * Port of MissionEngine/test/operator-abort-cleanup.test.ts (spec 2026-11-06 §5.2).
 *
 * v1 has no action server: an ACTION PROXY parks WAITING_ACTION but is never invoked, so the
 * confirmed abort halt never waits for an ABORT confirmation. Not ported (v2, need a dispatched
 * action and its ABORT / DELETE / terminal): "no row: Abort is today's single pass" (the ABORT +
 * DELETE after commit), "with row: waits for ABORT confirmation", "confirm timeout starts cleanup",
 * "Abort now during the abort halt skips the cleanup (C13)" (the halt only lasts while an action
 * confirms), "confirmed abort sends its commands only after commit", "a status check confirms the
 * abort when no event stream is open". In their place: the v1 shape of the same two rules (no row
 * = today's single pass; with a row the halt drains at once and the cleanup runs).
 */
internal class OperatorAbortCleanupTest : ControlTestBase() {

    private val abortRow = """{"mode":"OPERATOR_ABORT","catch_id":"cleanup"}"""
    private val stopRow = """{"mode":"OPERATOR_STOP","catch_id":"scleanup"}"""

    private val actionMain = listOf(step("start", "START"),
        step("act", "ACTION PROXY", """"action_proxy_config":{"action_oid":"act-1","environment_oid":"env-1"}"""), step("end", "END")) to
        chain("start", "act", "end")
    private val userMain = listOf(step("start", "START"), step("ui", "USER_INTERACTION"), step("end", "END")) to chain("start", "ui", "end")

    private val outputs = """"output_parameter_specifications":[{"id":"Reason","target":"Op.r"},{"id":"Message","target":"Op.m"},{"id":"Step","target":"Op.s"},{"id":"StepID","target":"Op.i"}]"""

    /** CATCH(catchId) -> body... -> RETURN ABANDON. */
    private fun net(prefix: String, catchId: String, body: List<String>, bodyOids: List<String>, catchExtra: String = ""): Pair<List<String>, List<String>> {
        val c = step("${prefix}c", "CATCH", """"catch_id":"$catchId"${if (catchExtra.isEmpty()) "" else ",$catchExtra"}""")
        val r = step("${prefix}ret", "RETURN", ret("ABANDON"))
        return (listOf(c) + body + r) to chain("${prefix}c", *bodyOids.toTypedArray(), "${prefix}ret")
    }

    private fun safeNet() = net("", "cleanup", listOf(step("safe", "SCRIPT", SAFE_SRC)), listOf("safe"), outputs)

    private fun buildSpec(oid: String, tries: List<String>? = null, main: Pair<List<String>, List<String>> = actionMain,
                          nets: List<Pair<List<String>, List<String>>> = listOf(safeNet())): JsonElement {
        val extra = listOfNotNull(
            ENV_SPECS,
            """"value_property_specifications":[{"name":"Op","entries":[{"name":"r","value":"x"},{"name":"m","value":"x"},{"name":"s","value":"x"},{"name":"i","value":"x"}]}]""",
            tries?.let { """"try_specifications":[${it.joinToString(",")}]""" },
        ).joinToString(",")
        return spec(oid, main.first + nets.flatMap { it.first }, main.second + nets.flatMap { it.second }, extra)
    }

    private fun started(label: String) = "Operator $label cleanup started [by $JANE]"

    @Test
    fun v1NoRowAbortIsTodaysSinglePass() {
        val results = ArrayList<List<Any?>>()
        for ((oid, tries) in listOf("wf-norow" to null, "wf-stoprow" to listOf(stopRow))) {
            val spec = buildSpec(oid, tries, nets = listOf(safeNet(), net("s", "scleanup", listOf(step("ssafe", "SCRIPT", SAFE_SRC)), listOf("ssafe"))))
            val id = start(spec)
            assertEquals(StepState.WAITING_ACTION, state(id, "act"))
            accepted(engine.abort(id, actor = JANE))
            pump()
            results.add(listOf(status(id), inst(id).finalState, trace(id), stepStates(id)))
        }
        assertEquals("aborted", results[0][0])
        assertEquals("aborted", results[0][1])
        assertEquals(listOf("act" to "ABORTED"), results[0][3])
        @Suppress("UNCHECKED_CAST") val t = results[0][2] as List<Triple<String?, String, String?>>
        assertFalse(t.any { it.second == "OPERATOR" })
        assertEquals(Triple("act", "ABORTED", null), t.last())
        assertEquals(results[0], results[1])
    }

    @Test
    fun v1WithRowTheHaltDrainsAtOnceThenTheCleanupRunsAndSettlesAborted() {
        val id = start(buildSpec("wf-confirm", listOf(abortRow)))
        accepted(engine.abort(id, actor = JANE))
        pump()

        assertEquals("aborted", status(id))
        assertEquals("aborted", inst(id).finalState)
        assertEquals(listOf("running", "aborting", "aborting_cleanup", "aborted"), statuses(id))
        assertEquals(StepState.ABORTED, state(id, "act"))
        assertNull(row(id, "end"))
        assertEquals(StepState.COMPLETED, state(id, "safe"))
        val t = trace(id)
        val actAborted = t.indexOfFirst { it.first == "act" && it.second == "ABORTED" }
        assertTrue(actAborted >= 0)
        assertTrue(actAborted < t.indexOfFirst { it.second == "OPERATOR" })
        assertEquals(1, t.count { it.first == "act" && it.second == "ABORTED" })
        assertEquals(listOf(started("Abort"), "Operator Abort cleanup ended: RETURN reached"), operatorTrace(id))
        assertEquals("OPERATOR_ABORT", prop(id, "Op.r"))
        assertEquals("Aborted by operator $JANE", prop(id, "Op.m"))
        assertEquals("", prop(id, "Op.s"))
        assertEquals("", prop(id, "Op.i"))
    }

    // ── C4: Abort during a Stop cleanup ──

    private val escalated = "Operator Stop cleanup ended: escalated to Operator Abort"

    private fun stopCleanupSpec(oid: String, tries: List<String>) = buildSpec(oid, tries, main = userMain, nets = listOf(
        net("s", "scleanup", listOf(step("sack", "USER_INTERACTION")), listOf("sack")),
        net("", "cleanup", listOf(step("safe", "SCRIPT", SAFE_SRC)), listOf("safe")),
    ))

    private fun runIntoStopCleanup(spec: JsonElement): String {
        val id = start(spec)
        accepted(engine.stop(id, actor = JANE))
        pump()
        assertEquals("stopping_cleanup", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "sack"))
        return id
    }

    @Test
    fun abortDuringStopCleanupWithAnOperatorAbortRowRunsTheAbortCleanup() {
        val id = runIntoStopCleanup(stopCleanupSpec("wf-esc-row", listOf(stopRow, abortRow)))
        accepted(engine.abort(id, actor = JANE))
        pump()

        assertEquals("aborted", status(id))
        assertEquals("aborted", inst(id).finalState)
        assertEquals(StepState.ABORTED, state(id, "sack"))
        assertEquals(StepState.COMPLETED, state(id, "safe"))
        assertEquals(listOf(started("Stop"), escalated, started("Abort"), "Operator Abort cleanup ended: RETURN reached"), operatorTrace(id))
        val t = trace(id)
        assertTrue(t.indexOfFirst { it.third == escalated } < t.indexOfFirst { it.first == "sack" && it.second == "ABORTED" })
    }

    @Test
    fun abortDuringStopCleanupWithoutAnOperatorAbortRowEndsAbortedAtOnce() {
        val id = runIntoStopCleanup(stopCleanupSpec("wf-esc-norow", listOf(stopRow)))
        accepted(engine.abort(id, actor = JANE))
        pump()

        assertEquals("aborted", status(id))
        assertEquals("aborted", inst(id).finalState)
        assertEquals(StepState.ABORTED, state(id, "sack"))
        assertNull(row(id, "safe"))
        assertEquals(listOf(started("Stop"), escalated), operatorTrace(id))
        val t = trace(id)
        assertTrue(t.indexOfFirst { it.third == escalated } < t.indexOfFirst { it.first == "sack" && it.second == "ABORTED" })
    }

    @Test
    fun abortNowDuringAbortCleanupEndsAborted() {
        val spec = buildSpec("wf-skip", listOf(abortRow), main = userMain,
            nets = listOf(net("", "cleanup", listOf(step("ack", "USER_INTERACTION")), listOf("ack"))))
        val id = start(spec)
        accepted(engine.abort(id, actor = JANE))
        pump()
        assertEquals("aborting_cleanup", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "ack"))

        accepted(engine.skipCleanup(id, "abort", actor = JANE))
        pump()

        assertEquals("aborted", status(id))
        assertEquals("aborted", inst(id).finalState)
        assertEquals(StepState.ABORTED, state(id, "ack"))
        assertNull(row(id, "ret"))
        assertEquals(listOf(started("Abort"), "Operator Abort cleanup ended: skipped by operator"), operatorTrace(id))
    }

    @Test
    fun queuedRuntimeAbortRunsNoCleanup() {
        val id = engine.createInstance(buildSpec("wf-queued", listOf(abortRow), main = userMain), emptyMap())
        accepted(engine.abort(id))
        pump()

        assertEquals("aborted", status(id))
        assertEquals("aborted", inst(id).finalState)
        assertEquals(emptyList<Any>(), stepStates(id))
        assertEquals(emptyList<Any>(), trace(id))
    }

    @Test
    fun uncaughtFailureInAbortCleanupEndsAborted() {
        val spec = buildSpec("wf-fail", listOf(abortRow), main = userMain,
            nets = listOf(net("", "cleanup", listOf(step("bad", "SCRIPT", THROW)), listOf("bad"))))
        val id = start(spec)
        accepted(engine.abort(id, actor = JANE))
        pump()

        assertEquals("aborted", status(id))
        assertEquals("aborted", inst(id).finalState)
        assertEquals(StepState.ABORTED, state(id, "ui"))
        assertEquals(StepState.ERRORED, state(id, "bad"))
        val ops = operatorTrace(id)
        assertEquals(started("Abort"), ops[0])
        assertTrue(ops.any { it?.startsWith("Operator Abort cleanup ended: step failed") == true })
    }

    @Test
    fun anAbortRefusedFromPendingAndSecondPlainStopIsNeverASkip() {
        // DAO rules (C.1.2): Abort is not legal from pending; Stop is not legal from stopping_cleanup (only skip / Abort).
        val pending = engine.createInstance(buildSpec("wf-pending", main = userMain), emptyMap(), start = false)
        assertEquals("RUNTIME_INVALID_STATE", rejected(engine.abort(pending)))
        assertEquals("cannot abort from pending", (engine.abort(pending) as com.trajectorypro.solo.engine.core.SubmitOutcome.Rejected).message)
        val id = runIntoStopCleanup(stopCleanupSpec("wf-second-stop", listOf(stopRow)))
        assertEquals("RUNTIME_INVALID_STATE", rejected(engine.stop(id)))
        assertEquals("stopping_cleanup", status(id))
        submit(id, "sack", UserAction("submit"))
        pump()
        assertEquals("stopped", status(id))
    }
}
