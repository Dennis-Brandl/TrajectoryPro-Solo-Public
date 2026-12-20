package com.trajectorypro.solo.data

import android.database.SQLException
import com.trajectorypro.solo.engine.store.ControlEventRow
import com.trajectorypro.solo.engine.store.DuplicateChildCreationException
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.HistoryRow
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.JsonbRows
import com.trajectorypro.solo.engine.store.ReadOnlyStoreTx
import com.trajectorypro.solo.engine.store.RuntimeCounters
import com.trajectorypro.solo.engine.store.SignatureRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StepRunRow
import com.trajectorypro.solo.engine.store.StoreTransactionFailedException
import com.trajectorypro.solo.engine.store.StoreTransactionPoisonedException
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.engine.store.TraceRow
import java.util.concurrent.Callable
import kotlinx.serialization.json.JsonElement

/**
 * A `workflow_instance` or `step_instance` row's JSON columns would exceed [RoomEngineStore.MAX_ROW_JSON_BYTES].
 * Thrown BEFORE the write, so it does not poison the transaction: the unit rolls back as usual, and the
 * engine settles that one run errored from its last committed row.
 */
class RowTooLargeException(table: String, id: String, bytes: Long) :
    IllegalStateException("$table row $id: JSON columns are $bytes bytes, over the ${RoomEngineStore.MAX_ROW_JSON_BYTES}-byte limit")

/**
 * [EngineStore] on a [SoloDatabase].
 *
 * [transaction]: only the outermost call on a thread opens `runInTransaction` (WAL: `BEGIN
 * IMMEDIATE`, one writer at a time, so transactions are serializable across all instances). Nested
 * calls run their block directly inside it — no savepoint, and no nested `beginTransaction`, which
 * would mark the whole transaction failed when the outer block catches an inner throw.
 *
 * Store failures poison the transaction (the [EngineStore.transaction] rule). Room's generated DAO
 * writes open their own nested framework transaction, so a failed statement marks the outer
 * transaction failed; and on FULL / IOERR / NOMEM SQLite may already have rolled the whole
 * transaction back, which leaves the connection in autocommit. So every DAO call made inside a
 * transaction goes through [Tx.s]: an `android.database.SQLException` is remembered (per thread)
 * and rethrown; from then on every [StoreTx] call throws [StoreTransactionPoisonedException], so
 * nothing autocommits; and the outermost call throws [StoreTransactionFailedException] (cause = the
 * first failure; a ROLLBACK error is attached as suppressed) instead of returning or silently rolling back.
 *
 * Row-size guard: [Tx.insertInstance], [Tx.updateInstance] and [Tx.upsertStep] refuse a row whose
 * JSON columns encode to more than [MAX_ROW_JSON_BYTES] UTF-8 bytes ([RowTooLargeException], before
 * the write). Android reads a row through a ~2 MB CursorWindow, so a bigger row would write fine
 * but throw `SQLiteBlobTooBigException` on every later read, including the candidate scans that
 * every run depends on. History rows are not refused here: the engine fits them to a byte budget before
 * insert (`HistoryLimits`, Plan 9), and they are read one at a time, never scanned.
 *
 * [read]: on a thread inside [transaction] it joins that transaction; otherwise each DAO query runs
 * on its own, outside any transaction, which Android serves from a WAL reader connection (no wait
 * for a writer, committed rows only). Ruling: each query in a `read` sees the latest commit, not one
 * snapshot across queries; the engine's read paths tolerate this (every one either reads a single
 * row or is re-checked under the instance lock).
 *
 * Must not be called on the main thread (Room refuses).
 */
class RoomEngineStore(private val db: SoloDatabase) : EngineStore {
    private val dao = db.store()
    private val depth = ThreadLocal<Int>()
    /** This thread's running transaction's first store failure. */
    private val poison = ThreadLocal<Throwable>()
    private val tx = Tx()
    private val converters = Converters()

