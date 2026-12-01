package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.EngineDeps
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.UnsupportedActionGateway
import com.trajectorypro.solo.engine.core.WorkflowContext
import com.trajectorypro.solo.engine.core.drainCascade
import com.trajectorypro.solo.engine.core.settleIfComplete
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StepRow
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of the arming / opt-in / no-client cases of MissionEngine/test/gate-armed.test.ts. v1 has no
 * ACTION PROXY execution, so every case that needs a real action (STOP sent, gate-initiated STOPPED
 * terminal, action failure teardown, RETRY re-arm, the sibling-branch GOTO sweep, server-unreachable
 * STOP retries) is v2. The pause/resume "Important 2" case is ported up to the point it needs the action's
 * terminal (Task 12; its completion through the open gate is v2). The hand-seeded "GOTO resets clear a
 * populated armedGates map surgically" case needs no action and is ported (Task 11).
 */
internal class GateArmedTest : DueWorkTestBase() {

    /** START -> ACTION PROXY -> GATE(cycle 2 s, reads Flag.Value) -> END. */
    private fun armedSpec(oid: String, controlPreviousAction: String? = "true", source: String = "return f === 'open';"): JsonElement {
        val cpa = controlPreviousAction?.let { ""","control_previous_action":$it""" } ?: ""
        return spec(
            oid,
            listOf(
                step("start", "START"),
                step("act", "ACTION PROXY", """"action_proxy_config":{"action_oid":"act-1","environment_oid":"env-1"}"""),
                step(
                    "gate", "GATE",
                    """"gate_config":{"cycle_seconds":2,"source":"$source"$cpa},""" +
                        """"input_parameter_specifications":[{"id":"f","default_value":"Flag.Value","value_type":"property"}]""",
                ),
                step("end", "END"),
            ),
            listOf(conn("start", "act"), conn("act", "gate"), conn("gate", "end")),
            """"environment_specifications":[{"local_id":"env","oid":"env-1","version":"1.0.0","last_modified_date":"2026-01-01",""" +
                """"included_actions":[{"action_oid":"act-1","action_name":"DoThing","action_library":"lib-1"}]}],""" +
                """"value_property_specifications":[{"name":"Flag","entries":[{"name":"Value","value":"closed"}]}]""",
        )
    }

    private fun armedGates(id: String): JsonObject = engineState(id)["armedGates"] as JsonObject

    @Test
    fun armingAnActionProxyParkImmediatelyMaterializesItsGateSuccessorAsWaitingGate() {
        val id = start(armedSpec("wf-armed-1"))
        assertEquals(StepState.WAITING_ACTION, state(id, "act"))
        val gate = row(id, "gate")!!
        assertEquals(StepState.WAITING_GATE, gate.state)
        assertEquals(at(2), gate.wakeAt, "armed due now: its first evaluation (FALSE) already ran and re-armed one cycle on")
        assertEquals(Json.parseToJsonElement("""{"gate":{"predecessorOid":"act","open":false,"stopSent":false}}"""), armedGates(id))
        assertEquals(listOf("EXECUTING" to null), traceOf(id, "gate"))
    }

    @Test
    fun unarmedFlagAbsentNoConcurrentRowAtParkAndArmedGatesStaysEmpty() {
        val id = start(armedSpec("wf-armed-omit", controlPreviousAction = null))
        assertEquals(StepState.WAITING_ACTION, state(id, "act"))
        assertNull(row(id, "gate"))
        assertEquals(JsonObject(emptyMap()), armedGates(id))
        // Even once the flag would open it, an unarmed gate has no row to open: nothing happens.
        setProps(id, "Flag.Value" to "open")
        advance(2); pump()
        assertNull(row(id, "gate"))
        assertEquals(StepState.WAITING_ACTION, state(id, "act"))
    }

    @Test
    fun controlPreviousActionFalseBehavesIdenticallyToAbsent() {
        val id = start(armedSpec("wf-armed-false", controlPreviousAction = "false"))
        assertEquals(StepState.WAITING_ACTION, state(id, "act"))
        assertNull(row(id, "gate"))
        assertEquals(JsonObject(emptyMap()), armedGates(id))
    }

