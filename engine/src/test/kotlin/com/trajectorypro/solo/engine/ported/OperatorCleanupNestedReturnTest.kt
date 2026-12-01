package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.activateAndCascade
import com.trajectorypro.solo.engine.core.processReadyStep
import com.trajectorypro.solo.engine.core.settleTerminal
import com.trajectorypro.solo.engine.store.StepRow
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/operator-cleanup-nested-return.test.ts (spec 2026-11-06 final review):
 * a RETURN in a CATCH network nested inside the cleanup never brings the halted main flow back;
 * settles that bypass endOperatorCleanup still say why the cleanup ended.
 *
 * The last two cases ("engine error during the cleanup", "malformed RETURN in the cleanup") are
 * ported without their live cleanup action (v2: no action server), so the pendingAborts / ABORT +
 * DELETE assertions are dropped; the parallel branch is a second user step instead. The status,
 * final state and "cleanup ended: <reason>" assertions are kept.
 */
internal class OperatorCleanupNestedReturnTest : ControlTestBase() {

    private val mode = mapOf("stop" to "OPERATOR_STOP", "abort" to "OPERATOR_ABORT")
    private val label = mapOf("stop" to "Operator Stop", "abort" to "Operator Abort")
    private val final = mapOf("stop" to "stopped", "abort" to "aborted")
    private val mainOids = setOf("start", "ui", "end")
    private val main = listOf(step("start", "START"), step("ui", "USER_INTERACTION"), step("end", "END")) to chain("start", "ui", "end")

