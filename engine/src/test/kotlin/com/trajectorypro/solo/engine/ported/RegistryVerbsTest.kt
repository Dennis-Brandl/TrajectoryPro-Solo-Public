package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.EnvGrantWrite
import com.trajectorypro.solo.engine.core.EnvSnapshot
import com.trajectorypro.solo.engine.core.InMemoryResourceManager
import com.trajectorypro.solo.engine.core.OPERATOR_INSTANCE_ID
import com.trajectorypro.solo.engine.core.RegistryDiff
import com.trajectorypro.solo.engine.core.ResourceVerbEffect
import com.trajectorypro.solo.engine.core.ResourceVerbException
import com.trajectorypro.solo.engine.core.ResourceVerbInput
import com.trajectorypro.solo.engine.core.UntrackedCapacity
import com.trajectorypro.solo.engine.core.applyResourceVerb
import com.trajectorypro.solo.engine.core.diffRegistry
import com.trajectorypro.solo.engine.core.indexWaiters
import com.trajectorypro.solo.engine.core.snapshotToManager
import com.trajectorypro.solo.engine.core.untrackedCapacity
import com.trajectorypro.solo.engine.store.EnvHolderRow
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/registry-verbs.test.ts: the verb core is pure — a manager hydrated
 * from a registry snapshot, the resource's holder rows, and the verb; write-back through
 * diffRegistry as the operator. Every counter-touching case ends with the wedge invariant
 * (counter == surviving ledger + still-reserved grants). Rows here use the registry key "R".
 */
internal class RegistryVerbsTest {
    private val a = "11111111-1111-4111-8111-111111111111"
    private val b = "22222222-2222-4222-8222-222222222222"
    private val c = "33333333-3333-4333-8333-333333333333"

    private fun row(type: String = "binary exclusive use", useLimit: Int? = null, poolNames: List<String> = emptyList(), available: List<String> = emptyList(), inUse: Int = 0) =
        EnvResourceRow("R", "env", "R", type, useLimit, poolNames, available, inUse)
    private fun waiter(id: Long, instanceId: String, stepOid: String, kind: String = "acquire", amount: Int? = null, payload: String? = null,
        granted: Boolean = false, grantedName: String? = null, grantedPayload: String? = null, key: String = "R") =
        EnvWaiterRow(id, key, instanceId, stepOid, kind, amount, payload, granted, grantedName, grantedPayload)
    private fun holder(id: Long, instanceId: String, stepOid: String, amount: Int = 1, heldName: String? = null) =
        EnvHolderRow(id, "R", instanceId, stepOid, amount, heldName)

    private class Out(val effect: ResourceVerbEffect, val diff: RegistryDiff, val manager: InMemoryResourceManager)

    private fun run(r: EnvResourceRow, holders: List<EnvHolderRow>, waiters: List<EnvWaiterRow>, input: ResourceVerbInput): Out {
        val snap = EnvSnapshot(listOf(r), waiters)
        val manager = snapshotToManager(snap)
        val effect = applyResourceVerb(manager, r, holders, waiters, input)
        return Out(effect, diffRegistry(snap, manager, indexWaiters(snap), OPERATOR_INSTANCE_ID, emptyList()), manager)
    }

    private fun throwsCode(code: String, f: () -> Unit): ResourceVerbException {
        val e = runCatching(f).exceptionOrNull()
        assertTrue(e is ResourceVerbException, "expected ResourceVerbException, got $e")
        assertEquals(code, (e as ResourceVerbException).code)
        return e
    }

