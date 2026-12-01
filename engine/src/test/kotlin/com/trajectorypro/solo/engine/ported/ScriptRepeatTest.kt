package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/script-repeat.test.ts (spec 2026-10-13 §6.2-§6.5), driven through the
 * engine with a fake clock (the pause-then-resume and stop/abort cases with Task 12, the WORKFLOW
 * PROXY child case with Task 13). Not ported: the work-center NOTIFY case (no work center in Solo;
 * the `onWake` hook covers "a new wake was stored", see DueWorkApiTest).
 */
internal class ScriptRepeatTest : DueWorkTestBase() {

    /** START -> SCRIPT(repeat) -> END; reads Tank.Level as `level`, writes `runs` to Result.Runs. */
    private fun repeatSpec(oid: String, source: String, repeat: String): JsonElement = spec(
        oid,
        listOf(
            step("s", "START"),
            step(
                "sc", "SCRIPT",
                """"script_config":{"source":${JsonPrimitive(source)},"repeat":$repeat},""" +
                    """"input_parameter_specifications":[{"id":"level","default_value":"Tank.Level","value_type":"property"}],""" +
                    """"output_parameter_specifications":[{"id":"runs","target":"Result.Runs"}]""",
            ),
            step("e", "END"),
        ),
        listOf(conn("s", "sc"), conn("sc", "e")),
        """"value_property_specifications":[{"name":"Tank","entries":[{"name":"Level","value":"10"}]},{"name":"Result","entries":[{"name":"Runs","value":"none"}]}]""",
    )

    private val countUntilFull = "state.n = (state.n || 0) + 1; output.runs = state.n; return Number(level) >= 90;"
    private val countForever = "state.n = (state.n || 0) + 1; output.runs = state.n; return false;"

    private fun scriptRun(id: String): JsonObject? = engineState(id)["scriptRuns"]?.let { (it as JsonObject)["sc"] as? JsonObject }
    private fun obj(json: String) = Json.parseToJsonElement(json)

    @Test
    fun runsEachCycleWithItsStateKeepsOutputsPendingReReadsInputsAndCompletesOnTrue() {
        val id = start(repeatSpec("wf-rs-1", countUntilFull, """{"cycle_seconds":5}"""))

        var row = row(id, "sc")!!
        assertEquals(StepState.WAITING_SCRIPT, row.state)
        assertEquals(T0, row.startedAt)
        assertEquals(at(5), row.wakeAt)
        assertEquals(obj("""{"state":{"n":1},"pendingOutputs":{"runs":"1"}}"""), scriptRun(id))
        assertTrue(engine.properties(id)["Result.Runs"] != "1", "pending, not committed")

        advance(4); pump()
        assertEquals(obj("""{"n":1}"""), scriptRun(id)!!["state"], "not due yet")

        advance(1); pump()
        row = row(id, "sc")!!
        assertEquals(StepState.WAITING_SCRIPT, row.state)
        assertEquals(at(10), row.wakeAt)
        assertEquals(obj("""{"state":{"n":2},"pendingOutputs":{"runs":"2"}}"""), scriptRun(id))

        setProps(id, "Tank.Level" to "95")
        advance(5); pump()
        assertEquals("completed", status(id))
        assertEquals("3", engine.properties(id)["Result.Runs"])
        assertNull(scriptRun(id))
        assertEquals(listOf("EXECUTING" to null, "COMPLETED" to null), traceOf(id, "sc"))
    }

    @Test
    fun aScriptThatIsDoneOnItsFirstRunCompletesExactlyLikeAOneShotScript() {
        val id = start(repeatSpec("wf-rs-2", "output.runs = 'first'; return true;", "{}"))
        assertEquals("completed", status(id))
        assertEquals("first", engine.properties(id)["Result.Runs"])
        assertEquals(listOf("COMPLETED" to null), traceOf(id, "sc"))
    }

    @Test
    fun timeLimitErrorTheWakeNeverPassesTheLimitThenTheStepFailsAtIt() {
        val id = start(repeatSpec("wf-rs-3", countForever, """{"cycle_seconds":5,"time_limit_seconds":12}"""))
        advance(5); pump()
        advance(5); pump()
        assertEquals(at(12), row(id, "sc")!!.wakeAt)
        advance(2); pump()
        val row = row(id, "sc")!!
        assertEquals(StepState.ERRORED, row.state)
        assertEquals("Script time limit (12 s) reached", row.error)
        assertEquals("errored", status(id))
        assertNull(scriptRun(id))
    }

    @Test
    fun timeLimitCompleteCommitsTheLastRunsOutputsWithoutRunningAgain() {
        val id = start(repeatSpec("wf-rs-4", countForever, """{"cycle_seconds":5,"time_limit_seconds":7,"on_time_limit":"complete"}"""))
        advance(5); pump() // run 2
        advance(2); pump() // limit
        assertEquals("completed", status(id))
        assertEquals("2", engine.properties(id)["Result.Runs"])
        assertEquals(
            listOf(
                "EXECUTING" to null,
                "WARNING" to "Script time limit (7 s) reached — completed with its current outputs",
                "COMPLETED" to null,
            ),
            traceOf(id, "sc"),
        )
    }

