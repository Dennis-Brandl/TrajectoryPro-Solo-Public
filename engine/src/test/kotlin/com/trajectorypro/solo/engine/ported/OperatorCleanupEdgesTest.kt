package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.InMemoryResourceManager
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.settleTerminal
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/operator-cleanup-edges.test.ts (spec 2026-11-06 C4, C6, C13, U3, U6, §5.4).
 *
 * Not ported (v2 — need a dispatched action): "skip during cleanup: Stop now ends stopped and halts
 * the cleanup" (STOP to a live cleanup action), "second Stop during halting skips cleanup" (the halt
 * only lasts while a live action drains), "pending cleanup aborts survive a restart" and "a scan
 * before the ending transaction commits does not strand the abort" (finalizeOrphanedActions; v1 never
 * queues a cleanup abort).
 */
internal class OperatorCleanupEdgesTest : ControlTestBase() {

    private val rowStop = """{"mode":"OPERATOR_STOP","catch_id":"cleanup"}"""
    private val mainWait = listOf(step("start", "START"), step("wait", "SCRIPT", WAIT_FOREVER), step("end", "END")) to chain("start", "wait", "end")

    private fun buildSpec(oid: String, cleanup: Pair<List<String>, List<String>>, main: Pair<List<String>, List<String>> = mainWait,
                          tries: String = "[$rowStop]", extra: String = ""): JsonElement =
        spec(oid, main.first + cleanup.first, main.second + cleanup.second,
            listOfNotNull(ENV_SPECS, """"try_specifications":$tries""", extra.ifEmpty { null }).joinToString(","))

