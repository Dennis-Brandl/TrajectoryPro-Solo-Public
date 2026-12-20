package com.trajectorypro.solo.engine.store

import java.util.concurrent.locks.ReentrantLock

/**
 * Copy-on-write snapshot store. One global re-entrant lock; nested transactions join the outer one.
 *
 * Store failures (the [EngineStore.transaction] poisoning rule): this store's only failing store
 * calls are [StoreTx.insertInstance]'s uniqueness checks, a duplicate instance id or runtime label.
 * Those checks stand in for a Room unique-index violation, so they poison the transaction exactly
 * as Room does: later calls throw [StoreTransactionPoisonedException], and the outermost
 * transaction throws [StoreTransactionFailedException] and commits nothing.
 */
class InMemoryEngineStore : EngineStore {
    private class Tables(
        val instances: LinkedHashMap<String, InstanceRow> = LinkedHashMap(),
        val steps: LinkedHashMap<String, StepRow> = LinkedHashMap(),
        val trace: ArrayList<TraceRow> = ArrayList(),
        val history: LinkedHashMap<String, HistoryRow> = LinkedHashMap(),
        val stepRuns: LinkedHashMap<String, StepRunRow> = LinkedHashMap(),
        val signatures: ArrayList<SignatureRow> = ArrayList(),
        val controlEvents: ArrayList<ControlEventRow> = ArrayList(),
        var env: EnvResourceRegistry = EnvResourceRegistry(),
        var counters: RuntimeCounters = RuntimeCounters(),
        var nextTraceId: Long = 1,
        var nextStepSeq: Long = 1,
        var nextControlId: Long = 1,
    ) {
        fun copy() = Tables(
            LinkedHashMap(instances), LinkedHashMap(steps), ArrayList(trace), LinkedHashMap(history),
            LinkedHashMap(stepRuns), ArrayList(signatures), ArrayList(controlEvents), env, counters, nextTraceId, nextStepSeq, nextControlId,
        )
    }

    private val lock = ReentrantLock()
    /** Published at commit and never mutated afterwards (each transaction works on a copy), so [read] needs no lock. */
    @Volatile private var committed = Tables()
    private var working: Tables? = null
    /** The first store failure of the running transaction (guarded by [lock]). */
    private var poison: Throwable? = null

    /**
     * Lock-free read of the last committed snapshot. On a thread that is inside [transaction], it
     * reads that transaction's own working state instead (never another thread's uncommitted writes).
     */
    override fun <T> read(block: StoreTx.() -> T): T {
        val w = if (lock.isHeldByCurrentThread) working else null
        return ReadOnlyStoreTx(Tx(w ?: committed, live = w != null)).block()
    }

    override fun <T> transaction(block: StoreTx.() -> T): T {
        lock.lock()
        try {
            working?.let { return Tx(it, live = true).block() }
            val snap = committed.copy()
            working = snap
            poison = null
            try {
                val r = try {
                    Tx(snap, live = true).block()
                } catch (e: Throwable) {
                    poison?.let { throw failed(it, e) }
                    throw e
                }
                poison?.let { throw failed(it, null) }
                committed = snap
                return r
            } finally {
                working = null
                poison = null
            }
        } finally {
            lock.unlock()
        }
    }

    private fun failed(cause: Throwable, thrown: Throwable?) = StoreTransactionFailedException(cause).also {
        if (thrown != null && thrown !== cause && thrown.cause !== cause) it.addSuppressed(thrown)
    }