    @Test
    fun aPausedInstanceNeverRunsItsScript() {
        // The pause verb itself is Task 12; the claim's status filter (§5.7) is what this covers.
        val id = start(repeatSpec("wf-rs-5", countForever, """{"cycle_seconds":5,"time_limit_seconds":7,"on_time_limit":"complete"}"""))
        setStatus(id, "paused")
        advance(60); pump()
        engine.runDue()
        assertEquals(StepState.WAITING_SCRIPT, state(id, "sc"))
        assertEquals(obj("""{"n":1}"""), scriptRun(id)!!["state"])
        assertEquals("paused", status(id))
    }

    @Test
    fun aThrowOnALaterRunFailsTheStepAndDropsItsSavedState() {
        val id = start(repeatSpec("wf-rs-6", "state.n = (state.n || 0) + 1; if (state.n === 2) throw new Error('sensor offline'); return false;", """{"cycle_seconds":5}"""))
        advance(5); pump()
        val row = row(id, "sc")!!
        assertEquals(StepState.ERRORED, row.state)
        assertTrue(row.error!!.contains("sensor offline"))
        assertNull(scriptRun(id))
        assertEquals("errored", status(id))
    }

    @Test
    fun oversizedOrNonJsonStateFailsTheStepOnTheRunThatProducedIt() {
        val big = start(repeatSpec("wf-rs-7", "state.blob = 'x'.repeat(70000); return false;", "{}"))
        val bad = start(repeatSpec("wf-rs-8", "state.big = 10n; return false;", "{}"))
        assertEquals("Script state exceeds 64 KB", row(big, "sc")!!.error)
        assertEquals("Script state is not JSON", row(bad, "sc")!!.error)
    }

    @Test
    fun aStateThatSerialisesToUndefinedRestartsFromAnEmptyObject() {
        val id = start(repeatSpec("wf-rs-undef", "state = undefined; output.runs = 'r'; return false;", """{"cycle_seconds":5}"""))
        assertEquals(obj("""{"state":{},"pendingOutputs":{"runs":"r"}}"""), scriptRun(id))
    }

    @Test
    fun anUnsetPendingOutputStaysUnsetOnATimeLimitComplete() {
        val id = start(repeatSpec("wf-rs-unset", "output.other = 'x'; return false;", """{"cycle_seconds":5,"time_limit_seconds":6,"on_time_limit":"complete"}"""))
        advance(6); pump()
        assertEquals("completed", status(id))
        assertEquals("none", engine.properties(id)["Result.Runs"])
    }

    @Test
    fun repeatStateSurvivesAReloadBetweenPumpsBecauseEveryUnitReopensTheInstance() {
        // The reference's restart proof: state lives only in engine_state between pumps.
        val id = start(repeatSpec("wf-rs-reload", countForever, """{"cycle_seconds":5}"""))
        for (n in 2..4) { advance(5); pump(); assertEquals(JsonPrimitive(n), (scriptRun(id)!!["state"] as JsonObject)["n"]) }
    }

