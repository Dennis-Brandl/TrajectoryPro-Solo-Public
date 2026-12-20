package com.trajectorypro.solo.scheduling

import com.trajectorypro.solo.scheduling.store.DuplicateKeyException
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.MasterChangeRow
import com.trajectorypro.solo.scheduling.store.MasterItemRow
import com.trajectorypro.solo.scheduling.store.MasterScheduleRow
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryBrief
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryRow
import com.trajectorypro.solo.scheduling.store.ScheduleStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * The shape contract every [ScheduleStore] must meet (in-memory on the JVM, Room on the device).
 * JUnit-free, like the engine's `StoreContract`: each case is a named `() -> Unit` that throws on
 * failure and builds its own fresh store through `newStore`.
 */
object ScheduleStoreContract {
    fun cases(newStore: () -> ScheduleStore): List<Pair<String, () -> Unit>> = listOf(
        "occurrenceSlotIsUnique" to { occurrenceSlotIsUnique(newStore()) },
        "itemRunIsUniquePerOccurrenceAndItem" to { itemRunIsUniquePerOccurrenceAndItem(newStore()) },
        "aThrowRollsTheWholeTransactionBack" to { aThrowRollsTheWholeTransactionBack(newStore()) },
        "nestedTransactionsJoin" to { nestedTransactionsJoin(newStore()) },
        "deleteMasterKeepsItsRuntimesAndChanges" to { deleteMasterKeepsItsRuntimesAndChanges(newStore()) },
        "masterNameIsUniqueIgnoringAsciiCase" to { masterNameIsUniqueIgnoringAsciiCase(newStore()) },
        "orderingContract" to { orderingContract(newStore()) },
        "liveLibraryMasterIdsCountsOnlyActiveAndPaused" to { liveLibraryMasterIdsCountsOnlyActiveAndPaused(newStore()) },
        "occurrenceTimesIsAnInclusiveRangeNewestFirst" to { occurrenceTimesIsAnInclusiveRangeNewestFirst(newStore()) },
        "occurrencesWithoutHistoryAreOldestFiredFirst" to { occurrencesWithoutHistoryAreOldestFiredFirst(newStore()) },
        "boundedReadsHonourTheirLimitAndKeepTheirOrder" to { boundedReadsHonourTheirLimitAndKeepTheirOrder(newStore()) },
        "scheduleHistoryBeforeIsStrictAndBrief" to { scheduleHistoryBeforeIsStrictAndBrief(newStore()) },
        "deleteScheduleHistoryRemovesOnlyThatPass" to { deleteScheduleHistoryRemovesOnlyThatPass(newStore()) },
    )

    private val EMPTY = JsonObject(emptyMap())

    private fun mRow(id: String, name: String = "M$id") = MasterScheduleRow(
        id = id, name = name, description = null, recurrence = EMPTY, revision = 1, createdAt = 1, updatedAt = 1,
    )

    private fun runtime(id: String, number: Int, status: String = "active", next: Long? = null, masterId: String? = null) = RuntimeScheduleRow(
        id = id, masterScheduleId = masterId, runtimeNumber = number, label = "RS-$number", name = "N$number",
        recurrence = EMPTY, timeZone = "UTC", masterRevision = 1, status = status, nextFireAt = next,
        missedFrom = null, missedTo = null, catchupMode = null, catchupCursor = null, catchupTo = null,
        enabledAt = 1, pausedAt = null, endedAt = null, removedAt = null,
    )

    private fun item(id: String, runtimeId: String, lib: Long) = RuntimeItemRow(
        id = id, runtimeId = runtimeId, parentItemId = null, position = 0, triggerOn = null, params = EMPTY,
        libraryMasterId = lib, specJson = null, masterName = "W", masterOid = "oid", masterVersion = "1",
        masterState = "Effective", disabled = false, disabledAt = null,
    )

    private fun occ(id: String, runtimeId: String, at: Long) = OccurrenceRow(
        id = id, runtimeId = runtimeId, number = 1, scheduledAt = at, firedAt = null, origin = "on_time", historyRecordedAt = null,
    )

