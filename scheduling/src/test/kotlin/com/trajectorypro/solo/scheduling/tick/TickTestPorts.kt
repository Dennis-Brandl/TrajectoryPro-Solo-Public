package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.EngineAdapter
import com.trajectorypro.solo.scheduling.ports.CreatedRun
import com.trajectorypro.solo.scheduling.ports.ScheduleEngine
import com.trajectorypro.solo.scheduling.ports.ScheduleRunEnding
import com.trajectorypro.solo.scheduling.store.DuplicateKeyException
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleStore
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Fault-injecting and ending-injecting test ports shared by the tick tests: what the reference
// suites do with plpgsql triggers, hand-inserted runtime_history rows and `delete from workflow_instance`.

/** Throws from a write while its predicate matches: the reference's `fail_*` triggers. */
internal class FaultyStore(private val inner: ScheduleStore) : ScheduleStore {
    var failEvent: ((ScheduleEventRow) -> Boolean)? = null
    var failItemRunUpdate: ((ItemRunRow) -> Boolean)? = null
    var failRuntimeUpdate: ((RuntimeScheduleRow) -> Boolean)? = null
    /** Throws [DuplicateKeyException] `schedule_occurrence_slot_uq`: another writer recorded the slot first (the reference's `race` trigger). */
    var raceOccurrence: ((OccurrenceRow) -> Boolean)? = null

    override fun <T> transaction(block: ScheduleTx.() -> T): T = inner.transaction { Faulty(this).block() }
    override fun <T> read(block: ScheduleTx.() -> T): T = inner.read(block)

    private inner class Faulty(private val tx: ScheduleTx) : ScheduleTx by tx {
        override fun insertEvent(row: ScheduleEventRow) {
            if (failEvent?.invoke(row) == true) throw IllegalStateException("audit is down")
            tx.insertEvent(row)
        }

        override fun updateItemRun(row: ItemRunRow) {
            if (failItemRunUpdate?.invoke(row) == true) throw IllegalStateException("cannot record this")
            tx.updateItemRun(row)
        }

        override fun insertOccurrence(row: OccurrenceRow) {
            if (raceOccurrence?.invoke(row) == true) throw DuplicateKeyException(SLOT_ALREADY_RECORDED)
            tx.insertOccurrence(row)
        }

        override fun updateRuntime(row: RuntimeScheduleRow) {
            if (failRuntimeUpdate?.invoke(row) == true) throw IllegalStateException("cannot finish this")
            tx.updateRuntime(row)
        }
    }
}

/**
 * Throws [failWith] from createRun before the run exists (the reference's `fail_run` trigger), or
 * [failAfterCreate] once the run is created (a crash after createRun, CrashSafetyTest).
 */
internal class FlakyEngine(private val inner: ScheduleEngine) : ScheduleEngine by inner {
    var failWith: String? = null
    /** With [failWith]: only a run whose schedule label matches fails (null = every run). */
    var failLabel: ((String) -> Boolean)? = null
    var failAfterCreate: String? = null
    var created = 0
        private set

    override fun createRun(spec: JsonObject, params: Map<String, String>, itemRunId: String, scheduleLabel: String): CreatedRun {
        failWith?.let { if (failLabel?.invoke(scheduleLabel) != false) throw IllegalStateException(it) }
        val run = inner.createRun(spec, params, itemRunId, scheduleLabel)
        created++
        failAfterCreate?.let { throw IllegalStateException(it) }
        return run
    }
}

/**
 * A real [EngineAdapter] whose endings a test sets by hand: [end] is the reference's `endRun` (a
 * runtime_history row written as settleTerminal would), [forget] its `delete from workflow_instance`,
 * [dropHistory] its `delete from runtime_history`.
 */
internal class EndingEngine(val adapter: EngineAdapter) : ScheduleEngine by adapter {
    private val endings = HashMap<String, ScheduleRunEnding>()
    private val gone = HashSet<String>()
    private val noHistory = HashSet<String>()

    /** Ends [instanceId] as [finalState]; its starting params, label and start time come from the engine's row when there is one. */
    fun end(instanceId: String, finalState: String, outputs: Map<String, String> = emptyMap(), finishedAt: Long): ScheduleRunEnding {
        val row = adapter.engine.instance(instanceId)
        val params = row?.startingParams?.mapValues { (it.value as JsonPrimitive).content } ?: emptyMap()
        val ending = ScheduleRunEnding(finalState, params, outputs, finishedAt, row?.runtimeLabel ?: "R-?", row?.startedAt)
        endings[instanceId] = ending
        noHistory -= instanceId
        return ending
    }

    fun forget(instanceId: String) { gone += instanceId }

    fun dropHistory(instanceId: String) { noHistory += instanceId }

    override fun ending(instanceId: String): ScheduleRunEnding? =
        if (instanceId in noHistory) null else endings[instanceId] ?: adapter.ending(instanceId)

    override fun exists(instanceId: String): Boolean = instanceId !in gone && adapter.exists(instanceId)
}
