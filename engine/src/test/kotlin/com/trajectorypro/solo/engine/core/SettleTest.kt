package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.testkit.ConformanceSuite
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.HistoryRow
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SettleTest {
    /** Delegates to a real store; optionally throws right AFTER a history row was inserted. */
    private class FailAfterHistoryStore(val inner: InMemoryEngineStore = InMemoryEngineStore()) : EngineStore {
        var failAfterHistory = false
        var historyInserts = 0

        override fun <T> transaction(block: StoreTx.() -> T): T = inner.transaction {
            val tx = object : StoreTx by this {
                override fun insertHistory(row: HistoryRow) {
                    this@transaction.insertHistory(row)
                    historyInserts++
                    if (failAfterHistory) {
                        failAfterHistory = false // one-shot: the start retry (recoverFailedStart) then succeeds
                        throw IllegalStateException("simulated failure after history insert")
                    }
                }
            }
            tx.block()
        }
    }

    private fun workflow(id: String) = ConformanceSuite.load("execution").single { it.testId == id }.workflow

    private fun engine(store: EngineStore, clock: FakeClock = FakeClock(1_767_225_600_000L)) =
        MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC)

    @Test
    fun completedRunWritesExactlyOneHistoryRowAtomicallyWithStatus() {
        val store = FailAfterHistoryStore()
        val engine = engine(store)
        val id = engine.createInstance(workflow("exec-linear-001"), emptyMap())

        // The START->END cascade settles inside the start unit; fail right after the history insert.
        // One unit: the start transaction rolls back whole, and recoverFailedStart counts the attempt.
        store.failAfterHistory = true
        assertTrue(engine.runOnce())
        assertEquals(1, store.historyInserts, "settle reached the history insert")
        assertEquals("queued", engine.instance(id)!!.status, "status change rolled back with the history row")
        assertNull(store.inner.transaction { history(id) }, "history row rolled back with the status change")
        assertEquals(emptyList<Any>(), store.inner.transaction { trace(id) })
        assertEquals(JsonPrimitive(1), engine.instance(id)!!.engineState["startAttempts"], "the failed start was counted")

        // The retry (no fault now): exactly one history row, in the same tx as the status.
        engine.pumpUntilQuiet()
        val row = engine.instance(id)!!
        assertEquals("completed", row.status)
        assertEquals("completed", row.finalState)
        assertNotNull(row.endedAt)
        val h = store.inner.transaction { history(id) }!!
        assertEquals("completed", h.finalState)
        assertEquals(row.runtimeLabel, h.runtimeLabel)
        assertEquals(row.endedAt, h.finishedAt)
        assertEquals(2, store.historyInserts)

        // Nothing more to do; a later settle attempt is a no-op (first terminal wins).
        engine.pumpUntilQuiet()
        assertEquals(2, store.historyInserts)
    }

    @Test
    fun historyCarriesReferenceTraceStepNamesAndSnapshots() {
        val store = InMemoryEngineStore()
        val engine = engine(store)
        val id = engine.createInstance(workflow("exec-linear-002"), emptyMap())
        engine.pumpUntilQuiet()
        assertEquals(listOf("step-ui"), engine.waitingSteps(id).map { it.stepOid })
        val ok = engine.submit(id, "step-ui", UserAction("submit", mapOf("name" to JsonPrimitive("Alice"))))
        assertEquals(SubmitOutcome.Accepted, ok)

        val h = store.transaction { history(id) }!!
        assertEquals("RW-1", h.runtimeLabel)
        assertEquals(1, h.runtimeNumber)
        val trace = h.trace.map { e -> (e as JsonObject).let { it["step_oid"]!!.jsonPrimitive.content + ":" + it["state"]!!.jsonPrimitive.content } }
        assertEquals(listOf("step-start:COMPLETED", "step-ui:EXECUTING", "step-ui:COMPLETED", "step-end:COMPLETED"), trace)
        assertEquals("0", (h.trace[2] as JsonObject)["after_action"]!!.jsonPrimitive.content)
        assertEquals("ui", h.stepNames!!["step-ui"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("Alice"), h.properties!!["UserResponse.Value"])
        // auto action index came from userActionCounter (0); one step_run per completed step.
        val runs = store.transaction { stepRuns(id) }
        assertEquals(listOf("step-start", "step-ui", "step-end"), runs.map { it.stepOid })
        assertEquals("user", runs[1].performedByKind)
        assertEquals("completed", runs.last().result)
    }

    /** exec-linear-002 plus a value property `UserResponse.Value = preset` (the form's bound key). */
    private fun presetWorkflow(): JsonObject {
        val wf = workflow("exec-linear-002") as JsonObject
        val vp = kotlinx.serialization.json.Json.parseToJsonElement(
            """[{"name":"UserResponse","entries":[{"name":"Value","value":"preset"}]}]""",
        )
        return JsonObject(wf + ("value_property_specifications" to vp))
    }

    private fun outputSnapshot(formValues: Map<String, kotlinx.serialization.json.JsonElement>?): JsonObject? {
        val store = InMemoryEngineStore()
        val engine = engine(store)
        val id = engine.createInstance(presetWorkflow(), emptyMap())
        engine.pumpUntilQuiet()
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "step-ui", UserAction("submit", formValues)))
        val h = store.transaction { history(id) }!!
        val fromHistory = (h.stepParams!!["step-ui"] as JsonObject)["outputParameters"] as JsonObject
        val run = store.transaction { stepRuns(id) }.single { it.stepOid == "step-ui" }
        assertEquals(fromHistory, run.outputParameters)
        return fromHistory
    }

    @Test
    fun emptyFormValuesAreGivenAndSnapshotBoundFormKeys() {
        // submit.ts: `{}` is truthy, so the form-element loop copies the bound key's current value.
        assertEquals(JsonObject(mapOf("UserResponse.Value" to JsonPrimitive("preset"))), outputSnapshot(emptyMap()))
        // form_values absent: the loop does not run.
        assertEquals(JsonObject(emptyMap()), outputSnapshot(null))
    }

    @Test
    fun lockEntryIsPrunedOnceTheInstanceIsTerminal() {
        val engine = engine(InMemoryEngineStore())
        val id = engine.createInstance(workflow("exec-linear-002"), emptyMap())
        engine.pumpUntilQuiet()
        assertEquals(1, engine.lockEntryCount())
        engine.submit(id, "step-ui", UserAction("submit"))
        assertEquals("completed", engine.instance(id)!!.status)
        assertEquals(0, engine.lockEntryCount())
    }

    @Test
    fun submitRejectsUnknownAndNotWaitingSteps() {
        val engine = engine(InMemoryEngineStore())
        val id = engine.createInstance(workflow("exec-linear-002"), emptyMap())
        engine.pumpUntilQuiet()
        assertEquals(SubmitOutcome.Rejected("STEP_NOT_FOUND", "Step nope not found"), engine.submit(id, "nope", UserAction("submit")))
        engine.submit(id, "step-ui", UserAction("submit"))
        assertEquals("completed", engine.instance(id)!!.status)
        assertEquals(
            SubmitOutcome.Rejected("NOT_RUNNING", "workflow_instance $id is not running"),
            engine.submit(id, "step-ui", UserAction("submit")),
        )
    }

    @Test
    fun invalidSpecSettlesErroredWithInstanceLevelTrace() {
        val store = InMemoryEngineStore()
        val engine = engine(store)
        val bad = ConformanceSuite.load("validation").first { !it.expected.valid }.workflow
        val id = engine.createInstance(bad, emptyMap())
        engine.pumpUntilQuiet()
        assertEquals("errored", engine.instance(id)!!.status)
        val t = store.transaction { trace(id) }.single()
        assertNull(t.stepOid)
        assertEquals("ERRORED", t.state)
        assertEquals("errored", store.transaction { history(id) }!!.finalState)
    }
}