    private fun run(id: String, occId: String, itemId: String, detail: String? = null) = ItemRunRow(
        id = id, occurrenceId = occId, itemId = itemId, parentRunId = null, workflowInstanceId = null, runtimeLabel = null,
        status = "started", finalState = null, triggerValues = null, detail = detail, acknowledgedAt = null,
        createdAt = 1, finishedAt = null, lostSeenAt = null,
    )

    private fun event(id: String, runtimeId: String, at: Long) = ScheduleEventRow(
        id = id, runtimeId = runtimeId, masterId = null, at = at, action = "enabled", actorKind = "user",
        actorName = "You", reason = null, detail = null,
    )

    private fun history(id: String, finishedAt: Long) = ScheduleHistoryRow(
        id = id, runtimeId = null, occurrenceId = "o$id", label = "RS-1", scheduleName = "N", occurrenceNumber = 1,
        scheduledAt = 1, firedAt = 1, finishedAt = finishedAt, origin = "on_time", workflows = JsonArray(emptyList()),
    )

    private inline fun <reified E : Throwable> expectThrows(block: () -> Unit): E {
        try {
            block()
        } catch (e: Throwable) {
            if (e is E) return e
            throw AssertionError("expected ${E::class.simpleName} but got $e", e)
        }
        throw AssertionError("expected ${E::class.simpleName} but nothing was thrown")
    }

    private fun <T> eq(expected: T, actual: T, what: String) =
        check(expected == actual) { "$what: expected $expected but was $actual" }

    // ── cases ──

    private fun scheduleHistoryBeforeIsStrictAndBrief(s: ScheduleStore) {
        s.transaction { insertScheduleHistory(history("h1", 5)); insertScheduleHistory(history("h2", 50)); insertScheduleHistory(history("h3", 20)) }
        val full = s.read { scheduleHistory("h1") }!!
        eq(listOf(ScheduleHistoryBrief("h1", full.label, full.scheduleName, 5)), s.read { scheduleHistoryBefore(20) }, "finishedAt strictly before")
        eq(setOf("h1", "h3"), s.read { scheduleHistoryBefore(50) }.map { it.id }.toSet(), "two before 50")
        eq(emptyList<ScheduleHistoryBrief>(), s.read { scheduleHistoryBefore(5) }, "none before the oldest")
    }

    private fun deleteScheduleHistoryRemovesOnlyThatPass(s: ScheduleStore) {
        s.transaction { insertScheduleHistory(history("h1", 5)); insertScheduleHistory(history("h2", 50)) }
        eq(true, s.transaction { deleteScheduleHistory("h1") }, "an existing pass")
        eq(null, s.read { scheduleHistory("h1") }, "the pass is gone")
        eq(listOf("h2"), s.read { scheduleHistory(10) }.map { it.id }, "the other pass stays")
        eq(false, s.transaction { deleteScheduleHistory("h1") }, "already deleted")
        eq(false, s.transaction { deleteScheduleHistory("nope") }, "unknown id")
        val t = runCatching { s.read { deleteScheduleHistory("h2") } }.exceptionOrNull()
        check(t is UnsupportedOperationException) { "a delete inside read is refused: got $t" }
        eq(listOf("h2"), s.read { scheduleHistory(10) }.map { it.id }, "nothing removed by the refused delete")
    }

