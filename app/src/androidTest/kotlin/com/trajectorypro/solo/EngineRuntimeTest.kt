package com.trajectorypro.solo

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.background.WakeTargets
import com.trajectorypro.solo.data.RoomEngineStore
import com.trajectorypro.solo.data.SoloDatabase
import com.trajectorypro.solo.data.open
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.runtime.EngineRuntime
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EngineRuntimeTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "runtime-${UUID.randomUUID()}.db"
    private val runtimes = mutableListOf<EngineRuntime>()

    private fun newRuntime() = EngineRuntime(ctx, dbName = dbName).also { runtimes += it }

    @After
    fun cleanup() {
        runtimes.forEach { runCatching { it.close() } }
        ctx.deleteDatabase(dbName)
    }

    private fun step(oid: String, type: String, extra: String = "") =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""
    private fun conn(from: String, to: String) = """{"from_step_id":"$from","to_step_id":"$to"}"""
    private fun spec(oid: String, vararg steps: String): JsonElement {
        val oids = steps.map { Json.parseToJsonElement(it).let { e -> (e as kotlinx.serialization.json.JsonObject)["oid"]!!.toString().trim('"') } }
        return Json.parseToJsonElement(
            """{"local_id":"wf","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","schemaVersion":"5.0",""" +
                """"steps":[${steps.joinToString(",")}],"connections":[${oids.zipWithNext { a, b -> conn(a, b) }.joinToString(",")}]}""",
        )
    }

    private val uiSpec = spec("wf-runtime-ui",
        step("s", "START"),
        step("ui", "USER_INTERACTION", """"form_layout_config":[{"deviceType":"phone","canvasWidth":390,"canvasHeight":844,"elements":[{"type":"textInput","x":0,"y":0,"width":300,"height":40,"fieldName":"name","outputParameter":"Response.Name"}]}],"output_parameter_specifications":[{"id":"Response.Name","target":"Response.Name"}]"""),
        step("e", "END"),
    )

    @Test
    fun writeCreatesARunThatWaitsAtTheScreen() = runBlocking {
        val rt = newRuntime()
        val id = rt.write { createInstance(uiSpec, emptyMap()) }
        val waiting = rt.read { waitingSteps(id) }
        assertEquals(listOf("ui"), waiting.map { it.stepOid })
        assertEquals("running", rt.read { instance(id) }!!.status)
    }

    @Test
    fun aTwoSecondTimerGateCompletesWithinFiveSecondsWithNoFurtherCalls() = runBlocking {
        val rt = newRuntime()
        val gate = spec("wf-runtime-gate", step("s", "START"), step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":2}"""), step("e", "END"))
        val t0 = System.currentTimeMillis()
        val id = rt.write { createInstance(gate, emptyMap()) }
        assertEquals("running", rt.read { instance(id) }!!.status)
        withTimeout(5_000) {
            while (rt.read { instance(id) }!!.status != "completed") delay(50)
        }
        assertTrue("completed no earlier than the gate", System.currentTimeMillis() - t0 >= 2_000)
    }

    private val oneSecondGate = spec("wf-runtime-gate-1s", step("s", "START"), step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":1}"""), step("e", "END"))

    private suspend fun awaitCompleted(rt: EngineRuntime, id: String, withinMs: Long) = withTimeout(withinMs) {
        while (rt.read { instance(id) }!!.status != "completed") delay(50)
    }

    @Test
    fun wakesReportsATimerGateAndClearsWhenItEnds() = runBlocking {
        val rt = newRuntime()
        val gate = spec("wf-runtime-wakes-gate", step("s", "START"), step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":2}"""), step("e", "END"))
        val id = rt.write { createInstance(gate, emptyMap()) }
        val now = System.currentTimeMillis()
        val at = withTimeout(1_000) { rt.wakes.filterNotNull().first { it.engineAt != null } }.engineAt!!
        assertTrue("engineAt $at within 2.5 s of $now", at <= now + 2_500)
        awaitCompleted(rt, id, 5_000)
        assertNull(withTimeout(2_000) { rt.wakes.filterNotNull().first { it.engineAt == null } }.engineAt)
    }

    /** I3: wakes is null until the startup reload's first arm, never after it; nothing timed is (null, null). */
    @Test
    fun wakesIsNullOnlyUntilTheFirstArm() = runBlocking {
        // The reload waits for the tolerance's first value, so nothing is armed for the first second.
        val rt = EngineRuntime(ctx, dbName = dbName, lateToleranceMinutes = flow { delay(1_000); emit(15) }).also { runtimes += it }
        assertNull("nothing armed yet", rt.wakes.value)
        rt.wakeFor("ready")
        assertNotNull("armed once ready", rt.wakes.value)
        rt.write { createInstance(uiSpec, emptyMap()) }
        assertEquals(WakeTargets(null, null), rt.wakes.value)
    }

    @Test
    fun aThrowingWriteReachesTheCallerAndTheRuntimeKeepsWorking() = runBlocking {
        val rt = newRuntime()
        val thrown = runCatching { rt.write<Unit> { throw IllegalStateException("boom") } }.exceptionOrNull()
        assertTrue("caller sees the block's exception, got $thrown", thrown is IllegalStateException && thrown.message == "boom")
        val ui = rt.write { createInstance(uiSpec, emptyMap()) }
        assertEquals(listOf("ui"), rt.read { waitingSteps(ui) }.map { it.stepOid })
        val gate = rt.write { createInstance(oneSecondGate, emptyMap()) }
        awaitCompleted(rt, gate, 5_000)
    }

    @Test
    fun anOverdueTimerGateCompletesAfterAProcessRestartWithNoFurtherCalls() = runBlocking {
        val first = newRuntime()
        val id = first.write { createInstance(oneSecondGate, emptyMap()) }
        assertEquals("running", first.read { instance(id) }!!.status)
        first.close() // the process dies before the gate is due
        delay(1_500) // now overdue
        val second = newRuntime() // startup pump + arm must finish it
        awaitCompleted(second, id, 3_000)
    }

    @Test
    fun aRunWaitingAtAScreenSurvivesARuntimeRestart() = runBlocking {
        val first = newRuntime()
        val id = first.write { createInstance(uiSpec, emptyMap()) }
        assertEquals(listOf("ui"), first.read { waitingSteps(id) }.map { it.stepOid })
        first.close()

        val second = newRuntime()
        val w = second.read { waitingSteps(id) }.single()
        val out = second.write {
            submit(id, "ui", UserAction("submit", formValues = mapOf("name" to JsonPrimitive("Ada"))),
                expectedStepRowId = w.stepRowId, expectedStartedAt = w.startedAt)
        }
        assertEquals(SubmitOutcome.Accepted, out)
        assertEquals("completed", second.read { instance(id) }!!.status)
        assertEquals("Ada", second.read { properties(id) }["Response.Name"])
        second.close()

        val db = SoloDatabase.open(ctx, dbName)
        try {
            assertNotNull("history row", RoomEngineStore(db).read { history(id) })
        } finally {
            db.close()
        }
    }

    @Test
    fun changesEmitsAfterAWrite() = runBlocking {
        val rt = newRuntime()
        rt.write { } // the startup reload (and its emission) runs before this on the engine thread
        val got = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { rt.changes.first() } }
        rt.write { createInstance(uiSpec, emptyMap()) }
        got.await()
    }

    @Test
    fun writeFromTheMainThreadRunsOnTheEngineThreadAndDoesNotBlockMain() = runBlocking {
        val rt = newRuntime()
        val inst = InstrumentationRegistry.getInstrumentation()
        val result = CoroutineScope(Dispatchers.Main).async {
            check(Looper.myLooper() == Looper.getMainLooper())
            rt.write {
                val offMain = Looper.myLooper() != Looper.getMainLooper()
                Thread.sleep(1_000)
                offMain
            }
        }
        delay(200) // the write is now sleeping on the engine thread
        val t = System.nanoTime()
        inst.runOnMainSync { }
        val mainLatencyMs = (System.nanoTime() - t) / 1_000_000
        assertTrue("main thread answered in $mainLatencyMs ms while the write ran", mainLatencyMs < 500)
        assertTrue("engine block ran off the main thread", result.await())
    }
}
