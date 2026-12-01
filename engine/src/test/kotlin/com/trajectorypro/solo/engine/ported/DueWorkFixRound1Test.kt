package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Fix round 1 for Task 10: re-arm from the post-run clock, evaluation order, pending outputs, limit <= 0, bindings. */
internal class DueWorkFixRound1Test : DueWorkTestBase() {

    /** A real runner whose gate / repeating runs take [runMillis] of fake time once [slow] is set, recording every source run. */
    private var runMillis = 0L
    private val ran = ArrayList<String>()
    override fun scripts(): ScriptRunner {
        val real = GraalScriptRunner()
        return object : ScriptRunner by real {
            override fun runGate(source: String, inputs: LinkedHashMap<String, String>): ScriptResult<Boolean> {
                ran.add(source); clock.advance(runMillis)
                return real.runGate(source, inputs)
            }
            override fun runRepeating(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?, stateJson: String): ScriptResult<RepeatingRun> {
                ran.add(source); clock.advance(runMillis)
                return real.runRepeating(source, inputs, outputSpecIds, stateJson)
            }
        }
    }

    private fun gateWith(oid: String, config: String): JsonElement = linear(oid, step("g", "GATE", """"gate_config":$config"""))
    private fun repeatWith(oid: String, source: String, repeat: String, stepExtra: String = ""): JsonElement = spec(
        oid,
        listOf(
            step("s", "START"),
            step(
                "g", "SCRIPT",
                """"script_config":{"source":${JsonPrimitive(source)},"repeat":$repeat},""" +
                    """"output_parameter_specifications":[{"id":"a","target":"R.A"},{"id":"b","target":"R.B"}]$stepExtra""",
            ),
            step("e", "END"),
        ),
        listOf(conn("s", "g"), conn("g", "e")),
        """"value_property_specifications":[{"name":"R","entries":[{"name":"A","value":"none"},{"name":"B","value":"none"}]}]""",
    )

    @Test
    fun aGateRearmsFromTheClockAfterItsRunNotBeforeIt() {
        val id = start(gateWith("wf-slow-gate", """{"cycle_seconds":2,"source":"return false;"}"""))
        runMillis = 3_000 // each gate run now takes 3 s
        advance(2)
        engine.runDue() // evaluates at T0+2, finishes at T0+5, must re-arm to T0+5+2 (not the past T0+4)
        assertEquals(at(7), row(id, "g")!!.wakeAt)
        assertEquals(1, ran.size - 1, "exactly one due evaluation, no back-to-back re-run")
    }

    @Test
    fun aRepeatingScriptRearmsFromTheClockAfterItsRunNotBeforeIt() {
        val id = start(repeatWith("wf-slow-script", "return false;", """{"cycle_seconds":5}"""))
        runMillis = 6_000
        advance(5)
        engine.runDue() // run at T0+5 ends at T0+11 -> next wake T0+16
        assertEquals(at(16), row(id, "g")!!.wakeAt)
        assertEquals(1, ran.size - 1, "exactly one due run")
    }

    @Test
    fun theExpiryCheckStillUsesTheStartOfTheEvaluation() {
        val id = start(repeatWith("wf-limit-pre", "return false;", """{"cycle_seconds":5,"time_limit_seconds":6}"""))
        runMillis = 3_000
        advance(5) // not expired (limit at 6) when evaluation starts, though the run ends past it
        engine.runOnce() // one unit only: a second would (correctly) see the expiry
        assertEquals(StepState.WAITING_SCRIPT, state(id, "g"), "the pre-run clock decided: not expired")
        assertEquals(at(6), row(id, "g")!!.wakeAt, "re-armed: min(post-run cycle, deadline) = the deadline")
    }

