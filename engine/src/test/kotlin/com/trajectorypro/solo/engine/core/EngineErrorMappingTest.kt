package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.T0
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.store.ControlEventRow
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.engine.store.TraceRow
import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Plan 5 Task 1: an unexpected exception on an operator path is `Rejected(ENGINE_ERROR)`, rolled back; an Error is not caught. */
internal class EngineErrorMappingTest {
    private class Fatal : Error("fatal")

    /** Throws [failure] from the second trace append of a transaction once armed (after the step row was already written). */
    private class FaultyStore(val inner: InMemoryEngineStore = InMemoryEngineStore()) : EngineStore {
        @Volatile var failure: (() -> Throwable)? = null
        override fun <T> read(block: StoreTx.() -> T): T = inner.read(block)
        override fun <T> transaction(block: StoreTx.() -> T): T = inner.transaction {
            val outer = this
            var appends = 0
            val tx = object : StoreTx by outer {
                override fun appendTrace(row: TraceRow): Long {
                    val id = outer.appendTrace(row)
                    val f = failure
                    if (f != null && ++appends >= 2) throw f()
                    return id
                }
            }
            tx.block()
        }
    }

    private val store = FaultyStore()
    private val engine = MissionEngine(store, FakeClock(T0), GraalScriptRunner(), zone = ZoneOffset.UTC)

    private fun step(oid: String, type: String, extra: String = "") =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"$extra}"""

    private val spec = Json.parseToJsonElement(
        """{"local_id":"wf","oid":"wf-err","version":"1.0.0","last_modified_date":"2026-01-01","steps":[""" +
            listOf(
                step("s1", "START"), step("A", "USER_INTERACTION", ""","button_bar":{"format":"fixed"},"allow_stop":true"""),
                step("B", "USER_INTERACTION"), step("e1", "END"),
            ).joinToString(",") +
            """],"connections":[{"from_step_id":"s1","to_step_id":"A"},{"from_step_id":"A","to_step_id":"B"},{"from_step_id":"B","to_step_id":"e1"}]}""",
    )

    /** Everything a unit of work can write for one instance. */
    private data class Snapshot(val instance: InstanceRow?, val steps: List<StepRow>, val trace: Int, val runs: Int, val events: Int, val signatures: Int)

    private fun snapshot(id: String) = store.read {
        Snapshot(instance(id), steps(id).sortedBy { it.id }, trace(id).size, stepRuns(id).size, controlEvents(id).size, signatures(id).size)
    }

    private fun started(): String {
        val id = engine.createInstance(spec, emptyMap())
        engine.pumpUntilQuiet()
        assertEquals("A", engine.waitingSteps(id).single().stepOid)
        return id
    }

    @Test
    fun aThrowInsideSubmitIsEngineErrorAndWritesNothing() {
        val id = started()
        val waiting = engine.waitingSteps(id).single()
        assertEquals(StepType.USER_INTERACTION, waiting.stepType)
        val before = snapshot(id)
        store.failure = { IllegalStateException("disk on fire") }

        val out = engine.submit(id, "A", UserAction("submit"), expectedStepRowId = waiting.stepRowId, expectedStartedAt = waiting.startedAt)
        assertEquals(SubmitOutcome.Rejected(ENGINE_ERROR, "disk on fire"), out)
        assertEquals(before, snapshot(id), "the transaction rolled back")

        store.failure = null
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "A", UserAction("submit")))
        engine.pumpUntilQuiet()
        assertEquals("B", engine.waitingSteps(id).single().stepOid)
    }

    @Test
    fun aMessagelessExceptionReportsItsClassName() {
        val id = started()
        store.failure = { IllegalStateException() }
        assertEquals(SubmitOutcome.Rejected(ENGINE_ERROR, "IllegalStateException"), engine.submit(id, "A", UserAction("submit")))
    }

    @Test
    fun controlVerbsAndStopFromStepMapToo() {
        val id = started()
        val rowId = engine.waitingSteps(id).single().stepRowId
        val before = snapshot(id)
        // A store whose control-event insert throws after writing (the status flip is already in the transaction).
        val failing = object : EngineStore {
            override fun <T> read(block: StoreTx.() -> T): T = store.inner.read(block)
            override fun <T> transaction(block: StoreTx.() -> T): T = store.inner.transaction {
                val outer = this
                object : StoreTx by outer {
                    override fun appendControlEvent(row: ControlEventRow) {
                        outer.appendControlEvent(row)
                        throw IllegalArgumentException("event refused")
                    }
                }.block()
            }
        }
        val e2 = MissionEngine(failing, FakeClock(T0), GraalScriptRunner(), zone = ZoneOffset.UTC)
        assertEquals(SubmitOutcome.Rejected(ENGINE_ERROR, "event refused"), e2.stop(id, reason = "r"))
        assertEquals(SubmitOutcome.Rejected(ENGINE_ERROR, "event refused"), e2.abort(id))
        assertEquals(SubmitOutcome.Rejected(ENGINE_ERROR, "event refused"), e2.stopFromStep(id, rowId))
        assertEquals(before, snapshot(id), "no control event and no status change survived")
    }

    @Test
    fun theSignatureRefusalCodesAreFixed() {
        assertEquals(
            setOf("SIGNATURE_REQUIRED", "SIGNATURE_CANCELLED", "SIGNATURE_NO_DEVICE_LOCK", "SIGNATURE_LOCKOUT", "SIGNATURE_UNAVAILABLE"),
            SignatureCodes.ALL,
        )
        assertEquals(SignatureCodes.REQUIRED, SIGNATURE_REQUIRED)
        assertEquals("ENGINE_ERROR", ENGINE_ERROR)
    }

    @Test
    fun anErrorIsNotCaught() {
        val id = started()
        store.failure = { Fatal() }
        assertThrows(Fatal::class.java) { engine.submit(id, "A", UserAction("submit")) }
        store.failure = null
        assertTrue(engine.waitingSteps(id).any { it.stepOid == "A" }, "rolled back")
    }
}
