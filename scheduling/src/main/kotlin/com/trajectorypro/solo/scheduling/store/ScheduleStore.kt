package com.trajectorypro.solo.scheduling.store

import java.util.concurrent.locks.ReentrantLock

/** Thrown by an insert that breaks a unique key; [key] names it (`master_schedule_name_uq`, `schedule_occurrence_slot_uq`, `schedule_item_run_uq`). */
class DuplicateKeyException(val key: String) : RuntimeException(key)

interface ScheduleStore {
    /** All-or-nothing; a nested call joins the enclosing transaction; a throw rolls everything back. */
    fun <T> transaction(block: ScheduleTx.() -> T): T

    /** A read-only view of committed state; a write through it is an error. */
    fun <T> read(block: ScheduleTx.() -> T): T = transaction(block)
}

interface ScheduleTx {
    // masters
    fun insertMaster(row: MasterScheduleRow)
    fun updateMaster(row: MasterScheduleRow)
    /** Removes the Master and its items; its Runtimes stay with `masterScheduleId` set to null; its changes stay. */
    fun deleteMaster(id: String)
    fun master(id: String): MasterScheduleRow?
    /** Name order, ASCII case-insensitive. Names are unique under that fold: insert/update throw [DuplicateKeyException] `master_schedule_name_uq`. */
    fun masters(): List<MasterScheduleRow>
    /** By position, then id. */
    fun masterItems(masterId: String): List<MasterItemRow>
    fun replaceMasterItems(masterId: String, items: List<MasterItemRow>)
    fun insertMasterChange(row: MasterChangeRow)
    /** Oldest first. */
    fun masterChanges(masterId: String): List<MasterChangeRow>

    // runtimes
    /** 0 when there is none (S7). */
    fun maxRuntimeNumber(): Int
    fun insertRuntime(row: RuntimeScheduleRow)
    fun updateRuntime(row: RuntimeScheduleRow)
    fun runtime(id: String): RuntimeScheduleRow?
    /** runtime_number descending. */
    fun runtimes(): List<RuntimeScheduleRow>
    /** The active or paused Runtime of [masterId]. */
    fun liveRuntimeOfMaster(masterId: String): RuntimeScheduleRow?
    /** Active, `nextFireAt <= now`, `nextFireAt` ascending, at most [limit]. */
    fun dueRuntimes(now: Long, limit: Int): List<RuntimeScheduleRow>
    fun insertRuntimeItems(items: List<RuntimeItemRow>)
    fun updateRuntimeItem(row: RuntimeItemRow)
    /** By position, then id. */
    fun runtimeItems(runtimeId: String): List<RuntimeItemRow>
    fun runtimeItem(id: String): RuntimeItemRow?
    /** Library masters of the items of active/paused Runtimes. */
    fun liveLibraryMasterIds(): Set<Long>

    // occurrences and item runs
    /** [DuplicateKeyException] `schedule_occurrence_slot_uq` on (runtimeId, scheduledAt). */
    fun insertOccurrence(row: OccurrenceRow)
    fun occurrence(id: String): OccurrenceRow?
    /**
     * Newest first (number descending, then scheduledAt descending), at most [limit]. Every caller
     * bounds it: a 1-minute interval adds ~1,440 rows a day (tests pass `Int.MAX_VALUE` to see all).
     */
    fun occurrences(runtimeId: String, limit: Int): List<OccurrenceRow>
    /** The highest occurrence number of [runtimeId], or null when it has none. */
    fun maxOccurrenceNumber(runtimeId: String): Int?
    fun occurrenceAt(runtimeId: String, scheduledAt: Long): OccurrenceRow?
    /** The `scheduledAt` of [runtimeId]'s occurrences with from <= scheduledAt <= to, descending, at most [limit]. */
    fun occurrenceTimes(runtimeId: String, from: Long, to: Long, limit: Int): List<Long>
    fun updateOccurrence(row: OccurrenceRow)
    /** Occurrences not yet written to schedule history (`historyRecordedAt` null), `firedAt` ascending (nulls last), then id. */
    fun occurrencesWithoutHistory(): List<OccurrenceRow>
    /** [DuplicateKeyException] `schedule_item_run_uq` on (occurrenceId, itemId). */
    fun insertItemRun(row: ItemRunRow)
    fun updateItemRun(row: ItemRunRow)
    fun itemRun(id: String): ItemRunRow?
    /** createdAt ascending, at most [limit]. */
    fun itemRunsWithStatus(statuses: Set<String>, limit: Int): List<ItemRunRow>
    fun itemRunsOfOccurrence(occurrenceId: String): List<ItemRunRow>
    /** Item runs of every occurrence of [runtimeId], filtered by [statuses] when not null; createdAt ascending. */
    fun itemRunsOfRuntime(runtimeId: String, statuses: Set<String>?): List<ItemRunRow>