    /** The wedge invariant: (counter, ledger) — units for counted types, sorted names for a named pool. */
    private fun accounted(r: EnvResourceRow, holders: List<EnvHolderRow>, waiters: List<EnvWaiterRow>, out: Out): Pair<Any, Any> {
        val surviving = holders.filter { it.id !in out.effect.deleteHolderIds }
        val gone = (out.diff.deleteWaiterIds + out.effect.extraDeleteWaiterIds).toSet()
        val newlyGranted = out.diff.grantWaiters.map { it.id }.toSet()
        val reserved = waiters.filter { it.id !in gone && (it.granted || it.id in newlyGranted) }
        val counter = out.diff.counters.first { it.key == r.key }
        if (r.resourceType == "named pool") {
            val held = r.poolNames.filter { it !in counter.availableNames }.sorted()
            val names = (surviving.map { it.heldName!! } + reserved.map { w -> out.diff.grantWaiters.firstOrNull { it.id == w.id }?.grantedName ?: w.grantedName!! }).sorted()
            return held to names
        }
        return counter.inUse to (surviving.sumOf { it.amount } + reserved.sumOf { it.amount ?: 1 })
    }

    private fun assertAccounted(r: EnvResourceRow, holders: List<EnvHolderRow>, waiters: List<EnvWaiterRow>, out: Out) {
        val (counter, ledger) = accounted(r, holders, waiters, out)
        assertEquals(counter, ledger)
    }

    @Test
    fun releaseHolderOnABinaryExclusiveResourceFreesItAndGrantsTheFifoHeadToAForeignInstance() {
        val r = row(inUse = 1)
        val holders = listOf(holder(10, a, "s-a"))
        val waiters = listOf(waiter(1, b, "s-b"), waiter(2, c, "s-c"))
        val out = run(r, holders, waiters, ResourceVerbInput("release-holder", "R", holderId = 10))
        assertEquals(listOf(10L), out.effect.deleteHolderIds)
        assertEquals(listOf(1), out.diff.counters.map { it.inUse }); assertEquals(emptyList<String>(), out.diff.counters[0].availableNames)
        assertEquals(listOf(EnvGrantWrite(1, null, null)), out.diff.grantWaiters)
        assertEquals(emptyList<Long>(), out.diff.deleteWaiterIds)
        assertEquals(emptyList<Any>(), out.diff.insertWaiters)
        assertEquals(listOf(b), out.diff.foreignGrantInstanceIds)
        assertEquals(listOf(a), out.effect.affectedInstanceIds)
        assertAccounted(r, holders, waiters, out)
    }

    @Test
    fun releaseHolderUnknownHolderIsHolderNotFoundAStaleHolderOnAnAlreadyFreeCounterIsStillRemoved() {
        throwsCode("HOLDER_NOT_FOUND") { run(row(inUse = 1), listOf(holder(10, a, "s")), emptyList(), ResourceVerbInput("release-holder", "R", holderId = 99)) }
        val out = run(row(inUse = 0), listOf(holder(10, a, "s")), emptyList(), ResourceVerbInput("release-holder", "R", holderId = 10))
        assertEquals(listOf(10L), out.effect.deleteHolderIds)
        assertTrue(out.effect.summary.contains("counter was already free"))
    }

    @Test
    fun releaseHolderOnCountableAndNamedPoolsReleasesTheHoldersAmountOrName() {
        val cr = row("countable use with pool limits", useLimit = 5, inUse = 4)
        val ch = listOf(holder(10, a, "s-a", 2), holder(11, c, "s-c", 2))
        val cw = listOf(waiter(1, b, "s-b", amount = 3))
        val co = run(cr, ch, cw, ResourceVerbInput("release-holder", "R", holderId = 10))
        assertEquals(5, co.diff.counters[0].inUse)
        assertEquals(listOf(1L), co.diff.grantWaiters.map { it.id })
        assertAccounted(cr, ch, cw, co)

        val n = row("named pool", poolNames = listOf("X", "Y"), available = emptyList())
        val nh = listOf(holder(10, a, "s-a", 1, "X"), holder(11, c, "s-c", 1, "Y"))
        val no = run(n, nh, listOf(waiter(1, b, "s-b")), ResourceVerbInput("release-holder", "R", holderId = 11))
        assertEquals(emptyList<String>(), no.diff.counters[0].availableNames)
        assertEquals(listOf(EnvGrantWrite(1, "Y", null)), no.diff.grantWaiters)
        val e = throwsCode("NOTHING_TO_RELEASE") { run(n, listOf(holder(12, a, "s", 1, null)), emptyList(), ResourceVerbInput("release-holder", "R", holderId = 12)) }
        assertTrue(e.message!!.contains("no held name"))
    }

