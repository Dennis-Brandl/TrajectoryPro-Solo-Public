package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.testkit.ConformanceSuite
import com.trajectorypro.solo.engine.testkit.ExecutionHarness
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The engine must not depend on store iteration order (StoreTx promises none for list reads):
 * a store that returns every unordered list REVERSED yields the same traces and claim order.
 */
class OrderingTest {
    private class ReversedStore(val inner: InMemoryEngineStore = InMemoryEngineStore()) : EngineStore {
        override fun <T> transaction(block: StoreTx.() -> T): T = inner.transaction {
            val tx = object : StoreTx by this {
                override fun steps(instanceId: String) = this@transaction.steps(instanceId).reversed()
                override fun instancesByStatus(statuses: Set<String>) = this@transaction.instancesByStatus(statuses).reversed()
                override fun stepRuns(instanceId: String) = this@transaction.stepRuns(instanceId).reversed()
            }
            tx.block()
        }
    }

    private fun fixture(id: String) = ConformanceSuite.load("execution").single { it.testId == id }
    private fun engine(store: EngineStore, clock: FakeClock) = MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC)

    @Test
    fun linearTracesIdenticalUnderReversedIteration() {
        for (n in 1..5) {
            val f = ConformanceSuite.load("execution").single { it.testId == "exec-linear-00$n" }
            val store = ReversedStore()
            val engine = engine(store, FakeClock(ExecutionHarness.START_MS))
            val id = engine.createInstance(f.workflow, emptyMap())
            engine.pumpUntilQuiet()
            f.userActions.forEachIndexed { i, ua ->
                engine.submit(id, ua.stepOid, UserAction(ua.action, ua.formValues, ua.buttonOutput), i)
                engine.pumpUntilQuiet()
            }
            val actual = assembleReferenceTrace(store.inner.transaction { trace(id) }.sortedBy { it.id }, SpecJson.parseElement(f.workflow))
            assertNull(ExecutionHarness.compareTrace(f.expected.executionTrace!!, actual), f.testId)
            assertEquals("completed", engine.instance(id)!!.status, f.testId)
        }
    }

    @Test
    fun queuedClaimOrderIsOldestQueuedAtFirst() {
        val store = ReversedStore()
        val clock = FakeClock(ExecutionHarness.START_MS)
        val engine = engine(store, clock)
        val wf = fixture("exec-linear-002").workflow
        val a = engine.createInstance(wf, emptyMap())
        clock.advance(1)
        val b = engine.createInstance(wf, emptyMap())
        assertEquals(true, engine.runOnce())
        assertEquals("running", engine.instance(a)!!.status)
        assertEquals("queued", engine.instance(b)!!.status)
    }

    /** A running instance with READY rows inserted in the given order (seq = insertion order). */
    private fun seedRunning(store: InMemoryEngineStore, wf: JsonElement, id: String, label: String, updatedAt: Long, readyOids: List<String>) {
        val spec = wf as JsonObject
        store.transaction {
            insertInstance(InstanceRow(
                id = id, runtimeLabel = label, masterOid = "m", masterName = "m", masterVersion = "1", masterState = "Approved",
                status = "running", triggeredBy = "manual", specJson = spec, startingParams = null,
                propertyStore = JsonObject(emptyMap()), engineState = JsonObject(emptyMap()),
                queuedAt = 0, startedAt = 0, endedAt = null, updatedAt = updatedAt, scheduleItemRunId = null, scheduleLabel = null,
            ))
            for (oid in readyOids) upsertStep(StepRow(
                id = "$id-$oid", instanceId = id, stepOid = oid, contextPath = "", state = "READY", startedAt = null,
                wakeAt = null, stepParams = JsonObject(emptyMap()), nodeOid = spec["oid"].toString().trim('"'),
                stepType = "END", createdAt = 0, updatedAt = 0,
            ))
        }
    }

    @Test
    fun readyClaimOrderIsOldestUpdatedAtThenReadyRowSeq() {
        val store = ReversedStore()
        val engine = engine(store, FakeClock(ExecutionHarness.START_MS))
        val wf = fixture("exec-linear-004").workflow // has two END steps: step-end-yes, step-end-no
        seedRunning(store.inner, wf, "newer", "RW-a", updatedAt = 20, readyOids = listOf("step-end-no", "step-end-yes"))
        seedRunning(store.inner, wf, "older", "RW-b", updatedAt = 10, readyOids = listOf("step-end-no", "step-end-yes"))

        assertEquals(true, engine.runOnce())
        val olderTrace = store.inner.transaction { trace("older") }
        assertEquals(listOf("step-end-no:COMPLETED"), olderTrace.map { "${it.stepOid}:${it.state}" })
        assertEquals(emptyList<Any>(), store.inner.transaction { trace("newer") })
    }
}
