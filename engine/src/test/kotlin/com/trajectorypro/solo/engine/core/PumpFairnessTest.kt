package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import com.trajectorypro.solo.engine.store.StepRow
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Final review, item 1: a unit-of-work family (advance READY, control pass) must try the NEXT
 * candidate when the first one it locks does no work, or one idle instance stops the whole pump.
 */
internal class PumpFairnessTest : EngineTestBase() {
    private val envPrinter = """{"local_id":"env-lib","oid":"env-p","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Printer","resource_type":"binary exclusive use"}]}"""
    private fun cmd(type: String) = """{"command_type":"$type","resource_name":"Printer","resource_source_oid":"env-p"}"""

    private val shareSpec = wf(
        "wf-share",
        listOf(
            step("s1", "START"),
            step("hold", "USER_INTERACTION", """"resource_command_specifications":[${cmd("Acquire")},${cmd("Release")}]"""),
            step("e1", "END"),
        ),
        listOf(conn("s1", "hold"), conn("hold", "e1")),
        """"environment_specifications":[$envPrinter]""",
    )

    @Test
    fun threeRunEnvResourceHandoffWithAnAdvancingClockCompletesInOnePump() {
        importEnv(envPrinter)
        val a = run(shareSpec); advance(1)
        val b = run(shareSpec); advance(1)
        val c = run(shareSpec); advance(1)
        assertEquals(StepState.WAITING_USER, state(a, "hold"))
        assertEquals(StepState.READY, state(b, "hold"))
        assertEquals(StepState.READY, state(c, "hold"))
        engine.pumpUntilQuiet() // a host pump with nothing to do: the blocked runs only rotate (B's updated_at moves past C's)
        advance(1)

        assertTrue(engine.submit(a, "hold", UserAction("submit")) is SubmitOutcome.Accepted)
        advance(1)
        engine.pumpUntilQuiet() // ONE pump: B consumes the handed-off grant even though C sorts first
        assertEquals("completed", status(a))
        assertEquals(StepState.WAITING_USER, state(b, "hold"))
        assertEquals(StepState.READY, state(c, "hold"))
        assertEquals(listOf(b), holderRows("env-p:Printer").map { it.instanceId })
    }

    @Test
    fun aPauseCompletesInOnePumpWhileAnotherRunIsWedgedInStoppingWithNoWork() {
        val screen = wf("wf-ui", listOf(step("s1", "START"), step("ui", "USER_INTERACTION"), step("e1", "END")), listOf(conn("s1", "ui"), conn("ui", "e1")))
        // Y: stopping over a row with a live action (v1 has none of its own: seeded) — its pass never does work.
        val y = engine.createInstance(screen, emptyMap(), start = false)
        store.transaction {
            updateInstance(instance(y)!!.copy(status = "stopping", startedAt = clock.nowMs, queuedAt = clock.nowMs, updatedAt = clock.nowMs))
            upsertStep(StepRow(
                id = UUID.randomUUID().toString(), instanceId = y, stepOid = "ui", contextPath = "wf-ui", state = StepState.WAITING_ACTION,
                startedAt = clock.nowMs, wakeAt = null, stepParams = JsonObject(emptyMap()), nodeOid = "wf-ui", stepType = "ACTION PROXY",
                createdAt = clock.nowMs, updatedAt = clock.nowMs, actionInstanceId = "live-action",
            ))
        }
        advance(1)
        val x = run(screen)
        advance(1)
        assertEquals(SubmitOutcome.Accepted, engine.pause(x))
        assertEquals("pausing", status(x))

        engine.pumpUntilQuiet()
        assertEquals("paused", status(x))
        assertEquals("stopping", status(y))
    }
}