    override fun <T> transaction(block: StoreTx.() -> T): T {
        val d = depth.get() ?: 0
        if (d > 0) {
            depth.set(d + 1)
            try {
                return tx.block()
            } finally {
                depth.set(d)
            }
        }
        depth.set(1)
        poison.remove()
        try {
            return db.runInTransaction(Callable {
                val r = try {
                    tx.block()
                } catch (e: Throwable) {
                    poison.get()?.let { throw failed(it, e) }
                    throw e
                }
                poison.get()?.let { throw failed(it, null) }
                r
            })
        } catch (e: Throwable) {
            val cause = poison.get() ?: throw e
            if (e is StoreTransactionFailedException && e.cause === cause) throw e
            throw failed(cause, e) // the ROLLBACK itself threw (e.g. SQLite had already rolled back)
        } finally {
            depth.set(0)
            poison.remove()
        }
    }

    private fun failed(cause: Throwable, thrown: Throwable?) = StoreTransactionFailedException(cause).also {
        if (thrown != null && thrown !== cause && thrown.cause !== cause) it.addSuppressed(thrown)
    }

    override fun <T> read(block: StoreTx.() -> T): T = ReadOnlyStoreTx(tx).block()

    private fun jsonBytes(vararg columns: JsonElement?): Long = columns.sumOf { c ->
        when (c) {
            null -> 0L
            is kotlinx.serialization.json.JsonObject -> utf8Length(converters.objectToText(c)!!)
            is kotlinx.serialization.json.JsonArray -> utf8Length(converters.arrayToText(c)!!)
            else -> utf8Length(c.toString())
        }
    }

    private fun guardInstance(r: InstanceRow) {
        val n = jsonBytes(r.specJson, r.startingParams, r.propertyStore, r.engineState)
        if (n > MAX_ROW_JSON_BYTES) throw RowTooLargeException("workflow_instance", r.id, n)
    }

    private fun guardStep(r: StepRow) {
        val n = jsonBytes(r.stepParams)
        if (n > MAX_ROW_JSON_BYTES) throw RowTooLargeException("step_instance", r.id, n)
    }

