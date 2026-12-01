package com.trajectorypro.solo.engine.testkit

import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.store.EngineStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One run's world: the store and clock survive a [reload], the engine object does not. [reload]
 * builds a NEW [MissionEngine] on the same store and clock (on the device it first closes and
 * reopens the database). A fresh world's clock must read [ExecutionHarness.START_MS].
 */
interface ReloadWorld {
    val store: EngineStore
    val clock: FakeClock
    var engine: MissionEngine
    fun reload()
}

/**
 * Review Focus 3 — reload safety. A run is driven to a waiting point, the engine object is thrown
 * away, a NEW [MissionEngine] is built on the SAME store and clock (an app process restart: nothing
 * but the store survives), and the run is continued. The trace (every column but the row id) and the
 * final properties and status must equal an uninterrupted control run driven by the same calls.
 *
 * Waiting points: (a) a USER_INTERACTION screen, (b) a timer GATE with 60 s left, (c) a repeating
 * SCRIPT after two runs, (d) a screen inside a WORKFLOW PROXY child. Each scenario builds two
 * fresh worlds with [world] and throws [AssertionError] on a mismatch.
 */
class ReloadScenarios(val world: () -> ReloadWorld) {
    private val t0 = ExecutionHarness.START_MS

    /** The four scenarios (a)–(d), by name. */
    fun scenarios(): List<Pair<String, () -> Unit>> = listOf(
        "aWaitingUserInteractionSurvivesAReload" to ::aWaitingUserInteractionSurvivesAReload,
        "aTimerGateWith60SecondsLeftSurvivesAReload" to ::aTimerGateWith60SecondsLeftSurvivesAReload,
        "aRepeatingScriptAfterTwoRunsSurvivesAReload" to ::aRepeatingScriptAfterTwoRunsSurvivesAReload,
        "aRunWaitingInsideAChildWorkflowSurvivesAReload" to ::aRunWaitingInsideAChildWorkflowSurvivesAReload,
    )

    private fun step(oid: String, type: String, extra: String = "") =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""
    private fun conn(from: String, to: String) = """{"from_step_id":"$from","to_step_id":"$to"}"""
    private fun chain(vararg oids: String) = oids.toList().zipWithNext { a, b -> conn(a, b) }
    private fun spec(oid: String, steps: List<String>, conns: List<String>, extra: String = ""): JsonElement = Json.parseToJsonElement(
        """{"local_id":"wf","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","schemaVersion":"5.0"${if (extra.isEmpty()) "" else ",$extra"},""" +
            """"steps":[${steps.joinToString(",")}],"connections":[${conns.joinToString(",")}]}""",
    )

    /** What must match: trace minus row ids, root properties, status, final state, history final state. */
    private data class Outcome(val trace: List<List<Any?>>, val props: Map<String, String>, val status: String, val finalState: String?, val historyFinal: String?)

    private fun outcome(w: ReloadWorld, id: String): Outcome {
        val inst = w.engine.instance(id)!!
        val trace = w.store.transaction { trace(id) }.sortedWith(compareBy({ it.orderIndex }, { it.id }))
            .map { listOf(it.stepOid, it.state, it.orderIndex, it.afterAction, it.error, it.atMs) }
        return Outcome(trace, w.engine.properties(id), inst.status, inst.finalState, w.store.transaction { history(id) }?.finalState)
    }

    private fun freshWorld(): ReloadWorld = world().also {
        checkEquals(t0, it.clock.nowMs, "a fresh ReloadWorld's clock")
    }