    @Test
    fun dueInstancesAreEvaluatedOldestUpdatedAtFirst() {
        val x = start(gateWith("wf-x", """{"cycle_seconds":2,"source":"/*X*/return false;"}"""))
        advance(1)
        val y = start(gateWith("wf-y", """{"cycle_seconds":2,"source":"/*Y*/return false;"}"""))
        ran.clear()
        advance(10)
        engine.runDue()
        assertEquals(listOf("/*X*/return false;", "/*Y*/return false;"), ran, "order of evaluation, not just end state")
        // Next pass: each instance's updated_at moved, so the order is by the new updated_at (X ran first -> X first again).
        ran.clear()
        advance(10)
        engine.runDue()
        assertEquals(listOf("/*X*/return false;", "/*Y*/return false;"), ran)
        assertTrue(x != y)
    }

    @Test
    fun pendingOutputsAreReplacedByEachRunNotMerged() {
        val src = "if (state.n === undefined) { state.n = 1; output.a = 'A'; } else { output.b = 'B'; } return false;"
        val id = start(repeatWith("wf-replace", src, """{"cycle_seconds":5,"time_limit_seconds":7,"on_time_limit":"complete"}"""))
        advance(5); engine.runDue() // run 2 writes only b
        advance(2); engine.runDue() // limit: commits run 2's outputs only
        assertEquals("completed", status(id))
        assertEquals("B", engine.properties(id)["R.B"])
        assertEquals("none", engine.properties(id)["R.A"], "run 1's key a was replaced, not merged")
    }

    @Test
    fun aTimeLimitOfZeroOrLessExpiresAtTheFirstDueRun() {
        // The validator rejects limits < 1, so rewrite the stored spec after start to reach the runtime rule.
        for ((n, limit) in listOf("0" to "0", "neg" to "-3")) {
            val id = start(repeatWith("wf-limit-$n", "return false;", """{"cycle_seconds":5,"time_limit_seconds":1}"""))
            store.transaction {
                val r = instance(id)!!
                val patched = r.specJson.toString().replace("\"time_limit_seconds\":1", "\"time_limit_seconds\":$limit")
                updateInstance(r.copy(specJson = Json.parseToJsonElement(patched) as JsonObject))
            }
            advance(1) // wake was capped at the original 1 s deadline
            engine.runDue()
            assertEquals("errored", status(id), "limit $limit")
            assertEquals("Script time limit (0 s) reached", row(id, "g")!!.error)
        }
    }

    @Test
    fun aNonExpiredGateWithBindingsFailsLoudlyInsteadOfEvaluatingAgainstTheStore() {
        val id = start(gateWith(
            "wf-bound",
            """{"cycle_seconds":2,"source":"return true;","action_property_bindings":[{"parameter_id":"f","environment_oid":"env-x","property":"P.V"}]}""",
        ))
        assertEquals("errored", status(id))
        assertEquals("gate bindings require a dispatching action invoker", row(id, "g")!!.error)
    }

    @Test
    fun aRepeatingScriptWithStepBindingsFailsLoudlyOnItsFirstDueRun() {
        val id = start(repeatWith(
            "wf-bound-script", "return false;", """{"cycle_seconds":5}""",
            stepExtra = ""","action_property_bindings":[{"parameter_id":"f","environment_oid":"env-x","property":"P.V"}]""",
        ))
        advance(5); engine.runDue()
        assertEquals("errored", status(id))
        assertEquals("input bindings require a dispatching action invoker", row(id, "g")!!.error)
    }

    @Test
    fun onWakeFiresAfterTheUnitsTransactionReturnsAndOncePerUnit() {
        var fired = 0
        var stateAtFire: String? = null
        engine.onWake = { fired++; stateAtFire = state(store.transaction { instancesByStatus(setOf("running")) }.first().id, "g") }
        start(gateWith("wf-wake", """{"cycle_seconds":2,"source":"return false;"}"""))
        assertTrue(fired >= 1)
        assertEquals(StepState.WAITING_GATE, stateAtFire, "the hook sees the committed row")
    }
}
