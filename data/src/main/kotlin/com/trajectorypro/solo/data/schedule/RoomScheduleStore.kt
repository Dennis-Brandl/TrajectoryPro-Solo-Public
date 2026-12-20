package com.trajectorypro.solo.data.schedule

import android.database.sqlite.SQLiteConstraintException
import com.trajectorypro.solo.data.SoloDatabase
import com.trajectorypro.solo.scheduling.store.DuplicateKeyException
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.MasterChangeRow
import com.trajectorypro.solo.scheduling.store.MasterItemRow
import com.trajectorypro.solo.scheduling.store.MasterScheduleRow
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryRow
import com.trajectorypro.solo.scheduling.store.ScheduleStore
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import java.util.concurrent.Callable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * [ScheduleStore] on a [SoloDatabase] (Plan 6, S4).
 *
 * [transaction]: when this thread is already inside a transaction on the database (an enclosing
 * schedule unit, or a `RoomEngineStore` / `RoomLibraryStore` unit) the block runs directly inside
 * it: no savepoint and no nested `beginTransaction`, so the outer unit commits or rolls back
 * everything. Otherwise it opens one `runInTransaction` (WAL: one writer at a time). The engine's
 * `RoomEngineStore.transaction` called inside the block (`MissionEngine.createInstance`) joins that
 * SQLite transaction the same way, so a scheduled run and its `schedule_item_run` row commit
 * together or not at all. A throw from the block rolls the whole unit back and propagates.
 *
 * Unique keys (`master_schedule_name_uq`, `schedule_occurrence_slot_uq`, `schedule_item_run_uq`)
 * are checked in code before the write, so a [DuplicateKeyException] leaves the transaction clean
 * and a caller may catch it and go on (Room's DAO writes open a nested framework transaction, and a
 * failed statement there would mark the whole transaction failed). The database's unique indexes
 * are the backstop; their `SQLiteConstraintException` maps to the same [DuplicateKeyException].
 * Duplicate ids and updates of missing rows throw [IllegalStateException], as the in-memory store does.
 *
 * [read]: no transaction of its own. On a thread inside a transaction it sees that transaction's
 * writes; otherwise each query runs on a WAL reader connection (committed rows only, never waits on
 * the writer). As with `RoomEngineStore.read`, each query sees the latest commit, not one snapshot
 * across queries. A write through [read] throws [UnsupportedOperationException].
 *
 * Must not be called on the main thread (Room refuses).
 */
class RoomScheduleStore(private val db: SoloDatabase) : ScheduleStore {
    private val dao = db.schedule()
    private val tx = Tx(dao)
    private val readOnly = ReadOnlyTx(tx)

    override fun <T> transaction(block: ScheduleTx.() -> T): T =
        if (db.inTransaction()) tx.block() else db.runInTransaction(Callable { tx.block() })

    override fun <T> read(block: ScheduleTx.() -> T): T = readOnly.block()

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

    private class Tx(private val dao: ScheduleDao) : ScheduleTx {
        /** A UNIQUE violation of [key] becomes [DuplicateKeyException]; any other constraint failure (a primary key, NOT NULL, ...) is rethrown. */
        private inline fun <T> unique(key: String, write: () -> T): T = try {
            write()
        } catch (e: SQLiteConstraintException) {
            if (violatesUniqueKey(key, e.message)) throw DuplicateKeyException(key).also { it.initCause(e) }
            throw e
        }

        // ── masters ──

        override fun insertMaster(row: MasterScheduleRow) {
            check(dao.master(row.id) == null) { "duplicate master id ${row.id}" }
            if (dao.otherMasterNamed(row.name, row.id) != null) throw DuplicateKeyException(MASTER_NAME_UQ)
            unique(MASTER_NAME_UQ) { dao.insertMaster(row.toEntity()) }
        }

        override fun updateMaster(row: MasterScheduleRow) {
            check(dao.master(row.id) != null) { "no master ${row.id}" }
            if (dao.otherMasterNamed(row.name, row.id) != null) throw DuplicateKeyException(MASTER_NAME_UQ)
            unique(MASTER_NAME_UQ) { dao.updateMaster(row.toEntity()) }
        }

        override fun deleteMaster(id: String) {
            dao.deleteMaster(id)
            dao.deleteMasterItems(id)
            dao.unlinkRuntimes(id)
        }

        override fun master(id: String) = dao.master(id)?.toRow()
        override fun masters() = dao.masters().map { it.toRow() }
        override fun masterItems(masterId: String) = dao.masterItems(masterId).map { it.toRow() }

