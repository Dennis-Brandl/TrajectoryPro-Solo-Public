package com.trajectorypro.solo.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.core.InstanceStatus
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.engine.testkit.ExecutionHarness
import com.trajectorypro.solo.engine.testkit.FakeClock
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * One run whose instance row grows past the ~2 MB CursorWindow must fail on its own and must not
 * stall the other runs on the device: the write-time guard ([RoomEngineStore.MAX_ROW_JSON_BYTES])
 * refuses the oversized row before it is written, the start rolls back, and the engine's bounded
 * start retry settles that run errored from its last committed (small enough) row.
 */
@RunWith(AndroidJUnit4::class)
class RoomOversizedRowTest {
    private object NoScripts : ScriptRunner {
        private fun refuse(): Nothing = throw AssertionError("this test runs no scripts")
        override fun runOneShot(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?): ScriptResult<Map<String, String?>> = refuse()
        override fun runRepeating(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?, stateJson: String): ScriptResult<RepeatingRun> = refuse()
        override fun runGate(source: String, inputs: LinkedHashMap<String, String>): ScriptResult<Boolean> = refuse()
    }

    private fun step(o: String, t: String) = """{"local_id":"$o","oid":"$o","step_type":"$t","version":"1.0.0","last_modified_date":"2026-01-01"}"""

    /** START -> [middle] -> END, optionally declaring one starting parameter `blob`. */
    private fun spec(oid: String, middle: String, withParam: Boolean): JsonElement = Json.parseToJsonElement(
        """{"local_id":"$oid","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01",""" +
            (if (withParam) """"starting_parameter_specifications":[{"id":"blob","default_value":""}],""" else "") +
            """"steps":[${step("s", "START")},${step("x", middle)},${step("e", "END")}],""" +
            """"connections":[{"from_step_id":"s","to_step_id":"x"},{"from_step_id":"x","to_step_id":"e"}]}""",
    )

    @Test
    fun anOversizedRowFailsItsRunWithoutStallingAnother() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "oversized-row-test.db"
        context.deleteDatabase(name)
        val db = SoloDatabase.open(context, name)
        try {
            val store = RoomEngineStore(db)
            val engine = MissionEngine(store, FakeClock(ExecutionHarness.START_MS), NoScripts, zone = ZoneOffset.UTC)
            // ~1 MB: the queued row (starting_params only) fits under the guard; started, the value is
            // also copied into property_store and the row would be > 2 MB.
            val blob = "x".repeat(1_000_000)
            val big = engine.createInstance(spec("wf-big", "USER_INTERACTION", withParam = true), mapOf("blob" to blob))
            engine.pumpUntilQuiet()
            val other = engine.createInstance(spec("wf-other", "MATH", withParam = false), emptyMap())
            engine.pumpUntilQuiet()

            val bigRow = engine.instance(big) ?: throw AssertionError("oversized run's row is readable")
            assertEquals("oversized run settled errored", InstanceStatus.ERRORED, bigRow.status)
            assertTrue(
                "the run's trace records the row-size guard",
                store.read { trace(big) }.any { it.error?.contains("byte limit") == true },
            )
            assertEquals("other run completed", InstanceStatus.COMPLETED, engine.instance(other)?.status)
            assertTrue("scans still work", store.read { instancesByStatus(InstanceStatus.TERMINAL) }.size == 2)
            assertEquals("nothing left to do", null, engine.nextWakeAt())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