    /**
     * Run [spec] to its waiting point with [toPoint] (checked by [atPoint]), then [finish] — once in a
     * control world without a reload, once with a new engine in between — and compare.
     */
    private fun assertReloadSafe(spec: JsonElement, toPoint: (ReloadWorld, String) -> Unit, atPoint: (ReloadWorld, String) -> Unit, finish: (ReloadWorld, String) -> Unit) {
        val control = freshWorld()
        val cid = control.engine.createInstance(spec, emptyMap())
        control.engine.pumpUntilQuiet()
        toPoint(control, cid)
        atPoint(control, cid)
        finish(control, cid)
        val expected = outcome(control, cid)
        checkEquals("completed", expected.status, "control run status")

        val w = freshWorld()
        val id = w.engine.createInstance(spec, emptyMap())
        w.engine.pumpUntilQuiet()
        toPoint(w, id)
        atPoint(w, id)
        w.reload()
        atPoint(w, id) // the new engine reads the same waiting point back
        finish(w, id)
        checkEquals(expected, outcome(w, id), "reloaded run outcome")
    }

    private fun state(w: ReloadWorld, id: String, oid: String) = w.store.transaction { steps(id) }.firstOrNull { it.stepOid == oid }?.state

    fun aWaitingUserInteractionSurvivesAReload() {
        val s = spec("wf-reload-ui",
            listOf(
                step("s", "START"),
                step("ui", "USER_INTERACTION", """"form_layout_config":[{"deviceType":"phone","canvasWidth":390,"canvasHeight":844,"elements":[{"type":"textInput","x":0,"y":0,"width":300,"height":40,"fieldName":"name","outputParameter":"Response.Name"}]}],"output_parameter_specifications":[{"id":"Response.Name","target":"Response.Name"}]"""),
                step("sc", "SCRIPT", """"script_config":{"source":"output.greet = 'hi ' + n;"},"input_parameter_specifications":[{"id":"n","default_value":"Response.Name","value_type":"property"}],"output_parameter_specifications":[{"id":"greet","target":"Result.Greeting"}]"""),
                step("e", "END"),
            ),
            chain("s", "ui", "sc", "e"))
        assertReloadSafe(
            s,
            toPoint = { w, _ -> w.clock.advance(30_000) },
            atPoint = { w, id ->
                checkEquals(StepState.WAITING_USER, state(w, id, "ui"), "ui state")
                checkEquals(listOf("ui"), w.engine.waitingSteps(id).map { it.stepOid }, "waiting steps")
            },
            finish = { w, id ->
                val out = w.engine.submit(id, "ui", UserAction("submit", formValues = mapOf("name" to JsonPrimitive("Ada"))))
                checkEquals(SubmitOutcome.Accepted, out, "submit outcome")
                w.engine.pumpUntilQuiet()
                checkEquals("hi Ada", w.engine.properties(id)["Result.Greeting"], "Result.Greeting")
            },
        )
    }

