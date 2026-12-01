package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import com.trajectorypro.solo.engine.store.EnvHolderRow
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Reference `435b2445` / `b512e2fa` (MissionEngine/test/set-capacity.test.ts): the operator changes a resource's
 * shares, count or names; the new room is granted to the waiting runs at once, in arrival order.
 */
internal class SetCapacityTest : EngineTestBase() {
    private fun seed(vararg rows: EnvResourceRow, waiters: List<EnvWaiterRow> = emptyList(), holders: List<EnvHolderRow> = emptyList()) =
        editRegistry {
            copy(
                resources = resources + rows.associateBy { it.key },
                waiters = this.waiters + waiters, holders = this.holders + holders,
                nextWaiterId = (waiters.maxOfOrNull { it.id } ?: 0) + 1, nextHolderId = (holders.maxOfOrNull { it.id } ?: 0) + 1,
            )
        }

    private fun res(name: String, type: String, useLimit: Int? = null, inUse: Int = 0, pool: List<String> = emptyList(), free: List<String> = emptyList()) =
        EnvResourceRow("env:$name", "env", name, type, useLimit, pool, free, inUse)

    private fun waiter(id: Long, key: String, instance: String) = EnvWaiterRow(id, key, instance, "s-$instance", "acquire", amount = 1)

    @Test
    fun raisingACountGrantsTheQueuedWaiterAtOnceAndStampsTheTime() {
        seed(res("Scales", ResourceType.COUNTABLE, useLimit = 1, inUse = 1), waiters = listOf(waiter(1, "env:Scales", "b")))
        val out = engine.setResourceCapacity("env:Scales", useLimit = 2, actor = "dennis")
        val r = resourceRow("env:Scales")
        assertEquals(2 to 2, r.useLimit to r.inUse)
        assertNotNull(r.capacitySetAt)
        assertTrue(waiterRows().single().granted)
        assertEquals(listOf("b"), out.affectedInstanceIds)
        assertEquals("set-capacity \"env:Scales\" to limit 2", out.summary)
        val log = registry().log.single()
        assertEquals("set-capacity" to "dennis", log.verb to log.actor)
    }

    @Test
    fun loweringSharesBelowWhatIsInUseKeepsTheHoldsAndGrantsNothing() {
        seed(res("Oven", ResourceType.BINARY_SHARED, useLimit = 4, inUse = 3), waiters = listOf(waiter(1, "env:Oven", "b")))
        engine.setResourceCapacity("env:Oven", useLimit = 2)
        val r = resourceRow("env:Oven")
        assertEquals(2 to 3, r.useLimit to r.inUse)
        assertFalse(waiterRows().single().granted)
    }

    @Test
    fun addingANameGrantsItToTheQueuedWaiterAndARemovedHeldNameIsRetired() {
        seed(res("Docks", ResourceType.NAMED_POOL, pool = listOf("D1")), waiters = listOf(waiter(1, "env:Docks", "b")))
        engine.setResourceCapacity("env:Docks", names = listOf(" North ", "South"))
        val r = resourceRow("env:Docks")
        assertEquals(listOf("North", "South"), r.poolNames)
        assertFalse("D1" in r.availableNames)
        val w = waiterRows().single()
        assertTrue(w.granted)
        assertTrue(w.grantedName in listOf("North", "South"))
        assertEquals(1, r.availableNames.size)
        assertEquals("set-capacity \"env:Docks\" to names [North, South]", registry().log.single().summary)
    }

    @Test
    fun refusalsWriteNothing() {
        seed(
            res("Bell", ResourceType.SYNC), res("Printer", ResourceType.BINARY_EXCLUSIVE),
            res("Scales", ResourceType.COUNTABLE, useLimit = 2), res("Docks", ResourceType.NAMED_POOL, pool = listOf("D1"), free = listOf("D1")),
        )
        fun code(key: String, useLimit: Int? = null, names: List<String>? = null) =
            assertThrows<ResourceVerbException> { engine.setResourceCapacity("env:$key", useLimit, names) }.code
        assertEquals("RESOURCE_NOT_FOUND", code("Nope", useLimit = 2))
        assertEquals("NOT_SUPPORTED", code("Bell", useLimit = 2))
        assertEquals("NOT_SUPPORTED", code("Printer", useLimit = 2))
        assertEquals("VALIDATION", code("Scales", names = listOf("A")))
        assertEquals("VALIDATION", code("Scales"))
        assertEquals("VALIDATION", code("Docks", useLimit = 3))
        for (n in listOf(0, -1)) assertEquals("VALIDATION", code("Scales", useLimit = n))
        assertEquals("VALIDATION", code("Docks", names = emptyList()))
        assertEquals("VALIDATION", code("Docks", names = listOf("A", " A")))
        assertEquals("VALIDATION", code("Docks", names = listOf("  ")))
        assertEquals("VALIDATION", code("Docks", names = listOf("x".repeat(201))))
        assertEquals("VALIDATION", code("Docks", names = (0..500).map { "D$it" }))
        val s = resourceRow("env:Scales")
        assertEquals(2, s.useLimit)
        assertNull(s.capacitySetAt, "a refusal writes nothing")
        assertEquals(emptyList<Any>(), registry().log)
    }