    /** START -> SCRIPT(repeat, TRY ERROR -> C1) -> END; CATCH C1 -> RETURN [returnConfig]. */
    private fun trySpec(oid: String, returnConfig: String): JsonElement = spec(
        oid,
        listOf(
            step("s", "START"),
            step(
                "sc", "SCRIPT",
                """"script_config":{"source":${JsonPrimitive(countForever)},"repeat":{"cycle_seconds":5,"time_limit_seconds":7}},""" +
                    """"input_parameter_specifications":[{"id":"level","default_value":"Tank.Level","value_type":"property"}],""" +
                    """"output_parameter_specifications":[{"id":"runs","target":"Result.Runs"}],"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]""",
            ),
            step("e", "END"),
            step("c1", "CATCH", """"catch_id":"C1""""),
            step("r1", "RETURN", """"return_config":$returnConfig"""),
        ),
        listOf(conn("s", "sc"), conn("sc", "e"), conn("c1", "r1")),
        """"value_property_specifications":[{"name":"Tank","entries":[{"name":"Level","value":"10"}]},{"name":"Result","entries":[{"name":"Runs","value":"none"}]}]""",
    )

    @Test
    fun timeLimitErrorUnderATryRoutesToTheCatchTheInstanceDoesNotError() {
        val id = start(trySpec("wf-rs-try-1", """{"command":"COMPLETE"}"""))
        advance(5); pump()
        advance(2); pump() // the limit
        assertEquals("completed", status(id))
        val trace = store.transaction { trace(id) }.sortedBy { it.orderIndex }
        assertTrue(trace.any { it.stepOid == "c1" }, "the CATCH network ran")
        assertTrue(trace.none { it.stepOid == "sc" && it.state == "ERRORED" })
        assertNull(scriptRun(id))
    }

    @Test
    fun aRepeatingScriptReEnteredByCatchReturnGotoStartsItsNewActivationWithFreshState() {
        val id = start(trySpec("wf-rs-try-2", """{"command":"GOTO","goto_step_oid":"sc"}"""))
        advance(5); pump()
        assertEquals(obj("""{"n":2}"""), scriptRun(id)!!["state"])
        advance(2); pump() // the limit -> CATCH -> GOTO sc
        val r = row(id, "sc")!!
        assertEquals(StepState.WAITING_SCRIPT, r.state)
        assertEquals(clock.nowMs(), r.startedAt)
        assertEquals("running", status(id))
        assertEquals(obj("""{"state":{"n":1},"pendingOutputs":{"runs":"1"}}"""), scriptRun(id))
    }

    @Test
    fun pausePastTheTimeLimitOnResumeTheLimitAppliesAtOnceAndTheScriptDoesNotRunAgain() {
        val id = start(repeatSpec("wf-rs-5r", countForever, """{"cycle_seconds":5,"time_limit_seconds":7,"on_time_limit":"complete"}"""))
        assertEquals(com.trajectorypro.solo.engine.core.SubmitOutcome.Accepted, engine.pause(id))
        pump()
        assertEquals("paused", status(id))
        advance(60); pump()
        assertEquals(StepState.WAITING_SCRIPT, state(id, "sc")) // a paused instance never runs it
        engine.resume(id)
        pump()
        assertEquals("completed", status(id))
        assertEquals(JsonPrimitive("1"), engine.instance(id)!!.propertyStore["Result.Runs"])
    }

    @Test
    fun stopCancelsAWaitingScriptAbortFlipsItAborted() {
        val a = start(repeatSpec("wf-rs-9", countForever, "{}"))
        val b = start(repeatSpec("wf-rs-10", countForever, "{}"))
        engine.stop(a)
        engine.abort(b)
        pump()
        val stopped = row(a, "sc")!!
        assertEquals(StepState.CANCELLED, stopped.state)
        assertNull(stopped.wakeAt)
        assertEquals("stopped", status(a))
        assertEquals(StepState.ABORTED, state(b, "sc"))
        assertEquals("aborted", status(b))
    }

    // ── a repeating SCRIPT inside a WORKFLOW PROXY child (Task 13) ──

    @Test
    fun aRepeatingScriptInsideAWorkflowProxyChildRunsOnTheChildStoreBlocksTheProxyAndCompletesTheChild() {
        val child = childSpec(
            "proxy", "child-rs",
            listOf(
                step("cs", "START"),
                step(
                    "sc", "SCRIPT",
                    """"script_config":{"source":${JsonPrimitive(countUntilFull)},"repeat":{"cycle_seconds":5}},""" +
                        """"input_parameter_specifications":[{"id":"level","default_value":"Tank.Level","value_type":"property"}],""" +
                        """"output_parameter_specifications":[{"id":"runs","target":"Result.Runs"}]""",
                ),
                step("ce", "END"),
            ),
            listOf(conn("cs", "sc"), conn("sc", "ce")),
            """"value_property_specifications":[{"name":"Tank","entries":[{"name":"Level","value":"10"}]},{"name":"Result","entries":[{"name":"Runs","value":"none"}]}]""",
        )
        val id = start(spec("wf-child-rs", listOf(step("ps", "START"), step("proxy", "WORKFLOW PROXY"), step("pe", "END")),
            listOf(conn("ps", "proxy"), conn("proxy", "pe")), children(child)))

        var row = row(id, "sc")!!
        assertEquals(StepState.WAITING_SCRIPT, row.state)
        assertEquals("child-rs", row.nodeOid)
        assertEquals(at(5), row.wakeAt)
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))
        assertEquals("running", status(id))
        assertEquals(obj("""{"state":{"n":1},"pendingOutputs":{"runs":"1"}}"""), scriptRun(id))
        assertEquals("none", childPropsOf(engineState(id), "child-rs")["Result.Runs"]) // pending, not committed

        advance(5); pump()
        assertEquals(obj("""{"state":{"n":2},"pendingOutputs":{"runs":"2"}}"""), scriptRun(id))

        // Fill the CHILD's tank (its own property home, not the root's property_store).
        store.transaction {
            val r = instance(id)!!
            val cp = r.engineState["childProperties"] as JsonObject
            val home = JsonObject(cp["child-rs"] as JsonObject + ("Tank.Level" to JsonPrimitive("95")))
            updateInstance(r.copy(engineState = JsonObject(r.engineState + ("childProperties" to JsonObject(cp + ("child-rs" to home))))))
        }
        advance(5); pump()

        row = row(id, "sc")!!
        assertEquals(StepState.COMPLETED, row.state)
        assertEquals("completed", status(id))
        assertNull(scriptRun(id))
        assertNull(engine.properties(id)["Result.Runs"]) // the root store never saw the child's output
    }
}