    fun aTimerGateWith60SecondsLeftSurvivesAReload() {
        val s = spec("wf-reload-gate",
            listOf(step("s", "START"), step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":120}"""), step("e", "END")),
            chain("s", "g", "e"))
        assertReloadSafe(
            s,
            toPoint = { w, _ -> w.clock.advance(60_000); w.engine.runDue(); w.engine.pumpUntilQuiet() },
            atPoint = { w, id ->
                checkEquals(StepState.WAITING_GATE, state(w, id, "g"), "gate state")
                checkEquals(t0 + 120_000, w.engine.nextWakeAt(), "next wake (60 s left)")
            },
            finish = { w, id ->
                w.clock.advance(59_999); w.engine.runDue(); w.engine.pumpUntilQuiet()
                checkEquals(StepState.WAITING_GATE, state(w, id, "g"), "gate state 1 ms before due")
                w.clock.advance(1); w.engine.runDue(); w.engine.pumpUntilQuiet()
            },
        )
    }

    fun aRepeatingScriptAfterTwoRunsSurvivesAReload() {
        val src = "state.n = (state.n || 0) + 1; output.runs = state.n; return state.n >= 4;"
        val s = spec("wf-reload-repeat",
            listOf(
                step("s", "START"),
                step("sc", "SCRIPT", """"script_config":{"source":${JsonPrimitive(src)},"repeat":{"cycle_seconds":5}},"output_parameter_specifications":[{"id":"runs","target":"Result.Runs"}]"""),
                step("e", "END"),
            ),
            chain("s", "sc", "e"),
            """"value_property_specifications":[{"name":"Result","entries":[{"name":"Runs","value":"none"}]}]""")
        assertReloadSafe(
            s,
            toPoint = { w, _ -> w.clock.advance(5_000); w.engine.runDue(); w.engine.pumpUntilQuiet() }, // run 2
            atPoint = { w, id ->
                checkEquals(StepState.WAITING_SCRIPT, state(w, id, "sc"), "script state")
                val run = (w.engine.instance(id)!!.engineState["scriptRuns"] as JsonObject)["sc"]
                checkEquals(Json.parseToJsonElement("""{"state":{"n":2},"pendingOutputs":{"runs":"2"}}"""), run, "scriptRuns.sc")
                checkEquals("none", w.engine.properties(id)["Result.Runs"], "Result.Runs before completion")
            },
            finish = { w, id ->
                repeat(2) { w.clock.advance(5_000); w.engine.runDue(); w.engine.pumpUntilQuiet() }
                checkEquals("4", w.engine.properties(id)["Result.Runs"], "Result.Runs")
            },
        )
    }

    fun aRunWaitingInsideAChildWorkflowSurvivesAReload() {
        val child = """{"local_id":"Kid","oid":"child-reload","version":"1.0.0","last_modified_date":"2026-01-01","parentChildSpecId":null,"state":"Effective",""" +
            """"output_parameter_specifications":[{"id":"answer","target":"answer"}],"steps":[""" +
            listOf(
                step("c-start", "START"),
                step("c-form", "USER_INTERACTION", """"form_layout_config":[{"deviceType":"phone","canvasWidth":390,"canvasHeight":844,"elements":[{"type":"textInput","x":0,"y":0,"width":300,"height":40,"fieldName":"response","outputParameter":"answer"}]}],"output_parameter_specifications":[{"id":"answer","target":"answer"}]"""),
                step("c-script", "SCRIPT", """"script_config":{"source":"output.answer = a + '!';"},"input_parameter_specifications":[{"id":"a","default_value":"answer","value_type":"property"}],"output_parameter_specifications":[{"id":"answer","target":"answer"}]"""),
                step("c-end", "END"),
            ).joinToString(",") + """],"connections":[${chain("c-start", "c-form", "c-script", "c-end").joinToString(",")}]}"""
        val proxy = """{"local_id":"Kid","oid":"proxy","step_type":"WORKFLOW PROXY","version":"1.0.0","last_modified_date":"2026-01-01","output_parameter_specifications":[{"id":"answer","target":"Result.Answer"}]}"""
        val s = spec("wf-reload-child", listOf(step("p-start", "START"), proxy, step("p-end", "END")), chain("p-start", "proxy", "p-end"), """"children":[$child]""")
        assertReloadSafe(
            s,
            toPoint = { w, _ -> w.clock.advance(10_000) },
            atPoint = { w, id ->
                checkEquals(StepState.WAITING_ACTION, state(w, id, "proxy"), "proxy state")
                checkEquals(StepState.WAITING_USER, state(w, id, "c-form"), "c-form state")
                checkEquals(listOf("c-form"), w.engine.waitingSteps(id).map { it.stepOid }, "waiting steps")
                check(w.engine.instance(id)!!.engineState["childActive"] != null) { "engineState.childActive is set" }
            },
            finish = { w, id ->
                checkEquals(SubmitOutcome.Accepted, w.engine.submit(id, "c-form", UserAction("submit", formValues = mapOf("response" to JsonPrimitive("yes")))), "submit outcome")
                w.engine.pumpUntilQuiet()
                checkEquals("yes!", w.engine.properties(id)["Result.Answer"], "Result.Answer")
            },
        )
    }
}
