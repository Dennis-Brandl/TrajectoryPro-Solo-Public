package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import com.trajectorypro.solo.engine.store.EnvHolderRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Plan 9: the operator can release capacity that no holder accounts for (Commander's untracked release), through
 * the public [EnvResourceRegistry.untrackedCapacity] read and [MissionEngine.releaseUntracked].
 */
internal class ReleaseUntrackedTest : EngineTestBase() {
    private val slots = "env-c:Slots"
    private val bays = "env-n:Bays"

    private fun env(oid: String, res: String) =
        """{"local_id":"$oid-lib","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[$res]}"""

    private fun seed() {
        importEnv(env("env-c", """{"name":"Slots","resource_type":"countable use with pool limits","use_limit":5}"""))
        importEnv(env("env-n", """{"name":"Bays","resource_type":"named pool","names":["A","B","C"]}"""))
        // As a crash leaves it: 4 of Slots counted with one holder of 1; A and B held with only A tracked.
        editRegistry {
            copy(
                resources = resources +
                    (slots to resources.getValue(slots).copy(inUse = 4)) +
                    (bays to resources.getValue(bays).copy(availableNames = listOf("C"))),
                holders = holders + EnvHolderRow(1, slots, "gone-1", "s", 1, null) + EnvHolderRow(2, bays, "gone-2", "s", 1, "A"),
                nextHolderId = 3,
            )
        }
    }

    @Test
    fun countedUntrackedUnitsAreReleasedUpToWhatNoHolderExplains() {
        seed()
        assertEquals(UntrackedCapacity(3, emptyList()), registry().untrackedCapacity(slots))
        engine.releaseUntracked(slots, amount = 2, actor = "dennis")
        assertEquals(2, resourceRow(slots).inUse)
        assertEquals(listOf(1L), holderRows(slots).map { it.id }, "the holder is untouched")
        assertEquals(UntrackedCapacity(1, emptyList()), registry().untrackedCapacity(slots))
        val e = assertThrows<ResourceVerbException> { engine.releaseUntracked(slots, amount = 2) }
        assertEquals("NOTHING_TO_RELEASE", e.code)
        assertEquals(2, resourceRow(slots).inUse, "a refused release changes nothing")
    }

    @Test
    fun aNamedPoolReleasesOnlyAnUntrackedName() {
        seed()
        assertEquals(UntrackedCapacity(1, listOf("B")), registry().untrackedCapacity(bays))
        assertEquals("NOTHING_TO_RELEASE", assertThrows<ResourceVerbException> { engine.releaseUntracked(bays, poolName = "A") }.code)
        engine.releaseUntracked(bays, poolName = "B")
        assertTrue("B" in resourceRow(bays).availableNames)
        assertEquals(UntrackedCapacity(0, emptyList()), registry().untrackedCapacity(bays))
    }

    @Test
    fun anUnknownKeyHasNothingUntracked() {
        assertEquals(UntrackedCapacity(0, emptyList()), registry().untrackedCapacity("env-x:Nope"))
    }
}
