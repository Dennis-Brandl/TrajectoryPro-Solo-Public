package com.trajectorypro.solo.scheduling

import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.ports.ScheduleRunEnding
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The test-side ports every later JVM scheduling test drives: [EngineAdapter] over a real engine, and [FakeCatalog]. */
internal class EngineAdapterTest {
    private val engine = EngineAdapter()

    @Test
    fun aCreatedRunIsQueuedWithItsLinkAndEndsWithItsValues() {
        val spec = EngineAdapter.passThroughSpec("wf-out", params = listOf("Lot"), outputs = mapOf("Out" to "Lot"))
        val run = engine.createRun(spec, mapOf("Lot" to "L-7"), itemRunId = "ir-1", scheduleLabel = "RS-1 / occurrence 1")
        val row = engine.engine.instance(run.instanceId)!!
        assertEquals("queued", row.status)
        assertEquals("schedule", row.triggeredBy)
        assertEquals("ir-1", row.scheduleItemRunId)
        assertEquals("RS-1 / occurrence 1", row.scheduleLabel)
        assertEquals(row.runtimeLabel, run.runtimeLabel)
        assertTrue(engine.exists(run.instanceId))
        assertNull(engine.ending(run.instanceId))

        engine.pump()
        assertEquals(
            ScheduleRunEnding("completed", mapOf("Lot" to "L-7"), mapOf("Out" to "L-7"), engine.clock.nowMs, run.runtimeLabel, engine.clock.nowMs),
            engine.ending(run.instanceId),
        )
        assertFalse(engine.exists("00000000-0000-0000-0000-000000000000"))
    }

    @Test
    fun aScriptStepErrorsBecauseTheAdapterHasNoScriptRunner() {
        val run = engine.createRun(EngineAdapter.scriptSpec("wf-script"), emptyMap(), "ir-2", "RS-1 / occurrence 1")
        engine.pump()
        assertEquals("errored", engine.ending(run.instanceId)!!.finalState)
    }

    @Test
    fun aWaitingRunStaysLiveUntilItsStepIsSubmitted() {
        val run = engine.createRun(EngineAdapter.waitSpec("wf-wait"), emptyMap(), "ir-3", "RS-1 / occurrence 1")
        engine.pump()
        assertNull(engine.ending(run.instanceId))
        engine.submitWaiting(run.instanceId)
        assertEquals("completed", engine.ending(run.instanceId)!!.finalState)
    }

    @Test
    fun fakeCatalogListsVersionsAndOneOptionPerLineage() {
        val c = FakeCatalog()
        fun wf(id: Long, oid: String, version: String, state: String) = CatalogWorkflow(
            id, oid, "N-$oid", version, state, JsonObject(emptyMap()), needsV2 = false, startingParams = emptyList(), outputs = emptyList(),
        )
        c.add(wf(1, "a", "1.0.0", "Effective"))
        c.add(wf(2, "a", "2.0.0", "Draft"))
        c.add(wf(3, "b", "1.0.0", "InTest"))
        c.add(wf(4, "b", "1.1.0", "Approved"))
        assertEquals(listOf(1L, 2L), c.versions("a").map { it.libraryMasterId })
        assertEquals(emptyList<CatalogWorkflow>(), c.versions("zz"))
        assertEquals(listOf(1L, 4L), c.options().map { it.libraryMasterId })
    }
}
