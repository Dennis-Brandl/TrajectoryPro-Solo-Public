package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/gate-execution.test.ts (its two TRY/CATCH cases ported with Task 11).
 * The WORKFLOW PROXY child case is ported with Task 13. Not ported (see the task-10 report): the action-side claim
 * guards (`processDueActionWork`, "dueRows guard": v1 has no due action work; the gate side of the
 * same disjointness is the PAUSED-row test below).
 */
internal class GateExecutionTest : DueWorkTestBase() {

    /** Delegates to the real runner, but a gate run throws once [poisonGate] is set (a non-script failure). */
    private var poisonGate = false
    override fun scripts(): ScriptRunner {
        val real = GraalScriptRunner()
        return object : ScriptRunner by real {
            override fun runGate(source: String, inputs: LinkedHashMap<String, String>): ScriptResult<Boolean> {
                if (poisonGate) throw IllegalStateException("injected gate failure for the C2 test")
                return real.runGate(source, inputs)
            }
        }
    }

    private val flagProps = """"value_property_specifications":[{"name":"Flag","entries":[{"name":"Value","value":"closed"}]}]"""
    private val flagInput = """"input_parameter_specifications":[{"id":"f","default_value":"Flag.Value","value_type":"property"}]"""

    // START -> GATE(reads Flag.Value on a 2s cycle) -> END, driven by a fake clock.
    private val gateSpec = linear(
        "wf",
        step("g", "GATE", """"gate_config":{"cycle_seconds":2,"source":"return f === \"open\";"},$flagInput"""),
        flagProps,
    )

    @Test
    fun falseCyclesThenTrueAParkedGateReEvaluatesOnItsDueCycleAndCompletesOnceThePropertyFlips() {
        val id = start(gateSpec)
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
        assertEquals(at(2), row(id, "g")!!.wakeAt)

        // First due cycle: still 'closed' -> FALSE, re-arm another 2 s forward, NO new trace row.
        advance(2); pump()
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
        assertEquals(at(4), row(id, "g")!!.wakeAt)

        // Flip the property directly; the NEXT due evaluation must re-read it.
        setProps(id, "Flag.Value" to "open")
        advance(2); pump()
        assertEquals("completed", status(id))
        assertEquals(StepState.COMPLETED, state(id, "g"))
        assertEquals(listOf("EXECUTING" to null, "COMPLETED" to null), traceOf(id, "g"))
    }

    @Test
    fun immediateTrueCompletesInlineAtActivationTheGateNeverParks() {
        val id = start(linear("wf-immediate", step("g", "GATE", """"gate_config":{"source":"return true;"}""")))
        assertEquals("completed", status(id))
        assertEquals(StepState.COMPLETED, state(id, "g"))
        assertEquals(listOf("EXECUTING" to null, "COMPLETED" to null), traceOf(id, "g"))
    }

    @Test
    fun noGateConfigAtAllIsPassThroughTrue() {
        val id = start(linear("wf-no-config", step("g", "GATE")))
        assertEquals("completed", status(id))
    }

    @Test
    fun aThrowingGateScriptWithNoMatchingTryErrorsTheWorkflowAndTheGateRowItself() {
        val id = start(linear("wf-gate-uncaught", step("g", "GATE", """"gate_config":{"source":"throw new Error('boom');"}""")))
        assertEquals("errored", status(id))
        val gate = row(id, "g")!!
        assertEquals(StepState.ERRORED, gate.state)
        assertTrue(gate.error!!.contains("boom"))
    }

    @Test
    fun aWaitingGateBlocksCompletionEvenAfterTheSiblingBranchReachesEnd() {
        // The SCRIPT branch goes through a single-incoming WAIT ALL purely to satisfy UNMATCHED_PARALLEL.
        val id = start(spec(
            "wf-parallel-gate",
            listOf(
                step("s", "START"), step("p1", "PARALLEL"), step("sc", "SCRIPT"), step("wa", "WAIT ALL"), step("e1", "END"),
                step("g", "GATE", """"gate_config":{"cycle_seconds":2,"source":"return false;"}"""), step("e2", "END"),
            ),
            listOf(conn("s", "p1"), conn("p1", "sc"), conn("p1", "g"), conn("sc", "wa"), conn("wa", "e1"), conn("g", "e2")),
        ))
        assertEquals(StepState.COMPLETED, state(id, "e1"))
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
        assertEquals("running", status(id))
    }

    @Test
    fun aDueWaitingGateUnderAPausedInstanceIsNeverClaimed() {
        val parked = start(gateSpec)
        setStatus(parked, "paused")
        val before = engine.instance(parked)!!
        advance(100)
        engine.runDue()
        pump()
        assertEquals(StepState.WAITING_GATE, state(parked, "g"))
        assertEquals(at(2), row(parked, "g")!!.wakeAt)
        assertEquals(before.updatedAt, engine.instance(parked)!!.updatedAt, "an unclaimed instance is left untouched")
    }

    @Test
    fun aPausedStateGateRowIsNeverEvaluatedAndItsInstanceIsNeverClaimed() {
        // gate.ts' own WAITING_GATE state predicate: a hand-crafted PAUSED GATE row with a long
        // overdue wake_at is not a due-work row (and so never bumps its instance's updated_at).
        val id = start(gateSpec)
        val gate = row(id, "g")!!
        store.transaction { upsertStep(gate.copy(state = StepState.PAUSED, wakeAt = at(-86_400))) }
        val before = engine.instance(id)!!
        engine.runDue()
        pump()
        assertEquals(StepState.PAUSED, state(id, "g"))
        assertEquals(before.updatedAt, engine.instance(id)!!.updatedAt)
    }