    /** CATCH -> <middle...> -> RETURN ABANDON, chained. */
    private fun chainNet(vararg middle: Pair<String, String>): Pair<MutableList<String>, MutableList<String>> {
        val steps = mutableListOf(step("c", "CATCH", """"catch_id":"cleanup"""")) + middle.map { it.second } + step("ret", "RETURN", ret("ABANDON"))
        val oids = listOf("c") + middle.map { it.first } + "ret"
        return steps.toMutableList() to chain(*oids.toTypedArray()).toMutableList()
    }

    private fun runAndStop(spec: JsonElement): String {
        val id = start(spec)
        assertEquals("running", status(id))
        accepted(engine.stop(id, actor = JANE))
        pump()
        return id
    }

    // ── C6 / U3 ──

    @Test
    fun uncaughtFailureInCleanupEndsStoppedNeverErrored() {
        val id = runAndStop(buildSpec("wf-fail", chainNet("bad" to step("bad", "SCRIPT", THROW))))
        assertEquals("stopped", status(id))
        assertEquals("stopped", inst(id).finalState)
        assertEquals(StepState.ERRORED, state(id, "bad"))
        assertTrue(operatorTrace(id).any { it?.startsWith("Operator Stop cleanup ended: step failed") == true })
    }

    @Test
    fun stepLevelTryInsideCleanupStillCatches() {
        val net = chainNet("bad" to step("bad", "SCRIPT", """$THROW,"try_specifications":[{"mode":"ERROR","catch_id":"c2"}]"""))
        net.first += listOf(step("c2", "CATCH", """"catch_id":"c2""""), step("mark2", "SCRIPT", """"script_config":{"source":"var y = 1;"}"""), step("ret2", "RETURN", ret("COMPLETE")))
        net.second += chain("c2", "mark2", "ret2")
        val id = runAndStop(buildSpec("wf-step-try", net))
        assertEquals("stopped", status(id))
        assertTrue(Triple("mark2", "COMPLETED", null) in trace(id))
        assertTrue("Operator Stop cleanup ended: RETURN reached" in operatorTrace(id))
        assertFalse(operatorTrace(id).any { it?.contains("step failed") == true })
    }

    @Test
    fun aNestedReturnAbandonInsideTheCleanupEndsStoppedNotAborted() {
        val net = chainNet("bad" to step("bad", "SCRIPT", """$THROW,"try_specifications":[{"mode":"ERROR","catch_id":"c2"}]"""))
        net.first += listOf(step("c2", "CATCH", """"catch_id":"c2""""), step("ret2", "RETURN", ret("ABANDON")))
        net.second += conn("c2", "ret2")
        val id = runAndStop(buildSpec("wf-redirect", net))
        assertEquals("stopped", status(id))
        assertEquals("stopped", inst(id).finalState)
        assertTrue("Operator Stop cleanup ended: RETURN reached" in operatorTrace(id))
    }

    @Test
    fun workflowLevelErrorRowDoesNotCatchACleanupFailure() {
        val net = chainNet("bad" to step("bad", "SCRIPT", THROW))
        net.first += listOf(step("ce", "CATCH", """"catch_id":"catchE""""), step("markE", "SCRIPT", """"script_config":{"source":"var y = 1;"}"""), step("retE", "RETURN", ret("ABANDON")))
        net.second += chain("ce", "markE", "retE")
        val id = runAndStop(buildSpec("wf-wf-try", net, tries = """[{"mode":"ERROR","catch_id":"catchE"},$rowStop]"""))
        assertEquals("stopped", status(id))
        assertNull(row(id, "markE"))
        assertFalse(trace(id).any { it.first == "ce" || it.first == "markE" })
        assertTrue(operatorTrace(id).any { it?.startsWith("Operator Stop cleanup ended: step failed") == true })
    }

    // ── C4 / C13: skip ──

    @Test
    fun skipWithAParkedWaitAllInTheCleanupNetworkStillSettlesStopped() {
        val cleanup = listOf(
            step("c", "CATCH", """"catch_id":"cleanup""""), step("par", "SCRIPT", SAFE_SRC),
            step("quick", "SCRIPT", """"script_config":{"source":"var y = 1;"}"""), step("ack", "USER_INTERACTION"),
            step("wa", "WAIT ALL"), step("ret", "RETURN", ret("ABANDON")),
        ) to listOf(conn("c", "par"), conn("par", "quick"), conn("par", "ack"), conn("quick", "wa"), conn("ack", "wa"), conn("wa", "ret"))
        val id = runAndStop(buildSpec("wf-skip-wa", cleanup))
        assertEquals("stopping_cleanup", status(id))
        val wa = row(id, "wa")!!
        assertEquals(StepState.EXECUTING, wa.state)
        assertNull(wa.actionInstanceId)

        accepted(engine.skipCleanup(id, "stop", actor = JANE))
        pump()

        assertEquals("stopped", status(id))
        assertTrue("Operator Stop cleanup ended: skipped by operator" in operatorTrace(id))
    }

    @Test
    fun aCleanupAlreadyRanButNoSkipWasAskedTheHaltDoesNotEndItAsSkipped() {
        val id = seedInstance(buildSpec("wf-noskip", chainNet("safe" to step("safe", "SCRIPT", SAFE_SRC))), "stopping",
            """{"operatorCleanup":{"kind":"stop","phase":"cleanup","catchOid":"c","haltStartedAt":"2026-01-01T00:00:00.000Z","cleanupStartedAt":"2026-01-01T00:00:00.000Z","inheritedHolds":[],"inheritedUse":{},"abortPending":[]}}""")
        val (_, lines) = captureLog(CLEANUP_LOGGER) { engine.runOnce() }
        assertEquals("stopping", status(id))
        assertEquals(emptyList<String?>(), operatorTrace(id))
        assertTrue(lines.any { it.contains("cleanup_skip") })
    }

    @Test
    fun erroredSettleFromStoppingDuringASkipOfARunningCleanupEndsStopped() {
        val id = runAndStop(buildSpec("wf-halt-redirect", chainNet("ack" to step("ack", "USER_INTERACTION"))))
        assertEquals("stopping_cleanup", status(id))
        accepted(engine.skipCleanup(id, "stop", actor = JANE))
        assertEquals("stopping", status(id))

        // A give-up (control pass) or recovery settle from the skip's re-halt, before it drains.
        inContext(id) { settleTerminal(this, "errored", "errored", from = "stopping") }

        assertEquals("stopped", status(id))
        assertEquals("stopped", inst(id).finalState)
        assertTrue("Operator Stop cleanup ended: step failed" in operatorTrace(id))
    }

    // ── U6: equipment stays held through cleanup ──

    private val holdMain = listOf(step("start", "START"),
        step("hold", "USER_INTERACTION", """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Valve"}]"""),
        step("end", "END")) to chain("start", "hold", "end")
    private val valveSpec = """"resource_property_specifications":[{"name":"Valve","resource_type":"binary exclusive use"}]"""

    private fun valveInUse(id: String, oid: String): Int =
        InMemoryResourceManager.fromJson(engineState(id)["resources"] as JsonObject).inUseOf("$oid:Valve")

    @Test
    fun cleanupReusesAHeldResource() {
        val net = chainNet(
            "use" to step("use", "SCRIPT", """$SAFE_SRC,"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Valve"},{"command_type":"Release","resource_name":"Valve"}]"""),
            "ack" to step("ack", "USER_INTERACTION"),
        )
        val id = runAndStop(buildSpec("wf-held", net, main = holdMain, extra = valveSpec))
        assertEquals("stopping_cleanup", status(id))
        assertEquals(StepState.COMPLETED, state(id, "use")) // activated at once, not WAITING
        assertEquals(StepState.WAITING_USER, state(id, "ack"))
        assertEquals(1, valveInUse(id, "wf-held")) // still the main flow's hold: the cleanup's Release was a no-op

        submit(id, "ack")
        pump()
        assertEquals("stopped", status(id))
    }

    @Test
    fun aRealReleaseInTheCleanupGivesTheInheritedHoldBackALaterAcquireGoesThroughTheManager() {
        val net = chainNet(
            "rel" to step("rel", "SCRIPT", """$SAFE_SRC,"resource_command_specifications":[{"command_type":"Release","resource_name":"Valve"}]"""),
            "use" to step("use", "SCRIPT", """$SAFE_SRC,"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Valve"}]"""),
            "ack" to step("ack", "USER_INTERACTION"),
        )
        val id = runAndStop(buildSpec("wf-held-released", net, main = holdMain, extra = valveSpec))
        assertEquals("stopping_cleanup", status(id))
        assertEquals(StepState.COMPLETED, state(id, "use"))
        assertEquals(StepState.WAITING_USER, state(id, "ack"))
        val oc = engineState(id)["operatorCleanup"] as JsonObject
        assertEquals(Json.parseToJsonElement("[]"), oc["inheritedHolds"])
        assertEquals(Json.parseToJsonElement("{}"), oc["inheritedUse"])
        assertEquals(1, valveInUse(id, "wf-held-released")) // released (0), then really acquired again (1)

        submit(id, "ack")
        pump()
        assertEquals("stopped", status(id))
    }

    // ── §5.4: restart mid-cleanup ──

    @Test
    fun restartMidCleanupContinuesWithoutReActivatingTheCatch() {
        val id = runAndStop(buildSpec("wf-restart", chainNet("ack" to step("ack", "USER_INTERACTION"))))
        assertEquals("stopping_cleanup", status(id))

        // A fresh engine on the same store: no in-memory state; every context is opened from the row.
        val fresh = MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC)
        fresh.pumpUntilQuiet()
        assertEquals("stopping_cleanup", status(id))
        accepted(fresh.submit(id, "ack", com.trajectorypro.solo.engine.core.UserAction("submit"), 0))
        fresh.pumpUntilQuiet()

        assertEquals("stopped", status(id))
        assertEquals(1, store.transaction { stepRuns(id) }.count { it.stepOid == "c" })
        assertEquals(1, trace(id).count { it.first == "c" && it.second == "COMPLETED" })
        assertEquals(1, operatorTrace(id).count { it?.contains("cleanup started") == true })
        assertTrue("Operator Stop cleanup ended: RETURN reached" in operatorTrace(id))
    }
}