        override fun replaceMasterItems(masterId: String, items: List<MasterItemRow>) {
            dao.deleteMasterItems(masterId)
            if (items.isNotEmpty()) dao.insertMasterItems(items.map { it.toEntity() })
        }

        override fun insertMasterChange(row: MasterChangeRow) = dao.insertMasterChange(row.toEntity())
        override fun masterChanges(masterId: String) = dao.masterChanges(masterId).map { it.toRow() }

        // ── runtimes ──

        override fun maxRuntimeNumber() = dao.maxRuntimeNumber()

        override fun insertRuntime(row: RuntimeScheduleRow) {
            check(dao.runtime(row.id) == null) { "duplicate runtime id ${row.id}" }
            dao.insertRuntime(row.toEntity())
        }

        override fun updateRuntime(row: RuntimeScheduleRow) {
            check(dao.updateRuntime(row.toEntity()) == 1) { "no runtime ${row.id}" }
        }

        override fun runtime(id: String) = dao.runtime(id)?.toRow()
        override fun runtimes() = dao.runtimes().map { it.toRow() }
        override fun liveRuntimeOfMaster(masterId: String) = dao.liveRuntimeOfMaster(masterId)?.toRow()
        override fun dueRuntimes(now: Long, limit: Int) = dao.dueRuntimes(now, limit).map { it.toRow() }

        override fun insertRuntimeItems(items: List<RuntimeItemRow>) {
            if (items.isEmpty()) return
            for (chunk in items.map { it.id }.chunked(500)) {
                check(dao.runtimeItemCount(chunk) == 0) { "duplicate runtime item id among ${chunk.filter { dao.runtimeItem(it) != null }}" }
            }
            check(items.map { it.id }.toSet().size == items.size) { "duplicate runtime item id in ${items.map { it.id }}" }
            dao.insertRuntimeItems(items.map { it.toEntity() })
        }

        override fun updateRuntimeItem(row: RuntimeItemRow) {
            check(dao.updateRuntimeItem(row.toEntity()) == 1) { "no runtime item ${row.id}" }
        }

        override fun runtimeItems(runtimeId: String) = dao.runtimeItems(runtimeId).map { it.toRow() }
        override fun runtimeItem(id: String) = dao.runtimeItem(id)?.toRow()
        override fun liveLibraryMasterIds() = dao.liveLibraryMasterIds().toSet()

        // ── occurrences and item runs ──

        override fun insertOccurrence(row: OccurrenceRow) {
            check(dao.occurrence(row.id) == null) { "duplicate occurrence id ${row.id}" }
            if (dao.occurrenceAt(row.runtimeId, row.scheduledAt) != null) throw DuplicateKeyException(OCCURRENCE_SLOT_UQ)
            unique(OCCURRENCE_SLOT_UQ) { dao.insertOccurrence(row.toEntity()) }
        }

        override fun occurrence(id: String) = dao.occurrence(id)?.toRow()
        override fun occurrences(runtimeId: String, limit: Int) = dao.occurrences(runtimeId, limit).map { it.toRow() }
        override fun maxOccurrenceNumber(runtimeId: String) = dao.maxOccurrenceNumber(runtimeId)
        override fun occurrenceAt(runtimeId: String, scheduledAt: Long) = dao.occurrenceAt(runtimeId, scheduledAt)?.toRow()
        override fun occurrenceTimes(runtimeId: String, from: Long, to: Long, limit: Int) = dao.occurrenceTimes(runtimeId, from, to, limit)

        override fun updateOccurrence(row: OccurrenceRow) {
            check(dao.occurrence(row.id) != null) { "no occurrence ${row.id}" }
            val other = dao.occurrenceAt(row.runtimeId, row.scheduledAt)
            if (other != null && other.id != row.id) throw DuplicateKeyException(OCCURRENCE_SLOT_UQ)
            unique(OCCURRENCE_SLOT_UQ) { dao.updateOccurrence(row.toEntity()) }
        }

        override fun occurrencesWithoutHistory() = dao.occurrencesWithoutHistory().map { it.toRow() }

        override fun insertItemRun(row: ItemRunRow) {
            check(dao.itemRun(row.id) == null) { "duplicate item run id ${row.id}" }
            if (dao.itemRunIdAt(row.occurrenceId, row.itemId) != null) throw DuplicateKeyException(ITEM_RUN_UQ)
            unique(ITEM_RUN_UQ) { dao.insertItemRun(row.toEntity(seq = 0)) }
        }