    /** [live]: the running transaction's working tables (subject to poisoning), not the committed snapshot. */
    private inner class Tx(val t: Tables, private val live: Boolean) : StoreTx {
        /** Refuse every call once the transaction is poisoned. */
        private fun <T> g(op: () -> T): T {
            if (live) poison?.let { throw StoreTransactionPoisonedException(it) }
            return op()
        }

        /** A store failure: poison the transaction and throw. */
        private fun fail(message: String): Nothing {
            val e = IllegalArgumentException(message)
            poison = e
            throw e
        }

        override fun insertInstance(row: InstanceRow): String = g {
            if (row.id in t.instances) fail("duplicate instance id ${row.id}")
            if (t.instances.values.any { it.runtimeLabel == row.runtimeLabel }) fail("duplicate runtime label ${row.runtimeLabel}")
            val byStep = row.createdByStepInstanceId
            if (byStep != null && t.instances.values.any { it.createdByStepInstanceId == byStep && it.createdByStepStartedAt == row.createdByStepStartedAt }) {
                throw DuplicateChildCreationException(byStep, row.createdByStepStartedAt)
            }
            t.instances[row.id] = JsonbRows.instance(row)
            row.id
        }

        override fun instance(id: String) = g { t.instances[id] }

        override fun updateInstance(row: InstanceRow) = g {
            check(row.id in t.instances) { "no instance ${row.id}" }
            t.instances[row.id] = JsonbRows.instance(row)
        }

        override fun instancesByStatus(statuses: Set<String>) = g {
            t.instances.values.filter { it.status in statuses }.sortedBy { it.updatedAt }
        }

        override fun finishedInstances(statuses: Set<String>, endedBefore: Long, limit: Int) = g {
            t.instances.values.filter { it.status in statuses && it.endedAt != null && it.endedAt < endedBefore }
                .sortedBy { it.endedAt }.take(limit)
        }

        override fun deleteInstance(id: String) = g {
            t.instances.remove(id)
            t.steps.values.removeIf { it.instanceId == id }
            t.trace.removeIf { it.instanceId == id }
            Unit
        }

        override fun steps(instanceId: String) = g { t.steps.values.filter { it.instanceId == instanceId } }

        override fun upsertStep(row: StepRow) = g {
            val dup = t.steps.values.firstOrNull { it.instanceId == row.instanceId && it.stepOid == row.stepOid && it.id != row.id }
            if (dup != null) t.steps.remove(dup.id)
            val seq = t.steps[row.id]?.seq ?: t.nextStepSeq++
            t.steps[row.id] = JsonbRows.step(row).copy(seq = seq)
        }

        override fun deleteStep(id: String) = g { t.steps.remove(id); Unit }

        override fun appendTrace(row: TraceRow): Long = g {
            val id = t.nextTraceId++
            t.trace.add(row.copy(id = id))
            id
        }

        override fun trace(instanceId: String) = g {
            t.trace.filter { it.instanceId == instanceId }.sortedWith(compareBy({ it.orderIndex }, { it.id }))
        }

        override fun insertHistory(row: HistoryRow) = g {
            if (row.instanceId !in t.history) t.history[row.instanceId] = JsonbRows.history(row)
        }

        override fun history(instanceId: String) = g { t.history[instanceId] }

        override fun historySummaries(finalStates: Set<String>?, masterOids: Set<String>?, limit: Int) = g {
            t.history.values.asSequence()
                .filter { (finalStates == null || it.finalState in finalStates) && (masterOids == null || it.masterOid in masterOids) }
                .sortedWith(compareByDescending<HistoryRow> { it.finishedAt }.thenBy { it.id })
                .take(limit.coerceAtLeast(0)).map(HistorySummary::of).toList()
        }

        override fun historyById(id: String) = g { t.history.values.firstOrNull { it.id == id } }

        override fun historyByInstance(instanceId: String) = g { t.history[instanceId]?.let(HistorySummary::of) }

        override fun deleteHistory(historyId: String): Boolean = g {
            val instanceId = t.history.values.firstOrNull { it.id == historyId }?.instanceId ?: return@g false
            t.history.remove(instanceId)
            t.stepRuns.values.removeIf { it.instanceId == instanceId }
            t.signatures.removeIf { it.instanceId == instanceId }
            t.controlEvents.removeIf { it.instanceId == instanceId }
            true
        }

        override fun upsertStepRun(row: StepRunRow) = g {
            t.stepRuns[row.id] = JsonbRows.stepRun(row)
        }

        override fun stepRuns(instanceId: String) = g { t.stepRuns.values.filter { it.instanceId == instanceId } }
        override fun insertSignature(row: SignatureRow) = g { t.signatures.add(row); Unit }
        override fun signatures(instanceId: String) = g { t.signatures.filter { it.instanceId == instanceId } }
        override fun supersedeSignatures(instanceId: String, stepOid: String, atMs: Long): Int = g {
            var n = 0
            for (i in t.signatures.indices) {
                val r = t.signatures[i]
                if (r.instanceId != instanceId || r.stepOid != stepOid || r.outcome != "signed" || r.supersededAt != null) continue
                t.signatures[i] = r.copy(supersededAt = atMs)
                n++
            }
            n
        }

        override fun appendControlEvent(row: ControlEventRow) = g {
            t.controlEvents.add(row.copy(id = t.nextControlId++))
            Unit
        }

        override fun controlEvents(instanceId: String) = g { t.controlEvents.filter { it.instanceId == instanceId } }

        override fun envResources() = g { t.env }
        override fun saveEnvResources(reg: EnvResourceRegistry) = g { t.env = reg }

        override fun runtimeCounters() = g { t.counters }
        override fun saveRuntimeCounters(c: RuntimeCounters) = g { t.counters = c }
        override fun runtimeLabelExists(label: String) = g {
            t.instances.values.any { it.runtimeLabel == label } || t.history.values.any { it.runtimeLabel == label }
        }

        override fun dueWakeups(nowMs: Long) = g {
            t.steps.values.filter { it.wakeAt != null && it.wakeAt <= nowMs }
                .sortedBy { it.wakeAt }.map { it.instanceId to it.id }
        }
    }
}