    @Test
    fun untrackedReleaseIsBoundedByWhatNoHolderAndNoReservationAccountsFor() {
        val r = row("countable use with pool limits", useLimit = 5, inUse = 4)
        val holders = listOf(holder(10, a, "s-a", 1))
        val waiters = listOf(waiter(1, b, "s-b", amount = 1, granted = true))
        assertEquals(UntrackedCapacity(2, emptyList()), untrackedCapacity(r, holders, waiters))
        assertTrue(throwsCode("NOTHING_TO_RELEASE") { run(r, holders, waiters, ResourceVerbInput("release", "R", amount = 3)) }.message!!.contains("only 2"))
        val out = run(r, holders, waiters, ResourceVerbInput("release", "R", amount = 2))
        assertEquals(2, out.diff.counters[0].inUse)
        assertEquals(emptyList<Long>(), out.effect.deleteHolderIds)
        assertEquals(emptyList<Long>(), out.effect.extraDeleteWaiterIds)
        assertAccounted(r, holders, waiters, out)
        throwsCode("NOTHING_TO_RELEASE") { run(row(inUse = 1), listOf(holder(10, a, "s")), emptyList(), ResourceVerbInput("release", "R")) }
        val wedge = run(row(inUse = 1), emptyList(), emptyList(), ResourceVerbInput("release", "R"))
        assertEquals(0, wedge.diff.counters[0].inUse)
    }

    @Test
    fun untrackedReleaseOnANamedPoolNeedsAnUntrackedHeldName() {
        val n = row("named pool", poolNames = listOf("X", "Y", "Z"), available = listOf("Z"))
        val holders = listOf(holder(10, a, "s-a", 1, "X"))
        assertEquals(UntrackedCapacity(1, listOf("Y")), untrackedCapacity(n, holders, emptyList()))
        throwsCode("NOTHING_TO_RELEASE") { run(n, holders, emptyList(), ResourceVerbInput("release", "R", poolName = "X")) }
        assertTrue(throwsCode("VALIDATION") { run(n, holders, emptyList(), ResourceVerbInput("release", "R")) }.message!!.contains("poolName"))
        val out = run(n, holders, emptyList(), ResourceVerbInput("release", "R", poolName = "Y"))
        assertEquals(listOf("Y", "Z"), out.diff.counters[0].availableNames.sorted())
    }

    @Test
    fun theUnaccountedFigureCountsOnlyThisResourcesGrantedWaiters() {
        val cr = row("countable use with pool limits", useLimit = 5, inUse = 4)
        val holders = listOf(holder(10, a, "s-a", 1))
        val mixed = listOf(waiter(1, b, "s-b", amount = 3, granted = true, key = "OTHER"), waiter(2, c, "s-c", amount = 1, granted = true))
        assertEquals(UntrackedCapacity(2, emptyList()), untrackedCapacity(cr, holders, mixed))
        val rel = run(cr, holders, mixed, ResourceVerbInput("release", "R", amount = 2))
        assertEquals(2, rel.diff.counters[0].inUse)
        assertAccounted(cr, holders, mixed.filter { it.key == "R" }, rel)

        val n = row("named pool", poolNames = listOf("X", "Y", "Z"), available = listOf("Z"))
        val nh = listOf(holder(10, a, "s-a", 1, "X"))
        val nw = listOf(waiter(1, b, "s-b", granted = true, grantedName = "Y", key = "OTHER"))
        assertEquals(UntrackedCapacity(1, listOf("Y")), untrackedCapacity(n, nh, nw))
        val no = run(n, nh, nw, ResourceVerbInput("release", "R", poolName = "Y"))
        assertEquals(listOf("Y", "Z"), no.diff.counters[0].availableNames.sorted())
    }

