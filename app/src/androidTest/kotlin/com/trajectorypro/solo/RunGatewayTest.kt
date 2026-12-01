package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.core.INSTANCE_BUSY
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.isUserWaiting
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.run.ControlVerb
import com.trajectorypro.solo.run.RunGateway
import com.trajectorypro.solo.run.RuntimeRunGateway
import com.trajectorypro.solo.runtime.EngineRuntime
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RunGatewayTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbNames = mutableListOf<String>()
    private val runtimes = mutableListOf<EngineRuntime>()

    private fun newRuntime(scripts: (() -> ScriptRunner)? = null): EngineRuntime {
        val name = "gateway-${UUID.randomUUID()}.db".also { dbNames += it }
        val rt = if (scripts == null) EngineRuntime(ctx, dbName = name) else EngineRuntime(ctx, dbName = name, scripts = scripts)
        return rt.also { runtimes += it }
    }

    @After
    fun cleanup() {
        runtimes.forEach { runCatching { it.close() } }
        dbNames.forEach { ctx.deleteDatabase(it) }
    }

    private fun step(oid: String, type: String, extra: String = "") =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

    private fun spec(oid: String, steps: List<String>, connections: List<Pair<String, String>>): JsonObject = Json.parseToJsonElement(
        """{"local_id":"wf","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","schemaVersion":"5.0",""" +
            """"steps":[${steps.joinToString(",")}],""" +
            """"connections":[${connections.joinToString(",") { (a, b) -> """{"from_step_id":"$a","to_step_id":"$b"}""" }}]}""",
    ).jsonObject

    private fun chain(oid: String, vararg steps: String): JsonObject {
        val oids = steps.map { (Json.parseToJsonElement(it).jsonObject["oid"] as JsonPrimitive).content }
        return spec(oid, steps.toList(), oids.zipWithNext())
    }

    private fun ui(oid: String) = step(oid, "USER_INTERACTION",
        """"form_layout_config":[{"deviceType":"phone","canvasWidth":390,"canvasHeight":844,"elements":[{"type":"textInput","x":0,"y":0,"width":300,"height":40,"fieldName":"name","outputParameter":"Response.Name"}]}],"output_parameter_specifications":[{"id":"Response.Name","target":"Response.Name"}]""")

    private val uiSpec = chain("wf-gateway-ui", step("s", "START"), ui("ui"), step("e", "END"))

    private val name = mapOf("name" to JsonPrimitive("Ada"))

    private suspend fun waitingView(gw: RunGateway, id: String, stepOid: String): StepView = withTimeout(5_000) {
        var view: StepView? = null
        while (view == null) {
            val row = gw.activeSteps(id).firstOrNull { it.stepOid == stepOid && it.isUserWaiting }
            view = row?.let { gw.stepView(id, it.stepRowId) }
            if (view == null) delay(50)
        }
        view
    }

    private suspend fun awaitStatus(gw: RunGateway, id: String, vararg statuses: String) = withTimeout(10_000) {
        while (gw.instanceStatus(id) !in statuses) delay(50)
    }

    @Test
    fun aStartedRunIsLiveAndItsWaitingStepHasAView() = runBlocking {
        val gw = RuntimeRunGateway(newRuntime())
        val started = gw.start(uiSpec, emptyMap())
        assertTrue("runtime label, got ${started.runtimeLabel}", started.runtimeLabel.isNotEmpty())
        val live = gw.liveRuns().single { it.instanceId == started.instanceId }
        assertEquals(started.runtimeLabel, live.runtimeLabel)
        val waiting = live.activeSteps.single { it.isUserWaiting }
        val view = gw.stepView(started.instanceId, waiting.stepRowId)
        assertNotNull("step view", view)
        assertEquals("ui", view!!.stepOid)
        assertEquals("running", gw.instanceStatus(started.instanceId))
        assertEquals("wf-gateway-ui", (gw.instanceSpec(started.instanceId)!!["oid"] as JsonPrimitive).content)
    }

    @Test
    fun aSubmitWithAStaleStartedAtIsStepNotWaiting() = runBlocking {
        val gw = RuntimeRunGateway(newRuntime())
        val id = gw.start(uiSpec, emptyMap()).instanceId
        val view = waitingView(gw, id, "ui")
        val stale = gw.submit(view.copy(startedAt = view.startedAt!! - 1), UserAction("submit", formValues = name))
        assertEquals("STEP_NOT_WAITING", (stale as SubmitOutcome.Rejected).code)
        assertEquals("running", gw.instanceStatus(id))
        assertEquals(SubmitOutcome.Accepted, gw.submit(view, UserAction("submit", formValues = name)))
        assertEquals("completed", gw.instanceStatus(id))
    }

    /**
     * The instance lock is held by a real unit of work on a second thread: the submit of `u1`, whose run goes on to a
     * SCRIPT step that busy-waits 300 ms in JavaScript (the engine holds the per-instance lock while a script runs).
     * The gateway's submit of `u2` meanwhile gets INSTANCE_BUSY from the engine and retries until it is accepted.
     */
    @Test
    fun aSubmitWhileAnotherThreadHoldsTheInstanceLockIsRetriedAndAccepted() = runBlocking {
        val rt = newRuntime()
        val gw = RuntimeRunGateway(rt)
        val busyWait = JsonPrimitive("var t0 = Date.now(); while (Date.now() - t0 < 300) {} output.done = 'yes';")
        val spec = spec(
            "wf-gateway-busy",
            listOf(
                step("s", "START"), step("p", "PARALLEL"), ui("u1"), ui("u2"),
                step("sc", "SCRIPT", """"script_config":{"source":$busyWait},"output_parameter_specifications":[{"id":"done","target":"Result.Done"}]"""),
                step("w", "WAIT ALL"), step("e", "END"),
            ),
            listOf("s" to "p", "p" to "u1", "p" to "u2", "u1" to "sc", "sc" to "w", "u2" to "w", "w" to "e"),
        )
        val id = gw.start(spec, emptyMap()).instanceId
        val v1 = waitingView(gw, id, "u1")
        val v2 = waitingView(gw, id, "u2")
        val engine: MissionEngine = rt.read { this }

        val holderOutcome = AtomicReference<SubmitOutcome?>(null)
        val holder = thread(name = "lock-holder") {
            var out: SubmitOutcome
            do { // the probe below may hold the lock for an instant
                out = engine.submit(id, "u1", UserAction("submit", formValues = name), expectedStepRowId = v1.stepRowId, expectedStartedAt = v1.startedAt)
            } while (out is SubmitOutcome.Rejected && out.code == INSTANCE_BUSY)
            engine.pumpUntilQuiet() // runs the script here if the submit's cascade left it READY
            holderOutcome.set(out)
        }
        // Wait until the other thread holds the lock: Back is not allowed on u2, so a free lock rejects without writing.
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            val probe = engine.back(id, v2.stepRowId)
            if (probe is SubmitOutcome.Rejected && probe.code == INSTANCE_BUSY) break
            check(System.currentTimeMillis() < deadline) { "the other thread never held the lock" }
        }
        val t0 = System.nanoTime()
        val out = gw.submit(v2, UserAction("submit", formValues = name))
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        holder.join(10_000)

        assertEquals(SubmitOutcome.Accepted, holderOutcome.get())
        assertEquals(SubmitOutcome.Accepted, out)
        assertTrue("the gateway waited for the lock (took $tookMs ms)", tookMs >= 100)
        awaitStatus(gw, id, "completed")
        val record = gw.historyRecord(gw.historyOfInstance(id)!!.id)!!
        assertTrue("the script ran", record.stepRuns.any { it.stepOid == "sc" && it.error == null })
    }

    @Test
    fun aStopReasonReachesTheHistoryRecord() = runBlocking {
        val gw = RuntimeRunGateway(newRuntime())
        val id = gw.start(uiSpec, emptyMap()).instanceId
        waitingView(gw, id, "ui")
        assertEquals(SubmitOutcome.Accepted, gw.control(id, ControlVerb.STOP, "done for today"))
        awaitStatus(gw, id, "stopped")
        val summary = withTimeout(5_000) { var s = gw.historyOfInstance(id); while (s == null) { delay(50); s = gw.historyOfInstance(id) }; s }
        val record = gw.historyRecord(summary.id)!!
        val event = record.controlEvents.single { it.verb == "stop" }
        assertEquals("done for today", event.reason)
        assertEquals("user", event.actorLoginName)
    }

    @Test
    fun withoutAScriptRunnerTheRuntimeStartsAndAScriptStepErrorsWithTheReason() = runBlocking {
        val rt = newRuntime(scripts = { throw IllegalStateException("no QuickJS") })
        val gw = RuntimeRunGateway(rt)
        assertEquals("no QuickJS", rt.scriptsUnavailable)
        assertEquals("no QuickJS", gw.scriptsUnavailable)
        val scriptSpec = chain("wf-gateway-noscript",
            step("s", "START"),
            step("sc", "SCRIPT", """"script_config":{"source":"output.x = 1;"},"output_parameter_specifications":[{"id":"x","target":"Result.X"}]"""),
            step("e", "END"),
        )
        val id = gw.start(scriptSpec, emptyMap()).instanceId
        awaitStatus(gw, id, "errored", "completed", "stopped", "aborted")
        assertEquals("errored", gw.instanceStatus(id))
        val summary = withTimeout(5_000) { var s = gw.historyOfInstance(id); while (s == null) { delay(50); s = gw.historyOfInstance(id) }; s }
        val run = gw.historyRecord(summary.id)!!.stepRuns.single { it.stepOid == "sc" }
        assertTrue("step error mentions the reason, got ${run.error}", run.error.orEmpty().contains("no QuickJS"))
        assertTrue("step error is the P11 copy, got ${run.error}", run.error.orEmpty().contains("Scripts can't run on this device"))
    }
}