    @Test
    fun theRefusalMessagesSayWhatIsWrong() {
        seed(res("Scales", ResourceType.COUNTABLE, useLimit = 2), res("Docks", ResourceType.NAMED_POOL, pool = listOf("D1"), free = listOf("D1")))
        fun msg(key: String, useLimit: Int? = null, names: List<String>? = null) =
            assertThrows<ResourceVerbException> { engine.setResourceCapacity("env:$key", useLimit, names) }.message
        assertEquals("the number must be a whole number of at least 1", msg("Scales", useLimit = 0))
        assertEquals("\"Scales\" takes a number, not names", msg("Scales", names = listOf("A")))
        assertEquals("\"Docks\" takes names, not a number", msg("Docks", useLimit = 1))
        assertEquals("\"A\" is listed twice", msg("Docks", names = listOf("A", "A")))
        assertEquals("a name cannot be blank", msg("Docks", names = listOf("A", " ")))
        assertEquals("a named resource needs at least one name", msg("Docks", names = emptyList()))
    }

    @Test
    fun aRemovedHeldNameIsRetiredAndItsLaterReleaseDiscardsIt() {
        seed(
            res("Docks", ResourceType.NAMED_POOL, pool = listOf("D1")),
            holders = listOf(EnvHolderRow(1, "env:Docks", "a", "s-a", 1, "D1")),
        )
        engine.setResourceCapacity("env:Docks", names = listOf("North"))
        editRegistry { copy(waiters = waiters + waiter(1, "env:Docks", "b"), nextWaiterId = 2) }
        engine.releaseHolder("env:Docks", 1)
        val r = resourceRow("env:Docks")
        assertEquals(listOf("North"), r.poolNames)
        assertFalse("D1" in r.availableNames)
        assertFalse("D1" in registry().waiters.filter { it.granted }.map { it.grantedName })
    }

    @Test
    fun aHeldNameRemovedAndThenAddedBackStaysHeld() {
        // D1 held by a (holder row), D2 held with no holder row (untracked); nothing free, b waits.
        seed(
            res("Docks", ResourceType.NAMED_POOL, pool = listOf("D1", "D2")),
            waiters = listOf(waiter(1, "env:Docks", "b")),
            holders = listOf(EnvHolderRow(1, "env:Docks", "a", "s-a", 1, "D1")),
        )
        engine.setResourceCapacity("env:Docks", names = listOf("D2"))
        engine.setResourceCapacity("env:Docks", names = listOf("D1", "D2"))
        assertEquals(emptyList<String>(), resourceRow("env:Docks").availableNames)
        assertFalse(waiterRows().single().granted)
    }

    // ── end to end: a real waiting run goes on once the count is raised ──

    private val envPool =
        """{"local_id":"env-pool-lib","oid":"env-pool","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],""" +
            """"resource_property_specifications":[{"name":"Pool","resource_type":"binary shared use with pool limits","use_limit":1}]}"""
    private val cmd = { type: String -> """{"command_type":"$type","resource_name":"Pool","resource_source_oid":"env-pool"}""" }
    private fun park(oid: String) = wf(
        oid,
        listOf(step("s1", "START"), step("ui", "USER_INTERACTION", """"resource_command_specifications":[${cmd("Acquire")},${cmd("Release")}]"""), step("e1", "END")),
        listOf(conn("s1", "ui"), conn("ui", "e1")),
        """"environment_specifications":[$envPool]""",
    )

    @Test
    fun aWaitingRunGoesOnWhenTheSharesAreRaisedAndAReImportKeepsTheNewNumber() {
        importEnv(envPool)
        val a = run(park("wf-a"))
        val b = run(park("wf-b"))
        assertEquals(StepState.WAITING_USER, state(a, "ui"))
        assertEquals(StepState.READY, state(b, "ui"), "1 share, taken")

        val out = engine.setResourceCapacity("env-pool:Pool", useLimit = 2)
        assertEquals(listOf(b), out.affectedInstanceIds)
        pump()
        assertEquals(StepState.WAITING_USER, state(b, "ui"), "the new share went to the waiting run")
        assertEquals(2, resourceRow("env-pool:Pool").inUse)

        importEnv(envPool.replace("1.0.0", "2.0.0"))
        assertEquals(2, resourceRow("env-pool:Pool").useLimit, "a re-import keeps the device's number")
    }
}