    // events and history
    fun insertEvent(row: ScheduleEventRow)
    /** Newest first (among equal instants the later insert is newer), at most [limit]. */
    fun events(runtimeId: String, limit: Int): List<ScheduleEventRow>
    /** The newest event of [runtimeId] with [action], or null. */
    fun lastEventOf(runtimeId: String, action: String): ScheduleEventRow?
    fun insertScheduleHistory(row: ScheduleHistoryRow)
    /** finishedAt descending (ties in insert order), at most [limit]. */
    fun scheduleHistory(limit: Int): List<ScheduleHistoryRow>
    fun scheduleHistory(id: String): ScheduleHistoryRow?
    /** Every pass with finishedAt < [finishedBefore], in no promised order; never reads the workflows JSON. */
    fun scheduleHistoryBefore(finishedBefore: Long): List<ScheduleHistoryBrief>
    /** Delete the pass [id]; false when there is none. Its occurrence stays marked as recorded, so it is not written again. */
    fun deleteScheduleHistory(id: String): Boolean
}

/** Master names are unique and ordered under SQLite `COLLATE NOCASE`: only A-Z fold to a-z, so A-umlaut and a-umlaut differ. */
internal fun asciiFold(s: String): String =
    buildString(s.length) { for (c in s) append(if (c in 'A'..'Z') c + 32 else c) }

/** Copy-on-write snapshot store: one global re-entrant lock; nested transactions join; a throw restores the snapshot. */
class InMemoryScheduleStore : ScheduleStore {
    private class Tables(
        val masters: LinkedHashMap<String, MasterScheduleRow> = LinkedHashMap(),
        val masterItems: LinkedHashMap<String, MasterItemRow> = LinkedHashMap(),
        val changes: ArrayList<MasterChangeRow> = ArrayList(),
        val runtimes: LinkedHashMap<String, RuntimeScheduleRow> = LinkedHashMap(),
        val runtimeItems: LinkedHashMap<String, RuntimeItemRow> = LinkedHashMap(),
        val occurrences: LinkedHashMap<String, OccurrenceRow> = LinkedHashMap(),
        val itemRuns: LinkedHashMap<String, ItemRunRow> = LinkedHashMap(),
        val events: ArrayList<ScheduleEventRow> = ArrayList(),
        val history: LinkedHashMap<String, ScheduleHistoryRow> = LinkedHashMap(),
    ) {
        fun copy() = Tables(
            LinkedHashMap(masters), LinkedHashMap(masterItems), ArrayList(changes), LinkedHashMap(runtimes),
            LinkedHashMap(runtimeItems), LinkedHashMap(occurrences), LinkedHashMap(itemRuns), ArrayList(events),
            LinkedHashMap(history),
        )
    }

    private val lock = ReentrantLock()
    /** Published at commit and never mutated afterwards, so [read] needs no lock. */
    @Volatile private var committed = Tables()
    private var working: Tables? = null

    override fun <T> read(block: ScheduleTx.() -> T): T {
        val w = if (lock.isHeldByCurrentThread) working else null
        return ReadOnlyTx(Tx(w ?: committed)).block()
    }

    override fun <T> transaction(block: ScheduleTx.() -> T): T {
        lock.lock()
        try {
            working?.let { return Tx(it).block() }
            val snap = committed.copy()
            working = snap
            try {
                val r = Tx(snap).block()
                committed = snap
                return r
            } finally {
                working = null
            }
        } finally {
            lock.unlock()
        }
    }

    private class ReadOnlyTx(inner: ScheduleTx) : ScheduleTx by inner {
        private fun refuse(): Nothing = throw UnsupportedOperationException("write inside ScheduleStore.read")
        override fun insertMaster(row: MasterScheduleRow) = refuse()
        override fun updateMaster(row: MasterScheduleRow) = refuse()
        override fun deleteMaster(id: String) = refuse()
        override fun replaceMasterItems(masterId: String, items: List<MasterItemRow>) = refuse()
        override fun insertMasterChange(row: MasterChangeRow) = refuse()
        override fun insertRuntime(row: RuntimeScheduleRow) = refuse()
        override fun updateRuntime(row: RuntimeScheduleRow) = refuse()
        override fun insertRuntimeItems(items: List<RuntimeItemRow>) = refuse()
        override fun updateRuntimeItem(row: RuntimeItemRow) = refuse()
        override fun insertOccurrence(row: OccurrenceRow) = refuse()
        override fun updateOccurrence(row: OccurrenceRow) = refuse()
        override fun insertItemRun(row: ItemRunRow) = refuse()
        override fun updateItemRun(row: ItemRunRow) = refuse()
        override fun insertEvent(row: ScheduleEventRow) = refuse()
        override fun insertScheduleHistory(row: ScheduleHistoryRow) = refuse()
        override fun deleteScheduleHistory(id: String): Boolean = refuse()
    }