        override fun updateItemRun(row: ItemRunRow) {
            val current = checkNotNull(dao.itemRun(row.id)) { "no item run ${row.id}" }
            val other = dao.itemRunIdAt(row.occurrenceId, row.itemId)
            if (other != null && other != row.id) throw DuplicateKeyException(ITEM_RUN_UQ)
            unique(ITEM_RUN_UQ) { dao.updateItemRun(row.toEntity(seq = current.seq)) }
        }

        override fun itemRun(id: String) = dao.itemRun(id)?.toRow()

        override fun itemRunsWithStatus(statuses: Set<String>, limit: Int) =
            if (statuses.isEmpty()) emptyList() else dao.itemRunsWithStatus(statuses.toList(), limit).map { it.toRow() }

        override fun itemRunsOfOccurrence(occurrenceId: String) = dao.itemRunsOfOccurrence(occurrenceId).map { it.toRow() }

        override fun itemRunsOfRuntime(runtimeId: String, statuses: Set<String>?) = when {
            statuses == null -> dao.itemRunsOfRuntime(runtimeId)
            statuses.isEmpty() -> emptyList()
            else -> dao.itemRunsOfRuntimeWithStatus(runtimeId, statuses.toList())
        }.map { it.toRow() }

        // ── events and history ──

        override fun insertEvent(row: ScheduleEventRow) = dao.insertEvent(row.toEntity())
        override fun events(runtimeId: String, limit: Int) = dao.events(runtimeId, limit).map { it.toRow() }
        override fun lastEventOf(runtimeId: String, action: String) = dao.lastEventOf(runtimeId, action)?.toRow()

        override fun insertScheduleHistory(row: ScheduleHistoryRow) {
            check(dao.scheduleHistory(row.id) == null) { "duplicate schedule history id ${row.id}" }
            dao.insertScheduleHistory(row.toEntity())
        }

        override fun scheduleHistory(limit: Int) = dao.scheduleHistory(limit).map { it.toRow() }
        override fun scheduleHistory(id: String) = dao.scheduleHistory(id)?.toRow()
        override fun scheduleHistoryBefore(finishedBefore: Long) = dao.scheduleHistoryBefore(finishedBefore)
        override fun deleteScheduleHistory(id: String) = dao.deleteScheduleHistory(id) > 0
    }