    @Test
    fun aGateScriptThatThrowsMidCycleWithNoMatchingTryErrorsTheWorkflow() {
        val id = start(linear(
            "wf-gate-late-fail",
            step("g", "GATE", """"gate_config":{"cycle_seconds":2,"source":"if (f === 'boom') throw new Error('late'); return false;"},$flagInput"""),
            flagProps,
        ))
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_GATE, state(id, "g"))

        setProps(id, "Flag.Value" to "boom")
        advance(2); pump()

        assertEquals("errored", status(id))
        val gate = row(id, "g")!!
        assertEquals(StepState.ERRORED, gate.state)
        assertTrue(gate.error!!.contains("late"))
    }

    @Test
    fun aFailureEscapingTheDueGateTransactionSettlesTheInstanceErrored() {
        val id = start(gateSpec)
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
        poisonGate = true // the next due evaluation throws a non-script exception
        advance(2); pump()
        assertEquals("errored", status(id))
        assertNotNull(store.transaction { history(id) }, "the instance settled with its history row")
    }

    @Test
    fun aThrowingGateScriptRoutesThroughTryCatchLikeAnyOtherEngineOriginatedFailure() {
        val id = start(spec(
            "wf-gate-catch",
            listOf(
                step("s", "START"),
                step("g", "GATE", """"gate_config":{"source":"throw new Error(\"boom\");"},"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                step("e", "END"), step("c1", "CATCH", """"catch_id":"C1""""), step("r1", "RETURN", """"return_config":{"command":"ABANDON"}"""),
            ),
            listOf(conn("s", "g"), conn("g", "e"), conn("c1", "r1")),
        ))
        assertEquals("aborted", status(id))
        assertTrue(traceOf(id, "g").none { it.first == "ERRORED" }, "swallowed by the catch, never traced ERRORED")
    }

    @Test
    fun aGateScriptThatThrowsMidCycleWithAMatchingTryRoutesThroughCatchReturnCompleteCoveringTheNotSettledLeg() {
        val id = start(spec(
            "wf-gate-late-catch",
            listOf(
                step("s", "START"),
                step("g", "GATE", """"gate_config":{"cycle_seconds":2,"source":"if (f === \"boom\") throw new Error(\"late\"); return false;"},$flagInput,"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                step("e", "END"), step("c1", "CATCH", """"catch_id":"C1""""), step("r1", "RETURN", """"return_config":{"command":"COMPLETE"}"""),
            ),
            listOf(conn("s", "g"), conn("g", "e"), conn("c1", "r1")),
            flagProps,
        ))
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_GATE, state(id, "g"))

        setProps(id, "Flag.Value" to "boom")
        advance(2); pump()

        assertEquals("completed", status(id))
        assertEquals(StepState.COMPLETED, state(id, "g"))
        val g = traceOf(id, "g")
        assertTrue(("IDLE" to null) in g, "caught, not traced ERRORED: $g")
        assertTrue(g.none { it.first == "ERRORED" })
    }

    // ── a GATE nested inside a WORKFLOW PROXY child (Task 13; review Important I-1) ──

    /** Flip a key in the CHILD's own property home (`engine_state.childProperties[childOid]`). */
    private fun setChildProperty(id: String, childOid: String, key: String, value: String) = store.transaction {
        val r = instance(id)!!
        val cp = r.engineState["childProperties"] as? JsonObject ?: JsonObject(emptyMap())
        val home = JsonObject((cp[childOid] as? JsonObject ?: JsonObject(emptyMap())) + (key to JsonPrimitive(value)))
        updateInstance(r.copy(engineState = JsonObject(r.engineState + ("childProperties" to JsonObject(cp + (childOid to home))))))
    }

    @Test
    fun aGateNestedInsideAChildParksUnderTheChildOidBlocksTheProxyAndCompletesOnceItsChildScopedPropertyFlips() {
        val child = childSpec(
            "proxy", "child-gate",
            listOf(step("cs", "START"), step("cg", "GATE", """"gate_config":{"cycle_seconds":2,"source":"return f === \"open\";"},$flagInput"""), step("ce", "END")),
            listOf(conn("cs", "cg"), conn("cg", "ce")),
            flagProps,
        )
        val id = start(spec("wf-child-gate", listOf(step("ps", "START"), step("proxy", "WORKFLOW PROXY"), step("pe", "END")),
            listOf(conn("ps", "proxy"), conn("proxy", "pe")), children(child)))

        val parked = row(id, "cg")!!
        assertEquals(StepState.WAITING_GATE, parked.state)
        assertEquals("child-gate", parked.nodeOid)
        assertEquals(at(2), parked.wakeAt)
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))
        assertEquals("running", status(id))

        setChildProperty(id, "child-gate", "Flag.Value", "open")
        advance(2); pump()
        assertEquals(StepState.COMPLETED, state(id, "cg"))
        assertEquals(StepState.COMPLETED, state(id, "ce"))
        assertEquals(StepState.COMPLETED, state(id, "proxy"))
        assertEquals("completed", status(id))
    }
}