    private class Tx(val t: Tables) : ScheduleTx {
        private fun checkMasterName(row: MasterScheduleRow) {
            val folded = asciiFold(row.name)
            if (t.masters.values.any { it.id != row.id && asciiFold(it.name) == folded }) throw DuplicateKeyException("master_schedule_name_uq")
        }

        override fun insertMaster(row: MasterScheduleRow) {
            check(row.id !in t.masters) { "duplicate master id ${row.id}" }
            checkMasterName(row)
            t.masters[row.id] = row
        }

        override fun updateMaster(row: MasterScheduleRow) {
            check(row.id in t.masters) { "no master ${row.id}" }
            checkMasterName(row)
            t.masters[row.id] = row
        }

        override fun deleteMaster(id: String) {
            t.masters.remove(id)
            t.masterItems.values.removeIf { it.masterId == id }
            for ((k, r) in t.runtimes.entries.toList()) if (r.masterScheduleId == id) t.runtimes[k] = r.copy(masterScheduleId = null)
        }

        override fun master(id: String) = t.masters[id]

        override fun masters() =
            t.masters.values.sortedWith(compareBy<MasterScheduleRow> { asciiFold(it.name) }.thenBy { it.name })

        override fun masterItems(masterId: String) =
            t.masterItems.values.filter { it.masterId == masterId }.sortedWith(compareBy({ it.position }, { it.id }))

        override fun replaceMasterItems(masterId: String, items: List<MasterItemRow>) {
            t.masterItems.values.removeIf { it.masterId == masterId }
            items.forEach { t.masterItems[it.id] = it }
        }

        override fun insertMasterChange(row: MasterChangeRow) { t.changes.add(row) }

        override fun masterChanges(masterId: String) = t.changes.filter { it.masterId == masterId }.sortedBy { it.at }

        override fun maxRuntimeNumber() = t.runtimes.values.maxOfOrNull { it.runtimeNumber } ?: 0

        override fun insertRuntime(row: RuntimeScheduleRow) {
            check(row.id !in t.runtimes) { "duplicate runtime id ${row.id}" }
            t.runtimes[row.id] = row
        }

        override fun updateRuntime(row: RuntimeScheduleRow) {
            check(row.id in t.runtimes) { "no runtime ${row.id}" }
            t.runtimes[row.id] = row
        }

        override fun runtime(id: String) = t.runtimes[id]

        override fun runtimes() = t.runtimes.values.sortedByDescending { it.runtimeNumber }

        override fun liveRuntimeOfMaster(masterId: String) =
            t.runtimes.values.firstOrNull { it.masterScheduleId == masterId && it.status in RuntimeScheduleStatus.LIVE }

        override fun dueRuntimes(now: Long, limit: Int) =
            t.runtimes.values.filter { it.status == RuntimeScheduleStatus.ACTIVE && it.nextFireAt != null && it.nextFireAt <= now }
                .sortedWith(compareBy({ it.nextFireAt }, { it.runtimeNumber })).take(limit)

        override fun insertRuntimeItems(items: List<RuntimeItemRow>) {
            items.forEach { check(it.id !in t.runtimeItems) { "duplicate runtime item id ${it.id}" } }
            items.forEach { t.runtimeItems[it.id] = it }
        }

        override fun updateRuntimeItem(row: RuntimeItemRow) {
            check(row.id in t.runtimeItems) { "no runtime item ${row.id}" }
            t.runtimeItems[row.id] = row
        }

        override fun runtimeItems(runtimeId: String) =
            t.runtimeItems.values.filter { it.runtimeId == runtimeId }.sortedWith(compareBy({ it.position }, { it.id }))

        override fun runtimeItem(id: String) = t.runtimeItems[id]

        override fun liveLibraryMasterIds(): Set<Long> {
            val live = t.runtimes.values.filter { it.status in RuntimeScheduleStatus.LIVE }.map { it.id }.toSet()
            return t.runtimeItems.values.filter { it.runtimeId in live }.map { it.libraryMasterId }.toSet()
        }