    private fun boundedReadsHonourTheirLimitAndKeepTheirOrder(s: ScheduleStore) {
        s.transaction {
            insertRuntime(runtime("r1", 1)); insertRuntime(runtime("r2", 2))
            insertOccurrence(occ("o1", "r1", 100).copy(number = 1)); insertOccurrence(occ("o2", "r1", 300).copy(number = 3))
            insertOccurrence(occ("o3", "r1", 200).copy(number = 2)); insertOccurrence(occ("o4", "r1", 250).copy(number = 2))
            insertOccurrence(occ("o9", "r2", 900).copy(number = 9))
            insertEvent(event("e1", "r1", 10)); insertEvent(event("e2", "r1", 30).copy(action = "paused", actorName = "Ann"))
            insertEvent(event("e3", "r1", 30).copy(action = "paused", actorName = "Bob")); insertEvent(event("e4", "r1", 20).copy(action = "paused"))
            insertEvent(event("e5", "r2", 99).copy(action = "paused"))
            insertScheduleHistory(history("h1", 5)); insertScheduleHistory(history("h2", 50)); insertScheduleHistory(history("h3", 20))
            insertScheduleHistory(history("h4", 50))
        }
        eq(listOf("o2", "o4"), s.read { occurrences("r1", 2) }.map { it.id }, "occurrences: number desc, then scheduledAt desc, limited")
        eq(listOf("o2", "o4", "o3", "o1"), s.read { occurrences("r1", 10) }.map { it.id }, "occurrences: all of r1 under a larger limit")
        eq(emptyList<String>(), s.read { occurrences("r1", 0) }.map { it.id }, "occurrences: limit 0")
        eq(3, s.read { maxOccurrenceNumber("r1") }, "maxOccurrenceNumber")
        eq(null, s.read { maxOccurrenceNumber("none") }, "maxOccurrenceNumber of a runtime with none")
        eq(listOf("e3", "e2"), s.read { events("r1", 2) }.map { it.id }, "events: newest first, later insert first at a tie, limited")
        eq(listOf("e3", "e2", "e4", "e1"), s.read { events("r1", 10) }.map { it.id }, "events: all of r1")
        eq("e3", s.read { lastEventOf("r1", "paused") }?.id, "lastEventOf: the newest of that action, later insert at a tie")
        eq("Bob", s.read { lastEventOf("r1", "paused") }?.actorName, "lastEventOf actor")
        eq(null, s.read { lastEventOf("r1", "resumed") }, "lastEventOf: none")
        eq(listOf("h2", "h4"), s.read { scheduleHistory(2) }.map { it.id }, "history: newest finishedAt first, ties in insert order, limited")
        eq(listOf("h2", "h4", "h3", "h1"), s.read { scheduleHistory(10) }.map { it.id }, "history: all")
    }

    private fun occurrenceSlotIsUnique(s: ScheduleStore) {
        s.transaction { insertRuntime(runtime("r1", 1)); insertOccurrence(occ("o1", "r1", 100)) }
        val e = expectThrows<DuplicateKeyException> { s.transaction { insertOccurrence(occ("o2", "r1", 100)) } }
        eq("schedule_occurrence_slot_uq", e.key, "key")
        eq(occ("o1", "r1", 100), s.read { occurrence("o1") }, "first row unchanged")
        check(s.read { occurrence("o2") } == null) { "the duplicate was stored" }
        s.transaction { insertOccurrence(occ("o3", "r1", 200)) } // another slot is fine
        eq(2, s.read { occurrences("r1", 10) }.size, "occurrences")
        eq("o3", s.read { occurrences("r1", 10) }.first().id, "occurrences newest first")
        eq("o1", s.read { occurrenceAt("r1", 100) }?.id, "occurrenceAt")
    }

    private fun itemRunIsUniquePerOccurrenceAndItem(s: ScheduleStore) {
        s.transaction {
            insertRuntime(runtime("r1", 1)); insertRuntimeItems(listOf(item("i1", "r1", 1), item("i2", "r1", 2)))
            insertOccurrence(occ("o1", "r1", 100)); insertItemRun(run("a", "o1", "i1", detail = "first"))
        }
        val e = expectThrows<DuplicateKeyException> { s.transaction { insertItemRun(run("b", "o1", "i1")) } }
        eq("schedule_item_run_uq", e.key, "key")
        eq("first", s.read { itemRun("a") }?.detail, "first row unchanged")
        check(s.read { itemRun("b") } == null) { "the duplicate was stored" }
        s.transaction { insertItemRun(run("c", "o1", "i2")) }
        eq(2, s.read { itemRunsOfOccurrence("o1") }.size, "item runs")
        eq(2, s.read { itemRunsOfRuntime("r1", null) }.size, "item runs of runtime")
        eq(2, s.read { itemRunsWithStatus(setOf("started"), 10) }.size, "item runs by status")
    }

    private fun aThrowRollsTheWholeTransactionBack(s: ScheduleStore) {
        check(expectThrows<IllegalStateException> {
            s.transaction { insertRuntime(runtime("r1", 1)); insertMaster(mRow("m1")); error("boom") }
        }.message == "boom") { "the block's own throw must surface" }
        check(s.read { runtime("r1") } == null) { "runtime survived the throw" }
        check(s.read { master("m1") } == null) { "master survived the throw" }
    }