    internal companion object {
        /**
         * Whether SQLite's constraint [message] is a UNIQUE violation of the named [key]: SQLite names
         * the index's columns (`UNIQUE constraint failed: schedule_occurrence.runtime_id, schedule_occurrence.scheduled_at`),
         * or the index itself for an expression index.
         */
        fun violatesUniqueKey(key: String, message: String?): Boolean {
            val m = message ?: return false
            if (!m.contains("UNIQUE constraint failed", ignoreCase = true)) return false
            val columns = UNIQUE_COLUMNS[key] ?: return false
            val failed = m.substringAfter("failed:").substringBefore(" (").trim()
            return failed == columns || failed == "index '$key'"
        }

        private val UNIQUE_COLUMNS = mapOf(
            "master_schedule_name_uq" to "master_schedule.name",
            "schedule_occurrence_slot_uq" to "schedule_occurrence.runtime_id, schedule_occurrence.scheduled_at",
            "schedule_item_run_uq" to "schedule_item_run.occurrence_id, schedule_item_run.item_id",
        )

        const val MASTER_NAME_UQ = "master_schedule_name_uq"
        const val OCCURRENCE_SLOT_UQ = "schedule_occurrence_slot_uq"
        const val ITEM_RUN_UQ = "schedule_item_run_uq"

        val STRINGS = ListSerializer(String.serializer())
        fun encodeList(l: List<String>?): String? = l?.let { Json.encodeToString(STRINGS, it) }
        fun decodeList(s: String?): List<String>? = s?.let { Json.decodeFromString(STRINGS, it) }

        fun MasterScheduleRow.toEntity() = MasterScheduleEntity(id, name, description, recurrence, revision, createdAt, updatedAt)
        fun MasterScheduleEntity.toRow() = MasterScheduleRow(id, name, description, recurrence, revision, createdAt, updatedAt)

        fun MasterItemRow.toEntity() = MasterScheduleItemEntity(
            id, masterId, parentItemId, position, workflowOid, workflowName, workflowVersion, encodeList(triggerOn), params,
        )
        fun MasterScheduleItemEntity.toRow() = MasterItemRow(
            id, masterId, parentItemId, position, workflowOid, workflowName, workflowVersion, decodeList(triggerOn), params,
        )

        fun MasterChangeRow.toEntity() = MasterScheduleChangeEntity(0, id, masterId, masterName, version, at, actorName, reason)
        fun MasterScheduleChangeEntity.toRow() = MasterChangeRow(id, masterId, masterName, version, at, actorName, reason)

        fun RuntimeScheduleRow.toEntity() = RuntimeScheduleEntity(
            id = id, masterScheduleId = masterScheduleId, runtimeNumber = runtimeNumber, label = label, name = name,
            recurrence = recurrence, timeZone = timeZone, masterRevision = masterRevision, status = status, nextFireAt = nextFireAt,
            missedFrom = missedFrom, missedTo = missedTo, catchupMode = catchupMode, catchupCursor = catchupCursor,
            catchupTo = catchupTo, enabledAt = enabledAt, pausedAt = pausedAt, endedAt = endedAt, removedAt = removedAt,
        )
        fun RuntimeScheduleEntity.toRow() = RuntimeScheduleRow(
            id = id, masterScheduleId = masterScheduleId, runtimeNumber = runtimeNumber, label = label, name = name,
            recurrence = recurrence, timeZone = timeZone, masterRevision = masterRevision, status = status, nextFireAt = nextFireAt,
            missedFrom = missedFrom, missedTo = missedTo, catchupMode = catchupMode, catchupCursor = catchupCursor,
            catchupTo = catchupTo, enabledAt = enabledAt, pausedAt = pausedAt, endedAt = endedAt, removedAt = removedAt,
        )

        fun RuntimeItemRow.toEntity() = RuntimeScheduleItemEntity(
            id = id, runtimeId = runtimeId, parentItemId = parentItemId, position = position, triggerOn = encodeList(triggerOn),
            params = params, libraryMasterId = libraryMasterId, specJson = specJson, masterName = masterName, masterOid = masterOid,
            masterVersion = masterVersion, masterState = masterState, disabled = disabled, disabledAt = disabledAt,
        )
        fun RuntimeScheduleItemEntity.toRow() = RuntimeItemRow(
            id = id, runtimeId = runtimeId, parentItemId = parentItemId, position = position, triggerOn = decodeList(triggerOn),
            params = params, libraryMasterId = libraryMasterId, specJson = specJson, masterName = masterName, masterOid = masterOid,
            masterVersion = masterVersion, masterState = masterState, disabled = disabled, disabledAt = disabledAt,
        )

        fun OccurrenceRow.toEntity() = ScheduleOccurrenceEntity(id, runtimeId, number, scheduledAt, firedAt, origin, historyRecordedAt)
        fun ScheduleOccurrenceEntity.toRow() = OccurrenceRow(id, runtimeId, number, scheduledAt, firedAt, origin, historyRecordedAt)

        fun ItemRunRow.toEntity(seq: Long) = ScheduleItemRunEntity(
            seq = seq, id = id, occurrenceId = occurrenceId, itemId = itemId, parentRunId = parentRunId,
            workflowInstanceId = workflowInstanceId, runtimeLabel = runtimeLabel, status = status, finalState = finalState,
            triggerValues = triggerValues, detail = detail, acknowledgedAt = acknowledgedAt, createdAt = createdAt,
            finishedAt = finishedAt, lostSeenAt = lostSeenAt,
        )
        fun ScheduleItemRunEntity.toRow() = ItemRunRow(
            id = id, occurrenceId = occurrenceId, itemId = itemId, parentRunId = parentRunId,
            workflowInstanceId = workflowInstanceId, runtimeLabel = runtimeLabel, status = status, finalState = finalState,
            triggerValues = triggerValues, detail = detail, acknowledgedAt = acknowledgedAt, createdAt = createdAt,
            finishedAt = finishedAt, lostSeenAt = lostSeenAt,
        )

        fun ScheduleEventRow.toEntity() = ScheduleEventEntity(0, id, runtimeId, masterId, at, action, actorKind, actorName, reason, detail)
        fun ScheduleEventEntity.toRow() = ScheduleEventRow(id, runtimeId, masterId, at, action, actorKind, actorName, reason, detail)

        fun ScheduleHistoryRow.toEntity() = ScheduleHistoryEntity(
            0, id, runtimeId, occurrenceId, label, scheduleName, occurrenceNumber, scheduledAt, firedAt, finishedAt, origin, workflows,
        )
        fun ScheduleHistoryEntity.toRow() = ScheduleHistoryRow(
            id, runtimeId, occurrenceId, label, scheduleName, occurrenceNumber, scheduledAt, firedAt, finishedAt, origin, workflows,
        )
    }
}