        override fun insertOccurrence(row: OccurrenceRow) {
            check(row.id !in t.occurrences) { "duplicate occurrence id ${row.id}" }
            if (t.occurrences.values.any { it.runtimeId == row.runtimeId && it.scheduledAt == row.scheduledAt }) {
                throw DuplicateKeyException("schedule_occurrence_slot_uq")
            }
            t.occurrences[row.id] = row
        }

        override fun occurrence(id: String) = t.occurrences[id]

        override fun occurrences(runtimeId: String, limit: Int) =
            t.occurrences.values.filter { it.runtimeId == runtimeId }
                .sortedWith(compareByDescending<OccurrenceRow> { it.number }.thenByDescending { it.scheduledAt }).take(limit)

        override fun maxOccurrenceNumber(runtimeId: String) =
            t.occurrences.values.filter { it.runtimeId == runtimeId }.maxOfOrNull { it.number }

        override fun occurrenceAt(runtimeId: String, scheduledAt: Long) =
            t.occurrences.values.firstOrNull { it.runtimeId == runtimeId && it.scheduledAt == scheduledAt }

        override fun occurrenceTimes(runtimeId: String, from: Long, to: Long, limit: Int) =
            t.occurrences.values.filter { it.runtimeId == runtimeId && it.scheduledAt in from..to }
                .map { it.scheduledAt }.sortedDescending().take(limit)

        override fun updateOccurrence(row: OccurrenceRow) {
            check(row.id in t.occurrences) { "no occurrence ${row.id}" }
            t.occurrences[row.id] = row
        }

        override fun occurrencesWithoutHistory() =
            t.occurrences.values.filter { it.historyRecordedAt == null }
                .sortedWith(compareBy<OccurrenceRow, Long?>(nullsLast()) { it.firedAt }.thenBy { it.id })

        override fun insertItemRun(row: ItemRunRow) {
            check(row.id !in t.itemRuns) { "duplicate item run id ${row.id}" }
            if (t.itemRuns.values.any { it.occurrenceId == row.occurrenceId && it.itemId == row.itemId }) {
                throw DuplicateKeyException("schedule_item_run_uq")
            }
            t.itemRuns[row.id] = row
        }

        override fun updateItemRun(row: ItemRunRow) {
            check(row.id in t.itemRuns) { "no item run ${row.id}" }
            t.itemRuns[row.id] = row
        }

        override fun itemRun(id: String) = t.itemRuns[id]

        override fun itemRunsWithStatus(statuses: Set<String>, limit: Int) =
            t.itemRuns.values.filter { it.status in statuses }.sortedBy { it.createdAt }.take(limit)

        override fun itemRunsOfOccurrence(occurrenceId: String) =
            t.itemRuns.values.filter { it.occurrenceId == occurrenceId }.sortedBy { it.createdAt }

        override fun itemRunsOfRuntime(runtimeId: String, statuses: Set<String>?): List<ItemRunRow> {
            val occs = t.occurrences.values.filter { it.runtimeId == runtimeId }.map { it.id }.toSet()
            return t.itemRuns.values.filter { it.occurrenceId in occs && (statuses == null || it.status in statuses) }.sortedBy { it.createdAt }
        }

        override fun insertEvent(row: ScheduleEventRow) { t.events.add(row) }

        /** Newest first; among equal instants the later insert is newer. */
        override fun events(runtimeId: String, limit: Int) =
            t.events.filter { it.runtimeId == runtimeId }.asReversed().sortedByDescending { it.at }.take(limit)

        override fun lastEventOf(runtimeId: String, action: String) =
            t.events.filter { it.runtimeId == runtimeId && it.action == action }.asReversed().maxByOrNull { it.at }

        override fun insertScheduleHistory(row: ScheduleHistoryRow) {
            check(row.id !in t.history) { "duplicate schedule history id ${row.id}" }
            t.history[row.id] = row
        }

        override fun scheduleHistory(limit: Int) = t.history.values.sortedByDescending { it.finishedAt }.take(limit)

        override fun scheduleHistory(id: String) = t.history[id]

        override fun scheduleHistoryBefore(finishedBefore: Long) =
            t.history.values.filter { it.finishedAt < finishedBefore }.map { ScheduleHistoryBrief(it.id, it.label, it.scheduleName, it.finishedAt) }

        override fun deleteScheduleHistory(id: String) = t.history.remove(id) != null
    }
}
