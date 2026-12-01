package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.AcquireResult
import com.trajectorypro.solo.engine.core.GrantEntry
import com.trajectorypro.solo.engine.core.InMemoryResourceManager
import com.trajectorypro.solo.engine.core.ReceiveResult
import com.trajectorypro.solo.engine.core.localeCompare
import com.trajectorypro.solo.engine.core.sortActivationCommands
import com.trajectorypro.solo.engine.core.splitResourceCommands
import com.trajectorypro.solo.engine.spec.ResourceCommand
import com.trajectorypro.solo.engine.spec.ResourceProperty
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Port of MissionEngine/test/resources.test.ts (InMemoryResourceManager, splitResourceCommands,
 * sortActivationCommands, the toJSON/fromJSON round trip). `getSnapshot()` is not ported (it
 * feeds the Commander's summary strings); the round-trip tests compare the serialized JSON instead.
 */
internal class ResourceManagerTest {
    private val granted = AcquireResult(true)
    private val denied = AcquireResult(false)

    private fun mgr(key: String, type: String, limit: Int? = null, names: List<String>? = null) = InMemoryResourceManager().apply {
        registerResource(key, ResourceProperty(name = key.substringAfter(':'), resourceType = type, useLimit = limit?.toDouble(), names = names), "wf1")
    }

    private fun roundTrip(m: InMemoryResourceManager): InMemoryResourceManager =
        InMemoryResourceManager.fromJson(Json.parseToJsonElement(m.toJson().toString()) as JsonObject)

    @Nested inner class BinaryExclusive {
        private fun make() = mgr("wf1:Lock", "binary exclusive use")

        @Test fun acquireSucceedsWhenFree() = assertEquals(granted, make().acquire("wf1:Lock", "s1"))

        @Test fun acquireFailsWhenHeld() {
            val m = make(); m.acquire("wf1:Lock", "s1")
            assertEquals(denied, m.acquire("wf1:Lock", "s2"))
        }

        @Test fun releaseFreesTheResourceForNextAcquirer() {
            val m = make(); m.acquire("wf1:Lock", "s1"); m.release("wf1:Lock")
            assertEquals(granted, m.acquire("wf1:Lock", "s2"))
        }

        @Test fun queuedRequestIsGrantedAfterReleaseViaFlushGranted() {
            val m = make(); m.acquire("wf1:Lock", "s1"); m.acquire("wf1:Lock", "s2"); m.release("wf1:Lock")
            assertEquals(listOf(GrantEntry("s2", "wf1:Lock")), m.flushGranted())
        }

        @Test fun releaseOfFreeResourceReturnsFalse() = assertFalse(make().release("wf1:Lock"))

        @Test fun doubleReleaseAfterAcquireIsNoOpOnTheSecondCall() {
            val m = make(); m.acquire("wf1:Lock", "s1")
            assertTrue(m.release("wf1:Lock"))
            assertFalse(m.release("wf1:Lock"))
        }

        @Test fun throwsOnUnregisteredResource() {
            val e = assertThrows<IllegalStateException> { InMemoryResourceManager().acquire("NoSuch", "s1") }
            assertTrue(e.message!!.contains("not registered"))
        }

        @Test fun fifoQueueOrder() {
            val m = make(); m.acquire("wf1:Lock", "s1"); m.acquire("wf1:Lock", "s2"); m.acquire("wf1:Lock", "s3")
            m.release("wf1:Lock")
            assertEquals(listOf("s2"), m.flushGranted().map { it.stepOid })
            m.release("wf1:Lock")
            assertEquals(listOf("s3"), m.flushGranted().map { it.stepOid })
        }
    }

    @Nested inner class BinaryShared {
        private fun make() = mgr("wf1:Pool", "binary shared use with pool limits", 2)

        @Test fun multipleAcquiresUpToUseLimitSucceed() {
            val m = make()
            assertEquals(granted, m.acquire("wf1:Pool", "s1")); assertEquals(granted, m.acquire("wf1:Pool", "s2"))
        }

        @Test fun acquireBeyondUseLimitFails() {
            val m = make(); m.acquire("wf1:Pool", "s1"); m.acquire("wf1:Pool", "s2")
            assertEquals(denied, m.acquire("wf1:Pool", "s3"))
        }

        @Test fun releaseOpensSlotForQueuedRequest() {
            val m = make(); m.acquire("wf1:Pool", "s1"); m.acquire("wf1:Pool", "s2"); m.acquire("wf1:Pool", "s3")
            m.release("wf1:Pool")
            assertEquals(listOf("s3"), m.flushGranted().map { it.stepOid })
        }
    }

    @Nested inner class Countable {
        private fun make() = mgr("wf1:Slots", "countable use with pool limits", 10)

        @Test fun acquireAmountWithinLimit() {
            val m = make()
            assertEquals(granted, m.acquireAmount("wf1:Slots", "s1", 5)); assertEquals(granted, m.acquireAmount("wf1:Slots", "s2", 5))
        }

        @Test fun acquireAmountExceedingLimitFails() {
            val m = make(); m.acquireAmount("wf1:Slots", "s1", 8)
            assertEquals(denied, m.acquireAmount("wf1:Slots", "s2", 5))
        }

        @Test fun strictFifoLargeRequestAtHeadBlocksSmallerRequestBehind() {
            val m = make(); m.acquireAmount("wf1:Slots", "s1", 8); m.acquireAmount("wf1:Slots", "s2", 5); m.acquireAmount("wf1:Slots", "s3", 1)
            m.releaseAmount("wf1:Slots", 3)
            assertEquals(listOf("s2"), m.flushGranted().map { it.stepOid })
            assertEquals(emptyList<GrantEntry>(), m.flushGranted())
        }

        @Test fun releaseAmountClampsInUseAtZero() {
            val m = make(); m.acquireAmount("wf1:Slots", "s1", 3); m.releaseAmount("wf1:Slots", 5)
            assertEquals(granted, m.acquireAmount("wf1:Slots", "s2", 8))
        }

        @Test fun multipleAcquiresAndReleasesOfArbitraryAmounts() {
            val m = make(); m.acquireAmount("wf1:Slots", "s1", 4); m.acquireAmount("wf1:Slots", "s2", 3); m.releaseAmount("wf1:Slots", 4)
            assertEquals(granted, m.acquireAmount("wf1:Slots", "s3", 7))
        }
    }

    @Nested inner class NamedPool {
        private fun make() = mgr("wf1:Docks", "named pool", names = listOf("Dock 1", "Dock 2", "Dock 3"))

        @Test fun acquireAssignsAnyAvailableName() {
            val r = make().acquireNamed("wf1:Docks", "s1")
            assertTrue(r.granted); assertNotNull(r.name)
        }

        @Test fun exhaustPoolThenQueue() {
            val m = make(); m.acquireNamed("wf1:Docks", "s1"); m.acquireNamed("wf1:Docks", "s2"); m.acquireNamed("wf1:Docks", "s3")
            assertEquals(denied, m.acquireNamed("wf1:Docks", "s4"))
        }

        @Test fun releaseReturnsNameToPool() {
            val m = make(); val r1 = m.acquireNamed("wf1:Docks", "s1")
            assertTrue(m.releaseNamed("wf1:Docks", r1.name!!))
            assertTrue(m.acquireNamed("wf1:Docks", "s2").granted)
        }

        @Test fun multiAcquireAndReleaseOfArbitraryNames() {
            val m = make()
            m.acquireNamed("wf1:Docks", "s1"); val r2 = m.acquireNamed("wf1:Docks", "s2"); m.acquireNamed("wf1:Docks", "s3")
            assertTrue(m.releaseNamed("wf1:Docks", r2.name!!))
            val r4 = m.acquireNamed("wf1:Docks", "s4")
            assertTrue(r4.granted && r4.name == r2.name)
        }

        @Test fun doubleReleaseOfTheSameNameIsSilentlyIgnored() {
            val m = make(); val r1 = m.acquireNamed("wf1:Docks", "s1")
            assertTrue(m.releaseNamed("wf1:Docks", r1.name!!)); assertFalse(m.releaseNamed("wf1:Docks", r1.name!!))
        }

        @Test fun releaseOfANameThatWasNeverPartOfThePoolIsIgnored() = assertFalse(make().releaseNamed("wf1:Docks", "Phantom Dock"))

        @Test fun releaseGrantsToQueuedRequestAndPropagatesNameViaPendingNamedAssignment() {
            val m = make(); val r1 = m.acquireNamed("wf1:Docks", "s1"); m.acquireNamed("wf1:Docks", "s2"); m.acquireNamed("wf1:Docks", "s3")
            m.acquireNamed("wf1:Docks", "s4")
            m.releaseNamed("wf1:Docks", r1.name!!)
            assertEquals(listOf("s4"), m.flushGranted().map { it.stepOid })
            assertEquals(r1.name, m.consumePendingNamedAssignment("s4"))
            assertNull(m.consumePendingNamedAssignment("s4"))
        }
    }

    @Nested inner class Sync {
        private fun make() = mgr("wf1:Chan", "sync")

        @Test fun sendThenReceiveSenderWaitsReceiverPicksUpData() {
            val m = make()
            assertFalse(m.send("wf1:Chan", "sender-step", "hello"))
            assertEquals(ReceiveResult(true, "hello"), m.receive("wf1:Chan", "receiver-step"))
            assertTrue(m.flushGranted().any { it.stepOid == "sender-step" })
        }

        @Test fun receiveThenSendReceiverWaitsSenderDelivers() {
            val m = make()
            assertEquals(ReceiveResult(false), m.receive("wf1:Chan", "receiver-step"))
            assertTrue(m.send("wf1:Chan", "sender-step", "world"))
            val g = m.flushGranted().map { it.stepOid }
            assertTrue("receiver-step" in g && "sender-step" in g)
            assertEquals("world", m.getSyncData("receiver-step"))
        }

        @Test fun synchronizeBothSidesWaitThenBothReleased() {
            val m = make()
            assertFalse(m.synchronize("wf1:Chan", "s1")); assertTrue(m.synchronize("wf1:Chan", "s2"))
            val g = m.flushGranted().map { it.stepOid }
            assertTrue("s1" in g && "s2" in g)
        }
    }

    @Nested inner class CancelQueuedWaiters {
        @Test fun removesWaitersFromEveryQueueWithoutTouchingPoolState() {
            val m = InMemoryResourceManager()
            m.registerResource("wf1:Lock", ResourceProperty("Lock", "binary exclusive use"), "wf1")
            m.registerResource("wf1:Pool", ResourceProperty("Pool", "binary shared use with pool limits", useLimit = 1.0), "wf1")
            m.registerResource("wf1:Slots", ResourceProperty("Slots", "countable use with pool limits", useLimit = 5.0), "wf1")
            m.registerResource("wf1:Docks", ResourceProperty("Docks", "named pool", names = listOf("A", "B")), "wf1")
            m.acquire("wf1:Lock", "holder-step"); m.acquire("wf1:Lock", "s2")
            m.acquire("wf1:Pool", "holder-step"); m.acquire("wf1:Pool", "s3")
            m.acquireAmount("wf1:Slots", "holder-step", 5); m.acquireAmount("wf1:Slots", "s4", 3)
            m.acquireNamed("wf1:Docks", "h1"); m.acquireNamed("wf1:Docks", "h2"); m.acquireNamed("wf1:Docks", "s5")
            m.cancelQueuedWaiters(setOf("s2", "s3", "s4", "s5"))
            m.release("wf1:Lock"); m.release("wf1:Pool"); m.releaseAmount("wf1:Slots", 5); m.releaseNamed("wf1:Docks", "A")
            assertEquals(emptyList<GrantEntry>(), m.flushGranted())
        }

        @Test fun doesNotAutoReleasePoolState() {
            val m = mgr("wf1:Lock", "binary exclusive use")
            m.acquire("wf1:Lock", "step-from-aborted-workflow")
            m.cancelQueuedWaiters(setOf("step-from-aborted-workflow"))
            assertEquals(denied, m.acquire("wf1:Lock", "s2"))
        }
    }

    // ── resource-helpers ──

    private fun cmd(type: String, name: String, amount: Double? = null) = ResourceCommand(commandType = type, resourceName = name, amount = amount)

    @Test fun splitResourceCommandsSeparatesActivationAndCompletionCommands() {
        val (activation, completion) = splitResourceCommands(listOf(
            cmd("Acquire", "Lock"), cmd("Release", "Lock"), cmd("Send", "Chan"), cmd("Release Pool Amount", "Pool", 5.0),
        ))
        assertEquals(2, activation.size); assertEquals(2, completion.size)
    }

    @Test fun sortActivationCommandsPutsSyncFirstThenAlphabeticalByResourceName() {
        val sorted = sortActivationCommands(listOf(cmd("Acquire", "Zebra"), cmd("Send", "Chan"), cmd("Acquire", "Alpha")))
        assertEquals("Send", sorted[0].commandType); assertEquals("Alpha", sorted[1].resourceName); assertEquals("Zebra", sorted[2].resourceName)
    }

    @Test fun sortsCompletionCommandsAlphabetically() {
        val sorted = sortActivationCommands(listOf(cmd("Release", "Zebra"), cmd("Release", "Alpha")))
        assertEquals(listOf("Alpha", "Zebra"), sorted.map { it.resourceName })
    }

    /** D.4.1: `localeCompare` order in en-US, `a < A < b < B < e < é < f < Z` (not code-unit order). */
    @Test fun localeCompareIsEnUsCollationNotCodeUnitOrder() {
        val names = listOf("Z", "f", "é", "e", "B", "b", "A", "a")
        assertEquals(listOf("a", "A", "b", "B", "e", "é", "f", "Z"), names.sortedWith { x, y -> localeCompare(x, y) })
    }

    // ── serialization round trip ──

    @Nested inner class RoundTrip {
        @Test fun roundTripsAnEmptyManager() {
            val m = InMemoryResourceManager()
            assertEquals(m.toJson(), roundTrip(m).toJson())
            assertEquals(JsonArray(emptyList()), m.toJson()["resources"])
        }

        @Test fun roundTripsBinaryExclusiveStateHeldAndQueued() {
            val m = mgr("wf1:Lock", "binary exclusive use"); m.acquire("wf1:Lock", "s1"); m.acquire("wf1:Lock", "s2")
            val r = roundTrip(m)
            assertEquals(m.toJson(), r.toJson())
            r.release("wf1:Lock")
            assertEquals(listOf(GrantEntry("s2", "wf1:Lock")), r.flushGranted())
        }

        @Test fun roundTripsCountableStateQueueAmountsAndInUse() {
            val m = mgr("wf1:Slots", "countable use with pool limits", 10); m.acquireAmount("wf1:Slots", "s1", 8); m.acquireAmount("wf1:Slots", "s2", 5)
            val r = roundTrip(m)
            assertEquals(m.toJson(), r.toJson())
            r.releaseAmount("wf1:Slots", 8)
            assertEquals(listOf(GrantEntry("s2", "wf1:Slots")), r.flushGranted())
        }

        @Test fun roundTripsNamedPoolStateOriginalNamesStillChecked() {
            val m = mgr("wf1:Docks", "named pool", names = listOf("Dock 1", "Dock 2")); val r1 = m.acquireNamed("wf1:Docks", "s1")
            val r = roundTrip(m)
            assertEquals(m.toJson(), r.toJson())
            assertFalse(r.releaseNamed("wf1:Docks", "Phantom Dock"))
            assertTrue(r.releaseNamed("wf1:Docks", r1.name!!))
        }

        @Test fun roundTripsSyncStateAndSyncMatchedData() {
            val m = mgr("wf1:Chan", "sync"); m.receive("wf1:Chan", "receiver-step"); m.send("wf1:Chan", "sender-step", "world")
            val r = roundTrip(m)
            assertEquals("world", r.getSyncData("receiver-step"))
            r.clearSyncData("receiver-step")
            assertNull(r.getSyncData("receiver-step"))
        }

        @Test fun roundTripsAnUnmatchedSendQueueEntry() {
            val m = mgr("wf1:Chan", "sync"); m.send("wf1:Chan", "sender-step", "unmatched")
            val r = roundTrip(m)
            assertEquals(ReceiveResult(true, "unmatched"), r.receive("wf1:Chan", "receiver-step"))
            assertEquals(listOf(GrantEntry("sender-step", "wf1:Chan")), r.flushGranted())
        }

        @Test fun roundTripsAnUnmatchedPendingSyncEntry() {
            val m = mgr("wf1:Chan", "sync"); m.synchronize("wf1:Chan", "s1")
            val r = roundTrip(m)
            assertTrue(r.synchronize("wf1:Chan", "s2"))
            val g = r.flushGranted().map { it.stepOid }
            assertTrue("s1" in g && "s2" in g)
        }

        @Test fun roundTripsPendingNamedAssignments() {
            val m = mgr("wf1:Docks", "named pool", names = listOf("Dock 1")); val r1 = m.acquireNamed("wf1:Docks", "s1")
            m.acquireNamed("wf1:Docks", "s2"); m.releaseNamed("wf1:Docks", r1.name!!)
            val r = roundTrip(m)
            assertEquals(r1.name, r.consumePendingNamedAssignment("s2")); assertNull(r.consumePendingNamedAssignment("s2"))
        }

        @Test fun roundTripsPendingGrants() {
            val m = mgr("wf1:Lock", "binary exclusive use"); m.acquire("wf1:Lock", "s1"); m.acquire("wf1:Lock", "s2"); m.release("wf1:Lock")
            assertEquals(listOf(GrantEntry("s2", "wf1:Lock")), roundTrip(m).flushGranted())
        }

        @Test fun midContentionRoundTripSameGrantOrderAsTheUnserializedManager() {
            fun build() = mgr("wf1:Lock", "binary exclusive use").apply { acquire("wf1:Lock", "holder"); acquire("wf1:Lock", "s2"); acquire("wf1:Lock", "s3") }
            val live = build(); val restored = roundTrip(build())
            live.release("wf1:Lock"); val l1 = live.flushGranted(); live.release("wf1:Lock"); val l2 = live.flushGranted()
            restored.release("wf1:Lock"); val r1 = restored.flushGranted(); restored.release("wf1:Lock"); val r2 = restored.flushGranted()
            assertEquals(l1, r1); assertEquals(l2, r2)
            assertEquals(listOf(GrantEntry("s2", "wf1:Lock")), r1); assertEquals(listOf(GrantEntry("s3", "wf1:Lock")), r2)
        }

        @Test fun toJsonSnapshotIsIndependentOfLaterMutation() {
            val m = mgr("wf1:Lock", "binary exclusive use"); m.acquire("wf1:Lock", "s1")
            val snapshot = m.toJson()
            m.acquire("wf1:Lock", "s2"); m.release("wf1:Lock")
            val stale = InMemoryResourceManager.fromJson(snapshot)
            assertEquals(denied, stale.acquire("wf1:Lock", "s3"))
            assertEquals(emptyList<GrantEntry>(), stale.flushGranted())
        }

        @Test fun serializedShapeIsPlainJsonArrays() {
            val m = InMemoryResourceManager()
            m.registerResource("wf1:Docks", ResourceProperty("Docks", "named pool", names = listOf("A", "B")), "wf1")
            m.registerResource("wf1:Chan", ResourceProperty("Chan", "sync"), "wf1")
            m.acquireNamed("wf1:Docks", "s1"); m.receive("wf1:Chan", "r1"); m.send("wf1:Chan", "snd1", "payload")
            val parsed = Json.parseToJsonElement(m.toJson().toString()) as JsonObject
            assertTrue(parsed["resources"] is JsonArray); assertTrue(parsed["syncMatchedData"] is JsonArray); assertTrue(parsed["pendingNamedAssignments"] is JsonArray)
            val r = InMemoryResourceManager.fromJson(parsed)
            assertTrue(r.hasResource("wf1:Docks")); assertEquals("payload", r.getSyncData("r1"))
        }
    }
}