    private fun nestedTransactionsJoin(s: ScheduleStore) {
        s.transaction { insertRuntime(runtime("r1", 1)); s.transaction { insertRuntime(runtime("r2", 2)) } }
        eq(2, s.read { runtimes() }.size, "both committed")
        check(expectThrows<IllegalStateException> {
            s.transaction {
                insertRuntime(runtime("r3", 3))
                s.transaction { insertRuntime(runtime("r4", 4)); error("inner") }
            }
        }.message == "inner") { "the inner block's own throw must surface" }
        check(s.read { runtime("r3") } == null && s.read { runtime("r4") } == null) { "inner throw must roll back both" }
        eq(2, s.read { runtimes() }.size, "only the first pair remains")
    }

    private fun deleteMasterKeepsItsRuntimesAndChanges(s: ScheduleStore) {
        s.transaction {
            insertMaster(mRow("m1"))
            replaceMasterItems("m1", listOf(MasterItemRow("mi1", "m1", null, 0, "oid", "W", null, null, EMPTY)))
            insertMasterChange(MasterChangeRow("c1", "m1", "Mm1", 1, 10, "You", "created"))
            insertRuntime(runtime("r1", 1, masterId = "m1"))
        }
        eq(1, s.read { masterItems("m1") }.size, "items before delete")
        eq("r1", s.read { liveRuntimeOfMaster("m1") }?.id, "live runtime before delete")
        s.transaction { deleteMaster("m1") }
        check(s.read { master("m1") } == null) { "master still there" }
        check(s.read { masterItems("m1") }.isEmpty()) { "master items must go with the master" }
        eq(null, s.read { runtime("r1") }!!.masterScheduleId, "runtime's masterScheduleId")
        eq(listOf("c1"), s.read { masterChanges("m1") }.map { it.id }, "changes kept")
        check(s.read { liveRuntimeOfMaster("m1") } == null) { "a deleted master has no live runtime link" }
    }

    private fun masterNameIsUniqueIgnoringAsciiCase(s: ScheduleStore) {
        s.transaction { insertMaster(mRow("a", "Line 1")) }
        val e = expectThrows<DuplicateKeyException> { s.transaction { insertMaster(mRow("b", "line 1")) } }
        eq("master_schedule_name_uq", e.key, "key")
        eq(mRow("a", "Line 1"), s.read { master("a") }, "first row unchanged")
        check(s.read { master("b") } == null) { "the duplicate was stored" }
        s.transaction { insertMaster(mRow("c", "Line 2")) }
        val e2 = expectThrows<DuplicateKeyException> { s.transaction { updateMaster(mRow("c", "LINE 1")) } }
        eq("master_schedule_name_uq", e2.key, "key on rename")
        eq("Line 2", s.read { master("c") }?.name, "renamed row unchanged")
        s.transaction { updateMaster(mRow("a", "Line 1").copy(description = "same name")) } // its own name is fine
        eq("same name", s.read { master("a") }?.description, "own-name update")
        s.transaction { updateMaster(mRow("a", "LINE 1")) } // case-only rename of itself is fine
        // Only ASCII folds (SQLite NOCASE): A-umlaut and a-umlaut are different names.
        s.transaction { insertMaster(mRow("d", "Äpfel")); insertMaster(mRow("e", "äpfel")) }
        eq(2, s.read { masters() }.count { it.id == "d" || it.id == "e" }, "non-ASCII letters do not fold")
    }