    @Test
    fun resetZeroesTheCounterDropsEveryHolderRowAndLetsThePreservedQueueProceed() {
        val r = row("binary shared use with pool limits", useLimit = 2, inUse = 2)
        val holders = listOf(holder(10, a, "s-a"), holder(11, c, "s-c"))
        val waiters = listOf(waiter(1, b, "s-b"))
        val out = run(r, holders, waiters, ResourceVerbInput("reset", "R"))
        assertEquals(listOf(10L, 11L), out.effect.deleteHolderIds)
        assertEquals(1, out.diff.counters[0].inUse)
        assertEquals(listOf(1L), out.diff.grantWaiters.map { it.id })
        assertEquals(listOf(a, c).sorted(), out.effect.affectedInstanceIds.sorted())
        assertAccounted(r, holders, waiters, out)
        val n = run(row("named pool", poolNames = listOf("X", "Y")), listOf(holder(10, a, "s", 1, "X")), emptyList(), ResourceVerbInput("reset", "R"))
        assertEquals(listOf("X", "Y"), n.diff.counters[0].availableNames.sorted())
    }

    @Test
    fun resetDropsAGrantedButUnconsumedReservationBeforeReGrantingThePreservedQueue() {
        val r = row(inUse = 1)
        val waiters = listOf(waiter(1, b, "s-b", granted = true), waiter(2, c, "s-c"))
        val out = run(r, emptyList(), waiters, ResourceVerbInput("reset", "R"))
        assertEquals(listOf(1L), out.effect.extraDeleteWaiterIds)
        assertEquals(listOf(2L), out.diff.grantWaiters.map { it.id })
        assertEquals(1, out.diff.counters[0].inUse)
        assertEquals(listOf(b), out.effect.affectedInstanceIds)
        assertEquals(1, out.effect.touched.size)
        assertEquals(listOf(b, "s-b"), out.effect.touched.map { listOf(it.instanceId, it.stepOid) }.single())
        assertTrue(out.effect.touched[0].detail.contains("unconsumed grant"))
        assertAccounted(r, emptyList(), waiters, out)
        val n = row("named pool", poolNames = listOf("X"))
        val nw = listOf(waiter(1, b, "s-b", granted = true, grantedName = "X"), waiter(2, c, "s-c"))
        val no = run(n, emptyList(), nw, ResourceVerbInput("reset", "R"))
        assertEquals(listOf(1L), no.effect.extraDeleteWaiterIds)
        assertEquals(listOf(EnvGrantWrite(2, "X", null)), no.diff.grantWaiters)
        assertEquals(emptyList<String>(), no.diff.counters[0].availableNames)
    }

    @Test
    fun resetRefusesATypeTheEngineCannotModelAndOnASyncResourceIsClearSync() {
        val unknown = row("binary exclusiv use", inUse = 1)
        val snap = EnvSnapshot(listOf(unknown), emptyList())
        val bare = snapshotToManager(snap)
        assertEquals(emptyList<Any>(), diffRegistry(snap, bare, indexWaiters(snap), OPERATOR_INSTANCE_ID, emptyList()).counters)
        assertTrue(throwsCode("NOT_SUPPORTED") { run(unknown, listOf(holder(10, a, "s-a")), emptyList(), ResourceVerbInput("reset", "R")) }.message!!.contains("cannot model it"))

        val s = row("sync")
        val sw = listOf(waiter(1, a, "s-a", kind = "send", payload = "p"), waiter(2, b, "s-b", kind = "receive"),
            waiter(3, c, "s-c", kind = "send", payload = "q", granted = true, grantedPayload = "q"))
        val cleared = run(s, emptyList(), sw, ResourceVerbInput("clear-sync", "R"))
        val reset = run(s, emptyList(), sw, ResourceVerbInput("reset", "R"))
        assertEquals(cleared.effect.extraDeleteWaiterIds, reset.effect.extraDeleteWaiterIds)
        assertEquals(cleared.effect.affectedInstanceIds, reset.effect.affectedInstanceIds)
        assertEquals(cleared.diff.deleteWaiterIds, reset.diff.deleteWaiterIds)
        assertEquals(cleared.diff.grantWaiters, reset.diff.grantWaiters)
        assertEquals(emptyList<Long>(), reset.effect.deleteHolderIds)
        assertTrue(reset.effect.summary.startsWith("reset \"R\""))
    }