    @Test
    fun openingWithNoActionClientBurnsTheStopMarkerWithASingleWarning() {
        // Review fix (Important 3): no dispatching invoker at all, so nothing can ever send the STOP.
        val id = start(armedSpec("wf-armed-noclient"))
        assertEquals(StepState.WAITING_GATE, state(id, "gate"))

        setProps(id, "Flag.Value" to "open")
        advance(2); pump()

        assertNull(row(id, "gate")!!.wakeAt)
        val warnings = traceOf(id, "gate").filter { it.first == "WARNING" }
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].second!!.contains("does not support STOP"))
        val gate = armedGates(id)["gate"] as JsonObject
        assertEquals(Json.parseToJsonElement("""{"predecessorOid":"act","open":true,"stopSent":true}"""), gate)

        // The open gate never re-evaluates its script: a later due pass leaves it parked, silent.
        advance(60); pump()
        assertEquals(StepState.WAITING_GATE, state(id, "gate"))
        assertEquals(1, traceOf(id, "gate").count { it.first == "WARNING" })
        assertEquals("running", status(id))
    }

    /** v1 cannot terminate an ACTION PROXY, so the predecessor's terminal is simulated: its row goes COMPLETED and its oid is drained. */
    private fun predecessorTerminal(id: String) {
        val deps = EngineDeps(clock, scripts(), UnsupportedActionGateway, ZoneOffset.UTC, null)
        store.transaction {
            val act = steps(id).single { it.stepOid == "act" }
            upsertStep(act.copy(state = StepState.COMPLETED, completedAt = clock.nowMs(), wakeAt = null))
            val ctx = WorkflowContext.open(this, instance(id)!!, deps)
            if (!drainCascade(ctx, listOf("act"))) settleIfComplete(ctx, ctx.spec.oid)
            ctx.persist()
        }
    }

    @Test
    fun terminalThenTrueAClosedGateHoldsProgressUntilALaterTrue() {
        val id = start(armedSpec("wf-armed-closed"))
        predecessorTerminal(id)
        assertEquals(StepState.WAITING_GATE, state(id, "gate"), "the live closed gate row holds progress")
        assertNull(row(id, "end"))
        assertEquals("running", status(id))
        // A later TRUE: the predecessor already COMPLETED, so the gate completes and cascades.
        setProps(id, "Flag.Value" to "open")
        advance(2); pump()
        assertEquals(StepState.COMPLETED, state(id, "gate"))
        assertEquals("completed", status(id))
        assertEquals(JsonObject(emptyMap()), armedGates(id))
    }

    @Test
    fun anOpenGateCompletesWhenItsPredecessorTerminalRoutesIntoIt() {
        val id = start(armedSpec("wf-armed-open-route"))
        setProps(id, "Flag.Value" to "open")
        advance(2); pump()
        assertEquals(StepState.WAITING_GATE, state(id, "gate"))
        predecessorTerminal(id)
        assertEquals(StepState.COMPLETED, state(id, "gate"))
        assertEquals(StepState.COMPLETED, state(id, "end"))
        assertEquals("completed", status(id))
        assertEquals(JsonObject(emptyMap()), armedGates(id))
        assertEquals(listOf("EXECUTING" to null, "WARNING" to "gate opened but the running action does not support STOP — waiting for natural completion", "COMPLETED" to null), traceOf(id, "gate"))
    }

    // ── review fix: GOTO resets clear a populated armedGates map surgically (resetStepIfExists) ──
    // Hand-seeded, as the reference does: act1 has no outgoing edge, so GOTO's re-activation of it
    // can never re-arm a fresh entry that would mask whether the sweep ran.
    @Test
    fun gotoResetsClearAPopulatedArmedGatesMapSurgically() {
        val spec = spec(
            "wf-armed-cleanup",
            listOf(
                step("trigger1", "ACTION PROXY", """"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                step("trigger2", "ACTION PROXY", """"try_specifications":[{"mode":"ERROR","catch_id":"C2"}]"""),
                step("act1", "ACTION PROXY"),
                step("gate2", "GATE", """"gate_config":{"cycle_seconds":100,"source":"return false;"}"""),
                step("c1", "CATCH", """"catch_id":"C1""""), step("r1", "RETURN", """"return_config":{"command":"GOTO","goto_step_oid":"act1"}"""),
                step("c2", "CATCH", """"catch_id":"C2""""), step("r2", "RETURN", """"return_config":{"command":"GOTO","goto_step_oid":"gate2"}"""),
            ),
            listOf(conn("c1", "r1"), conn("c2", "r2")),
        ) as JsonObject
        val seededGates = Json.parseToJsonElement(
            """{"gate1":{"predecessorOid":"act1","open":false,"stopSent":false},"gate2":{"predecessorOid":"act2","open":false,"stopSent":false}}""",
        ) as JsonObject
        val id = "11111111-1111-4111-8111-111111111111"
        store.transaction {
            insertInstance(InstanceRow(
                id = id, runtimeLabel = "RW-1", masterOid = "wf-armed-cleanup", masterName = "wf-armed-cleanup", masterVersion = "1.0.0",
                masterState = "Approved", status = "running", triggeredBy = "manual", specJson = spec, startingParams = null,
                propertyStore = JsonObject(emptyMap()), engineState = JsonObject(mapOf("armedGates" to seededGates)),
                queuedAt = T0, startedAt = T0, endedAt = null, updatedAt = T0, scheduleItemRunId = null, scheduleLabel = null,
                createdAt = T0, runtimeNumber = 1,
            ))
            fun seedRow(oid: String, type: String, state: String, wake: Long? = null) = upsertStep(StepRow(
                id = java.util.UUID.randomUUID().toString(), instanceId = id, stepOid = oid, contextPath = "wf-armed-cleanup", state = state,
                startedAt = T0, wakeAt = wake, stepParams = JsonObject(emptyMap()), nodeOid = "wf-armed-cleanup", stepType = type, createdAt = T0, updatedAt = T0,
            ))
            seedRow("trigger1", "ACTION PROXY", StepState.WAITING_ACTION)
            seedRow("trigger2", "ACTION PROXY", StepState.WAITING_ACTION)
            seedRow("act1", "ACTION PROXY", StepState.WAITING_ACTION)
            seedRow("gate2", "GATE", StepState.WAITING_GATE, wake = 4_070_908_800_000L)
        }
        assertEquals(seededGates, armedGates(id))

        // trigger1 -> CATCH C1 -> RETURN GOTO act1: the predecessor-keyed sweep drops gate1 only.
        engine.submit(id, "trigger1", UserAction("fail", failureMode = "ERROR", error = "boom"), 0)
        assertNull(armedGates(id)["gate1"])
        assertEquals(seededGates["gate2"], armedGates(id)["gate2"])
        assertEquals(StepState.WAITING_ACTION, state(id, "act1"))

        // trigger2 -> CATCH C2 -> RETURN GOTO gate2: the own-oid delete drops gate2's entry.
        engine.submit(id, "trigger2", UserAction("fail", failureMode = "ERROR", error = "boom"), 1)
        assertEquals(JsonObject(emptyMap()), armedGates(id))
    }

    @Test
    fun importantTwoResumeReArmsAnOpenGatesWakeButTheShortCircuitStopsItFromEverReEvaluatingItsScript() {
        val id = start(armedSpec("wf-armed-imp2", source = "if (f === 'boom') throw new Error('late'); return f === 'open';"))
        assertEquals(StepState.WAITING_ACTION, state(id, "act"))
        setProps(id, "Flag.Value" to "open")
        advance(2); pump()
        val open = row(id, "gate")!!
        assertEquals(StepState.WAITING_GATE, open.state)
        assertNull(open.wakeAt)
        assertEquals(Json.parseToJsonElement("true"), (armedGates(id)["gate"] as JsonObject)["open"])

        // The value that would make the NEXT evaluation throw — it must never run while the gate is open.
        setProps(id, "Flag.Value" to "boom")
        com.trajectorypro.solo.engine.core.SubmitOutcome.Accepted.let { assertEquals(it, engine.pause(id)) }
        pump()
        assertEquals("paused", status(id))
        assertEquals(com.trajectorypro.solo.engine.core.SubmitOutcome.Accepted, engine.resume(id))
        pump()

        assertEquals("running", status(id))
        val after = row(id, "gate")!!
        assertEquals(StepState.WAITING_GATE, after.state)
        assertNull(after.wakeAt) // reset back to null by the short-circuit itself
        assertTrue(traceOf(id, "gate").none { it.first == "ERRORED" })
        // v2: the action's STOPPED terminal then completes the run through the still-open gate.
    }
}
