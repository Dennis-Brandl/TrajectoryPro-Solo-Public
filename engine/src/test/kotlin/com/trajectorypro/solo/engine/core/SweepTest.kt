package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** C.8.4 retention sweep (sweep.ts `runSweep`) and the registry-log cap. */
internal class SweepTest : EngineTestBase() {
    private val hour = 3_600_000L
    private val envPrinter = """{"local_id":"env-lib","oid":"env-p","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Printer","resource_type":"binary exclusive use"}]}"""

    private fun quick(oid: String) = wf(oid, listOf(step("s1", "START"), step("e1", "END")), listOf(conn("s1", "e1")))
    private fun parked(oid: String) =
        wf(oid, listOf(step("s1", "START"), step("ui", "USER_INTERACTION"), step("e1", "END")), listOf(conn("s1", "ui"), conn("ui", "e1")))

    /** START -> MATH (Acquire Printer, never released) -> END: completes still holding the printer. */
    private val holdSpec = wf(
        "wf-hold",
        listOf(step("s1", "START"), step("x", "MATH", """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Printer","resource_source_oid":"env-p"}]"""), step("e1", "END")),
        listOf(conn("s1", "x"), conn("x", "e1")),
        """"environment_specifications":[$envPrinter]""",
    )

    private fun inst(id: String) = engine.instance(id)

    @Test
    fun completedInstanceOlderThanRetentionIsDeletedAndItsHistoryAndLabelSurvive() {
        val id = run(quick("wf-old"))
        val label = inst(id)!!.runtimeLabel
        assertEquals("completed", inst(id)!!.status)
        clock.advance(hour + 1)

        assertEquals(1, engine.sweepFinished())

        assertNull(inst(id))
        assertEquals(0, store.read { steps(id).size + trace(id).size })
        assertEquals("completed", store.read { history(id) }?.finalState)
        assertTrue(store.read { runtimeLabelExists(label) })
    }

    @Test
    fun youngerAndRunningInstancesSurvive() {
        val running = run(parked("wf-park"))
        assertEquals("running", inst(running)!!.status)
        val old = run(quick("wf-old"))
        clock.advance(hour + 1)
        val young = run(quick("wf-young"))
        clock.advance(hour - 1) // young ended exactly hour - 1 ago

        assertEquals(1, engine.sweepFinished())

        assertNull(inst(old))
        assertNotNull(inst(young))
        assertEquals("running", inst(running)!!.status)
    }

    @Test
    fun completedInstanceThatStillOwnsAnEnvironmentHoldSurvives() {
        importEnv(envPrinter)
        val holder = run(holdSpec)
        assertEquals("completed", inst(holder)!!.status)
        assertEquals(listOf(holder), holderRows("env-p:Printer").map { it.instanceId })
        val plain = run(quick("wf-plain"))
        clock.advance(10 * hour)

        assertEquals(1, engine.sweepFinished())

        assertNotNull(inst(holder))
        assertNull(inst(plain))
        assertEquals(listOf(holder), holderRows("env-p:Printer").map { it.instanceId })
    }

    @Test
    fun deletedInstancesLoseTheirRegistryWaitersInTheSameTransaction() {
        val id = run(quick("wf-old"))
        store.transaction {
            val reg = envResources()
            saveEnvResources(reg.copy(
                waiters = listOf(
                    com.trajectorypro.solo.engine.store.EnvWaiterRow(1, "env-p:Printer", id, "x", "acquire"),
                    com.trajectorypro.solo.engine.store.EnvWaiterRow(2, "env-p:Printer", "someone-else", "x", "acquire"),
                ),
                nextWaiterId = 3,
            ))
        }
        clock.advance(hour + 1)

        assertEquals(1, engine.sweepFinished())

        assertEquals(listOf("someone-else"), waiterRows().map { it.instanceId })
    }

    @Test
    fun batchSizeAndMaxBatchesBoundOneRun() {
        val ids = (1..5).map { run(quick("wf-$it")).also { clock.advance(1) } }
        clock.advance(hour + 1)

        assertEquals(2, engine.sweepFinished(batchSize = 2, maxBatches = 1))
        assertEquals(listOf(false, false, true, true, true), ids.map { inst(it) != null }, "oldest first")

        assertEquals(3, engine.sweepFinished(batchSize = 2, maxBatches = 10))
        assertTrue(ids.all { inst(it) == null })
        assertEquals(0, engine.sweepFinished())
    }

    @Test
    fun registryLogKeepsOnlyTheNewestEntries() {
        importEnv(envPrinter)
        repeat(600) { i ->
            clock.advance(1)
            engine.resetResource("env-p:Printer", actor = "op-$i")
        }
        val log = registry().log
        assertEquals(REGISTRY_LOG_RETAIN, log.size)
        assertEquals(500, REGISTRY_LOG_RETAIN)
        assertEquals("op-100", log.first().actor)
        assertEquals("op-599", log.last().actor)
    }
}