    /** CATCH -> bad (throws; its own TRY ERROR -> c2) -> [ack ->] RETURN ABANDON; c2 -> RETURN <nested>. */
    private fun nestedSpec(oid: String, kind: String, nested: String, ack: Boolean = false, badSource: String = THROW): JsonElement {
        val steps = listOfNotNull(
            step("c", "CATCH", """"catch_id":"cleanup""""),
            step("bad", "SCRIPT", """$badSource,"try_specifications":[{"mode":"ERROR","catch_id":"c2"}]"""),
            if (ack) step("ack", "USER_INTERACTION") else null,
            step("ret", "RETURN", ret("ABANDON")),
            step("c2", "CATCH", """"catch_id":"c2""""),
            step("ret2", "RETURN", """"return_config":$nested"""),
        )
        val chainOids = listOfNotNull("c", "bad", if (ack) "ack" else null, "ret")
        return spec(oid, main.first + steps, main.second + chain(*chainOids.toTypedArray()) + conn("c2", "ret2"),
            """$ENV_SPECS,"try_specifications":[{"mode":"${mode[kind]}","catch_id":"cleanup"}]""")
    }

    private fun mainFlowAfterCleanupStart(id: String, kind: String): List<Triple<String?, String, String?>> {
        val t = trace(id)
        val at = t.indexOfFirst { it.second == "OPERATOR" && it.third?.startsWith("${label[kind]} cleanup started") == true }
        assertTrue(at >= 0)
        return t.drop(at).filter { it.first != null && it.first in mainOids }
    }

    private fun runAndHalt(spec: JsonElement, kind: String, patch: (String.() -> Unit)? = null): String {
        val id = start(spec)
        assertEquals("running", status(id))
        patch?.invoke(id)
        accepted(if (kind == "stop") engine.stop(id, actor = JANE) else engine.abort(id, actor = JANE))
        pump()
        return id
    }

    @Test
    fun nestedReturnRestartEndsTheCleanupMainFlowNeverReActivated() {
        for (kind in listOf("stop", "abort")) {
            val id = runAndHalt(nestedSpec("wf-n-restart-$kind", kind, """{"command":"RESTART","restart_mode":"KEEP"}"""), kind)
            assertEquals(final[kind], status(id), kind)
            assertEquals(final[kind], inst(id).finalState)
            assertEquals(emptyList<Any>(), mainFlowAfterCleanupStart(id, kind))
            assertEquals(1, trace(id).count { it.first == "start" && it.second == "COMPLETED" })
            assertTrue("${label[kind]} cleanup ended: RETURN reached" in operatorTrace(id))
        }
    }

    @Test
    fun nestedReturnGotoToAMainFlowStepEndsTheCleanup() {
        for (kind in listOf("stop", "abort")) {
            val id = runAndHalt(nestedSpec("wf-n-goto-main-$kind", kind, """{"command":"GOTO","goto_step_oid":"ui"}"""), kind)
            assertEquals(final[kind], status(id), kind)
            assertEquals(emptyList<Any>(), mainFlowAfterCleanupStart(id, kind))
            assertTrue("${label[kind]} cleanup ended: RETURN reached" in operatorTrace(id))
        }
    }

    @Test
    fun nestedReturnGotoToAStepInsideTheCleanupNetworkIsFollowed() {
        for (kind in listOf("stop", "abort")) {
            val spec = nestedSpec("wf-n-goto-in-$kind", kind, """{"command":"GOTO","goto_step_oid":"ui"}""", ack = true)
            // A shape the validator rejects at start (a GOTO into a catch network): patched onto the running copy.
            val id = runAndHalt(spec, kind) { patchStep(this, "ret2", "return_config", """{"command":"GOTO","goto_step_oid":"ack"}""") }
            assertEquals(if (kind == "stop") "stopping_cleanup" else "aborting_cleanup", status(id), kind)
            assertEquals(StepState.WAITING_USER, state(id, "ack"))
            submit(id, "ack")
            pump()
            assertEquals(final[kind], status(id))
            assertTrue(Triple("ack", "COMPLETED", null) in trace(id))
            assertEquals(emptyList<Any>(), mainFlowAfterCleanupStart(id, kind))
            assertTrue("${label[kind]} cleanup ended: RETURN reached" in operatorTrace(id))
        }
    }

    @Test
    fun nestedReturnRetryReRunsTheCleanupStep() {
        for (kind in listOf("stop", "abort")) {
            val id = runAndHalt(nestedSpec("wf-n-retry-$kind", kind, """{"command":"RETRY"}"""), kind)
            assertEquals(final[kind], status(id), kind)
            val t = trace(id)
            val retried = t.indexOfFirst { it.first == "ret2" && it.second == "COMPLETED" }
            assertTrue(t.indexOfFirst { it.first == "bad" && it.second == "IDLE" } < retried)
            assertTrue(Triple("bad", "ERRORED", "CATCH_REENTRY on c2") in t.drop(retried))
            assertEquals(emptyList<Any>(), mainFlowAfterCleanupStart(id, kind))
        }
    }

    @Test
    fun nestedReturnAbandonEndsTheCleanupWithTheFinalStatus() {
        for (kind in listOf("stop", "abort")) {
            val id = runAndHalt(nestedSpec("wf-n-abandon-$kind", kind, """{"command":"ABANDON"}"""), kind)
            assertEquals(final[kind], status(id), kind)
            assertEquals(final[kind], inst(id).finalState)
            assertTrue("${label[kind]} cleanup ended: RETURN reached" in operatorTrace(id))
        }
    }

    @Test
    fun abortAnUnhookedSettleFromRunningDuringTheCleanupStillSettlesAborted() {
        val spec = nestedSpec("wf-n-unhooked", "abort", """{"command":"ABANDON"}""", ack = true, badSource = SAFE_SRC)
        val id = runAndHalt(spec, "abort")
        assertEquals("aborting_cleanup", status(id))
        inContext(id) { settleTerminal(this, "aborted", "aborted") } // default from 'running'
        assertEquals("aborted", status(id))
        assertEquals("aborted", inst(id).finalState)
        assertTrue(operatorTrace(id).any { it?.startsWith("Operator Abort cleanup ended:") == true })
    }

    private fun parkedCleanupSpec(oid: String) = nestedSpec(oid, "stop", """{"command":"ABANDON"}""", ack = true, badSource = SAFE_SRC)

    @Test
    fun anActivationOfAMainFlowStepDuringTheCleanupIsRefusedAndEndsTheCleanup() {
        val id = runAndHalt(parkedCleanupSpec("wf-guard-activate"), "stop")
        assertEquals("stopping_cleanup", status(id))
        val (settled, lines) = captureLog(CLEANUP_LOGGER) { inContext(id) { activateAndCascade(this, "ui", "ui") } }
        assertTrue(settled)
        assertTrue(lines.any { it.contains("step 'ui' is outside the Operator cleanup") })
        assertEquals("stopped", status(id))
        assertEquals(emptyList<Any>(), mainFlowAfterCleanupStart(id, "stop"))
        assertTrue("Operator Stop cleanup ended: step failed: step 'ui' is outside the cleanup network" in operatorTrace(id))
    }

    @Test
    fun aStrayReadyMainFlowRowDuringTheCleanupIsRefusedByTheReadyStepPump() {
        val id = runAndHalt(parkedCleanupSpec("wf-guard-ready"), "stop")
        assertEquals("stopping_cleanup", status(id))
        store.transaction {
            steps(id).firstOrNull { it.stepOid == "ui" }?.let { deleteStep(it.id) }
            upsertStep(StepRow(
                id = UUID.randomUUID().toString(), instanceId = id, stepOid = "ui", contextPath = "wf-guard-ready", state = StepState.READY,
                startedAt = null, wakeAt = null, stepParams = JsonObject(emptyMap()), nodeOid = "wf-guard-ready", stepType = "USER_INTERACTION",
                createdAt = clock.nowMs, updatedAt = clock.nowMs,
            ))
        }
        captureLog(CLEANUP_LOGGER) { inContext(id) { processReadyStep(this) } }
        assertEquals("stopped", status(id))
        assertEquals(StepState.CANCELLED, state(id, "ui")) // never activated; the cleanup's end cancels it
        assertEquals(emptyList<Any>(), mainFlowAfterCleanupStart(id, "stop"))
    }

    /** CATCH -> par (forks) -> {side (user), ack (user) -> ret}. */
    private fun forkSpec(oid: String): JsonElement {
        val cleanup = listOf(
            step("c", "CATCH", """"catch_id":"cleanup""""), step("par", "SCRIPT", SAFE_SRC),
            step("side", "USER_INTERACTION"), step("ack", "USER_INTERACTION"), step("ret", "RETURN", ret("ABANDON")),
        )
        return spec(oid, main.first + cleanup,
            main.second + listOf(conn("c", "par"), conn("par", "side"), conn("par", "ack"), conn("ack", "ret")),
            """$ENV_SPECS,"try_specifications":[{"mode":"OPERATOR_STOP","catch_id":"cleanup"}]""")
    }

    @Test
    fun engineErrorDuringTheCleanupStoppedWithAnEngineErrorTrace() {
        val id = runAndHalt(forkSpec("wf-engine-err"), "stop")
        assertEquals("stopping_cleanup", status(id))
        engine.settleFailedInstance(id, RuntimeException("kaboom"))
        assertEquals("stopped", status(id))
        assertEquals("stopped", inst(id).finalState)
        assertTrue("Operator Stop cleanup ended: engine error: kaboom" in operatorTrace(id))
    }

    @Test
    fun malformedReturnInTheCleanupStoppedWithAStepFailedReason() {
        val id = runAndHalt(forkSpec("wf-bad-return"), "stop") { patchStep(this, "ret", "return_config", """{"command":"BOGUS"}""") }
        assertEquals("stopping_cleanup", status(id))
        submit(id, "ack")
        assertEquals("stopped", status(id))
        assertTrue("Operator Stop cleanup ended: step failed: RETURN has unknown command 'BOGUS'" in operatorTrace(id))
    }
}