    private inner class Tx : StoreTx {
        /** Every DAO call: refused once poisoned; a store failure inside a transaction poisons it. */
        fun <T> s(op: () -> T): T {
            val inTx = (depth.get() ?: 0) > 0
            if (inTx) poison.get()?.let { throw StoreTransactionPoisonedException(it) }
            try {
                return op()
            } catch (e: SQLException) {
                if (inTx && poison.get() == null) poison.set(e)
                throw e
            }
        }

        override fun insertInstance(row: InstanceRow): String = s {
            // RESERVED rule (E.2.1): a check-before-insert, as in memory (v1 never sets the columns).
            val byStep = row.createdByStepInstanceId
            if (byStep != null && dao.childCreatedBy(byStep, row.createdByStepStartedAt)) {
                throw DuplicateChildCreationException(byStep, row.createdByStepStartedAt)
            }
            val r = JsonbRows.instance(row)
            guardInstance(r)
            dao.insertInstance(InstanceEntity.of(r))
            row.id
        }

        override fun instance(id: String) = s { dao.instance(id)?.toRow() }

        override fun updateInstance(row: InstanceRow) = s {
            val r = JsonbRows.instance(row)
            guardInstance(r)
            check(dao.updateInstance(InstanceEntity.of(r)) == 1) { "no instance ${row.id}" }
        }

        override fun instancesByStatus(statuses: Set<String>) = s { dao.instancesByStatus(statuses).map { it.toRow() } }

        override fun finishedInstances(statuses: Set<String>, endedBefore: Long, limit: Int) =
            s { dao.finishedInstances(statuses, endedBefore, limit).map { it.toRow() } }

        override fun deleteInstance(id: String) = s {
            dao.deleteSteps(id)
            dao.deleteTrace(id)
            dao.deleteInstance(id)
        }

        override fun steps(instanceId: String) = s { dao.steps(instanceId).map { it.toRow() } }

        override fun upsertStep(row: StepRow) = s {
            val r = JsonbRows.step(row)
            guardStep(r)
            dao.deleteStepDuplicates(row.instanceId, row.stepOid, row.id)
            val seq = dao.stepSeq(row.id) ?: nextSeq()
            dao.upsertStep(StepEntity.of(r.copy(seq = seq)))
        }

        private fun nextSeq(): Long {
            val seq = dao.nextStepSeq() ?: 1L
            dao.saveStoreCounters(StoreCountersEntity(nextStepSeq = seq + 1))
            return seq
        }

        override fun deleteStep(id: String) = s { dao.deleteStep(id) }

        override fun appendTrace(row: TraceRow): Long = s { dao.appendTrace(TraceEntity.of(row)) }
        override fun trace(instanceId: String) = s { dao.trace(instanceId).map { it.toRow() } }

        override fun insertHistory(row: HistoryRow) = s { dao.insertHistory(HistoryEntity.of(JsonbRows.history(row))) }
        override fun history(instanceId: String) = s { dao.history(instanceId)?.toRow() }

        override fun historySummaries(finalStates: Set<String>?, masterOids: Set<String>?, limit: Int) = s {
            dao.historySummaries(
                anyStates = finalStates == null, states = finalStates ?: emptySet(),
                anyMasters = masterOids == null, masters = masterOids ?: emptySet(), limit = limit.coerceAtLeast(0),
            ).map { it.toSummary() }
        }

        override fun historyById(id: String) = s { dao.historyById(id)?.toRow() }
        override fun historyByInstance(instanceId: String) = s { dao.historyByInstance(instanceId)?.toSummary() }

        override fun deleteHistory(historyId: String): Boolean = s {
            val instanceId = dao.historyInstanceId(historyId) ?: return@s false
            dao.deleteHistory(instanceId)
            dao.deleteStepRuns(instanceId)
            dao.deleteSignatures(instanceId)
            dao.deleteControlEvents(instanceId)
            true
        }

        override fun upsertStepRun(row: StepRunRow) = s { dao.upsertStepRun(StepRunEntity.of(JsonbRows.stepRun(row))) }
        override fun stepRuns(instanceId: String) = s { dao.stepRuns(instanceId).map { it.toRow() } }

        override fun insertSignature(row: SignatureRow) = s { dao.insertSignature(SignatureEntity.of(row)) }
        override fun signatures(instanceId: String) = s { dao.signatures(instanceId).map { it.toRow() } }
        override fun supersedeSignatures(instanceId: String, stepOid: String, atMs: Long) =
            s { dao.supersedeSignatures(instanceId, stepOid, atMs) }

        override fun appendControlEvent(row: ControlEventRow) = s { dao.appendControlEvent(ControlEventEntity.of(row)); Unit }
        override fun controlEvents(instanceId: String) = s { dao.controlEvents(instanceId).map { it.toRow() } }

        override fun envResources(): EnvResourceRegistry =
            s { dao.envRegistry() }?.let(Converters::textToRegistry) ?: EnvResourceRegistry()

        override fun saveEnvResources(reg: EnvResourceRegistry) =
            s { dao.saveEnvRegistry(EnvRegistryEntity(document = Converters.registryToText(reg))) }

        override fun runtimeCounters() = s { dao.runtimeCounters() }?.toRow() ?: RuntimeCounters()
        override fun saveRuntimeCounters(c: RuntimeCounters) = s { dao.saveRuntimeCounters(RuntimeCountersEntity.of(c)) }
        override fun runtimeLabelExists(label: String) = s { dao.runtimeLabelExists(label) }

        override fun dueWakeups(nowMs: Long) = s { dao.dueWakeups(nowMs).map { it.instanceId to it.id } }
    }

    companion object {
        /** Largest UTF-8 size of one instance / step row's JSON columns together (1 MiB, half the CursorWindow). */
        const val MAX_ROW_JSON_BYTES = 1_048_576L

        /** UTF-8 byte length without allocating the encoded bytes. */
        internal fun utf8Length(s: String): Long {
            var n = 0L
            var i = 0
            while (i < s.length) {
                val c = s[i]
                n += when {
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> { i++; 4 }
                    else -> 3
                }
                i++
            }
            return n
        }
    }
}