    private fun orderingContract(s: ScheduleStore) {
        eq(0, s.read { maxRuntimeNumber() }, "empty store max runtime number")
        s.transaction {
            insertMaster(mRow("a", "banana")); insertMaster(mRow("b", "Apple")); insertMaster(mRow("c", "cherry"))
            insertRuntime(runtime("r1", 1, "active", next = 300))
            insertRuntime(runtime("r2", 2, "active", next = 100))
            insertRuntime(runtime("r3", 3, "paused", next = 50))
            insertRuntime(runtime("r4", 4, "active", next = 900))
            insertRuntime(runtime("r5", 5, "active", next = null))
            insertEvent(event("e1", "r1", 10)); insertEvent(event("e2", "r1", 30)); insertEvent(event("e3", "r1", 20))
            insertEvent(event("e4", "r2", 99))
            insertScheduleHistory(history("h1", 5)); insertScheduleHistory(history("h2", 50)); insertScheduleHistory(history("h3", 20))
            insertMasterChange(MasterChangeRow("k2", "a", "banana", 2, 20, "You", null))
            insertMasterChange(MasterChangeRow("k1", "a", "banana", 1, 10, "You", null))
        }
        eq(listOf("b", "a", "c"), s.read { masters() }.map { it.id }, "masters by name, case-insensitive")
        eq(listOf("r5", "r4", "r3", "r2", "r1"), s.read { runtimes() }.map { it.id }, "runtimes by number desc")
        eq(5, s.read { maxRuntimeNumber() }, "maxRuntimeNumber")
        eq(listOf("r2", "r1"), s.read { dueRuntimes(300, 10) }.map { it.id }, "due: active only, nextFireAt asc")
        eq(listOf("r2"), s.read { dueRuntimes(300, 1) }.map { it.id }, "due: limit")
        eq(listOf("r2", "r1", "r4"), s.read { dueRuntimes(5000, 10) }.map { it.id }, "due: paused and null never")
        eq(listOf("e2", "e3", "e1"), s.read { events("r1", 10) }.map { it.id }, "events newest first")
        eq(listOf("h2", "h3", "h1"), s.read { scheduleHistory(10) }.map { it.id }, "history newest finishedAt first")
        eq("h3", s.read { scheduleHistory("h3") }?.id, "history by id")
        eq(listOf("k1", "k2"), s.read { masterChanges("a") }.map { it.id }, "changes oldest first")
    }

    private fun liveLibraryMasterIdsCountsOnlyActiveAndPaused(s: ScheduleStore) {
        s.transaction {
            insertRuntime(runtime("r1", 1, "active")); insertRuntime(runtime("r2", 2, "paused"))
            insertRuntime(runtime("r3", 3, "cancelled")); insertRuntime(runtime("r4", 4, "finished"))
            insertRuntimeItems(listOf(item("i1", "r1", 11), item("i2", "r2", 22), item("i3", "r3", 33), item("i4", "r4", 44)))
        }
        eq(setOf(11L, 22L), s.read { liveLibraryMasterIds() }, "live library ids")
        s.transaction { updateRuntime(runtime("r1", 1, "finished")) }
        eq(setOf(22L), s.read { liveLibraryMasterIds() }, "after r1 finishes")
    }

    private fun occurrenceTimesIsAnInclusiveRangeNewestFirst(s: ScheduleStore) {
        s.transaction {
            insertRuntime(runtime("r1", 1)); insertRuntime(runtime("r2", 2))
            for ((i, at) in listOf(100L, 200L, 300L, 400L).withIndex()) insertOccurrence(occ("a$i", "r1", at))
            insertOccurrence(occ("b", "r2", 250))
        }
        eq(listOf(300L, 200L), s.read { occurrenceTimes("r1", 200, 300, 10) }, "inclusive range, newest first, this runtime only")
        eq(listOf(400L, 300L), s.read { occurrenceTimes("r1", 0, 1000, 2) }, "limit keeps the newest")
        eq(emptyList<Long>(), s.read { occurrenceTimes("r1", 201, 299, 10) }, "empty range")
    }

    private fun occurrencesWithoutHistoryAreOldestFiredFirst(s: ScheduleStore) {
        s.transaction {
            insertRuntime(runtime("r1", 1)); insertRuntime(runtime("r2", 2))
            insertOccurrence(occ("c", "r1", 100).copy(firedAt = 30))
            insertOccurrence(occ("b", "r2", 100).copy(firedAt = 10))
            insertOccurrence(occ("a", "r1", 200).copy(firedAt = 30))
            insertOccurrence(occ("n", "r1", 300))
            insertOccurrence(occ("d", "r1", 400).copy(firedAt = 5, historyRecordedAt = 50))
        }
        eq(listOf("b", "a", "c", "n"), s.read { occurrencesWithoutHistory() }.map { it.id }, "unrecorded: firedAt asc, nulls last, then id")
        s.transaction { updateOccurrence(occurrence("b")!!.copy(historyRecordedAt = 60)) }
        eq(listOf("a", "c", "n"), s.read { occurrencesWithoutHistory() }.map { it.id }, "a recorded one drops out")
    }
}