    @Test
    fun clearSyncDropsEveryWaiterRowOnASyncResourceGrantedOrNotAndRefusesOtherTypes() {
        val s = row("sync")
        val waiters = listOf(waiter(1, a, "s-a", kind = "send", payload = "p"), waiter(2, b, "s-b", kind = "receive"),
            waiter(3, c, "s-c", kind = "send", payload = "q", granted = true, grantedPayload = "q"))
        val out = run(s, emptyList(), waiters, ResourceVerbInput("clear-sync", "R"))
        assertEquals(listOf(1L, 2L, 3L), (out.diff.deleteWaiterIds + out.effect.extraDeleteWaiterIds).sorted())
        assertEquals(emptyList<EnvGrantWrite>(), out.diff.grantWaiters)
        assertEquals(listOf(a, b, c).sorted(), out.effect.affectedInstanceIds.sorted())
        throwsCode("NOT_A_SYNC_RESOURCE") { run(row(inUse = 0), emptyList(), emptyList(), ResourceVerbInput("clear-sync", "R")) }
    }

    @Test
    fun cancelWaiterDequeuesOneTokenACountableHeadRemovalReRunsTheGrantPass() {
        val r = row("countable use with pool limits", useLimit = 3, inUse = 2)
        val holders = listOf(holder(10, a, "s-a", 2))
        val waiters = listOf(waiter(1, b, "s-b", amount = 2), waiter(2, c, "s-c", amount = 1))
        val out = run(r, holders, waiters, ResourceVerbInput("cancel-waiter", "R", waiterId = 1))
        assertEquals(listOf(1L), out.diff.deleteWaiterIds)
        assertEquals(listOf(2L), out.diff.grantWaiters.map { it.id })
        assertEquals(3, out.diff.counters[0].inUse)
        assertEquals(listOf(b), out.effect.affectedInstanceIds)
        assertEquals(listOf(b, "s-b"), out.effect.touched.map { listOf(it.instanceId, it.stepOid) }.single())
        assertTrue(out.effect.touched[0].detail.contains("cancel"))
        assertAccounted(r, holders, waiters, out)
        throwsCode("WAITER_NOT_FOUND") { run(r, holders, waiters, ResourceVerbInput("cancel-waiter", "R", waiterId = 9)) }
    }

    @Test
    fun cancelWaiterOnAGrantedButUnconsumedRowGivesTheReservationBack() {
        val r = row(inUse = 1)
        val waiters = listOf(waiter(1, b, "s-b", granted = true), waiter(2, a, "s-a"))
        val out = run(r, emptyList(), waiters, ResourceVerbInput("cancel-waiter", "R", waiterId = 1))
        assertEquals(listOf(1L), out.effect.extraDeleteWaiterIds)
        assertEquals(listOf(2L), out.diff.grantWaiters.map { it.id })
        assertEquals(1, out.diff.counters[0].inUse)
        assertAccounted(r, emptyList(), waiters, out)
        val n = row("named pool", poolNames = listOf("X"))
        val no = run(n, emptyList(), listOf(waiter(1, b, "s-b", granted = true, grantedName = "X")), ResourceVerbInput("cancel-waiter", "R", waiterId = 1))
        assertEquals(listOf("X"), no.diff.counters[0].availableNames)
    }

    @Test
    fun anOperatorDiffNeverInsertsAWaiterAndTheVerbVocabularyIsClosed() {
        val out = run(row(inUse = 1), listOf(holder(10, a, "s")), listOf(waiter(1, b, "s-b")), ResourceVerbInput("release-holder", "R", holderId = 10))
        assertEquals(emptyList<Any>(), out.diff.insertWaiters)
        throwsCode("VALIDATION") { run(row(), emptyList(), emptyList(), ResourceVerbInput("explode", "R")) }
    }

}
