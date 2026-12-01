package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import com.trajectorypro.solo.engine.store.EnvHolderRow
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Reference `b512e2fa`: a named-pool name that a run still holds, dropped by one environment import and added back
 * by a later one, must stay held. It is not handed out a second time. A same-type re-import keeps the names
 * (reference `78c5cb9b`), so here the roster changes through a type change: named pool, then countable, then named
 * pool again. A capacity change on the device (`freeNamesAfter` too) is the other way.
 */
internal class HeldNameReimportTest : EngineTestBase() {
    private val docks = "env-n:Docks"

    /** Docks as a named pool with [names], or, with no names, as a countable resource of 2. */
    private fun env(version: String, names: List<String>?) =
        """{"local_id":"env-n-lib","oid":"env-n","version":"$version","last_modified_date":"2026-01-01","included_actions":[],""" +
            """"resource_property_specifications":[{"name":"Docks",""" +
            (if (names == null) """"resource_type":"countable use with pool limits","use_limit":2}]}"""
            else """"resource_type":"named pool","names":[${names.joinToString(",") { "\"$it\"" }}]}]}""")

    @Test
    fun aHeldNameRemovedAndAddedBackStaysHeld() {
        importEnv(env("1.0.0", listOf("D1", "D2")))
        editRegistry {
            copy(
                resources = resources + (docks to resources.getValue(docks).copy(availableNames = listOf("D2"))),
                holders = holders + EnvHolderRow(1, docks, "run-1", "s", 1, "D1"),
                nextHolderId = 2,
            )
        }
        importEnv(env("1.1.0", null))
        assertEquals(emptyList<String>(), resourceRow(docks).availableNames)
        importEnv(env("1.2.0", listOf("D1", "D2", "D3")))
        assertEquals(listOf("D2", "D3"), resourceRow(docks).availableNames, "D1 is still held by run-1; D3 is new and free")
    }

    @Test
    fun aNameGrantedToAWaiterIsAlsoHeld() {
        importEnv(env("1.0.0", listOf("D1", "D2")))
        editRegistry {
            copy(
                resources = resources + (docks to resources.getValue(docks).copy(availableNames = listOf("D2"))),
                waiters = waiters + EnvWaiterRow(1, docks, "run-2", "s", "acquire", granted = true, grantedName = "D1"),
                nextWaiterId = 2,
            )
        }
        importEnv(env("1.1.0", null))
        importEnv(env("1.2.0", listOf("D1", "D2")))
        assertEquals(listOf("D2"), resourceRow(docks).availableNames)
    }

    @Test
    fun aRemovedNameNobodyHoldsComesBackFree() {
        importEnv(env("1.0.0", listOf("D1", "D2")))
        importEnv(env("1.1.0", null))
        importEnv(env("1.2.0", listOf("D1", "D2")))
        assertEquals(listOf("D1", "D2"), resourceRow(docks).availableNames)
    }
}
