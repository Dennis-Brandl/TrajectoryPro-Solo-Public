// When a scheduled run ends, its chained workflows start (reference chain.ts; spec 2026-11-08 §6.3),
// and a Runtime Schedule with nothing left to do finishes (§6.5). The engine's history row is the
// proof of an ending (ScheduleEngine.ending): it is written with the run's final state, so a crash
// just leaves the item run `started` until a later tick sees it. Each ending is one
// ScheduleStore.transaction (S4), and the `started` to `finished` change in it is what keeps its
// chain from firing twice. Single writer: no row locks, no `skip locked`.

package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.definition.ResolveContext
import com.trajectorypro.solo.scheduling.definition.TriggerValues
import com.trajectorypro.solo.scheduling.ports.ScheduleEngine
import com.trajectorypro.solo.scheduling.ports.ScheduleRunEnding
import com.trajectorypro.solo.scheduling.recurrence.Slot
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val MAX_ENDINGS_PER_CALL = 50
const val LOST_DETAIL = "The run disappeared and left no history"
/** A held row can still start, so it keeps its Runtime Schedule open as a running one does. */
private val STARTABLE_STATUSES = setOf(ItemRunStatus.HELD, ItemRunStatus.START_REQUESTED)
private val HOLDS_OPEN_STATUSES = setOf(ItemRunStatus.STARTED) + STARTABLE_STATUSES
private val STARTED = setOf(ItemRunStatus.STARTED)

/** What a chained item's values and label come from. */
data class ChainContext(val values: ResolveContext, val label: String)

/** `trigger_values` as stored on the parent's item run: `{inputs: {...}, outputs: {...}}`. */
fun TriggerValues.toJson(): JsonObject = JsonObject(mapOf(
    "inputs" to JsonObject(inputs.mapValues { JsonPrimitive(it.value) }),
    "outputs" to JsonObject(outputs.mapValues { JsonPrimitive(it.value) }),
))

/** The stored `trigger_values`; null (or a part missing) reads as empty. */
fun triggerValuesOf(json: JsonObject?): TriggerValues {
    fun part(key: String): Map<String, String> =
        (json?.get(key) as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.let { k to it.content } }?.toMap()
            ?: emptyMap()
    return TriggerValues(part("inputs"), part("outputs"))
}

/**
 * What a chained item's values and label come from. It reads the parent's stored trigger_values,
 * not history, so a held chain does not depend on the history row staying.
 */
fun chainContext(parentRun: ItemRunRow, runtime: RuntimeScheduleRow, occurrence: OccurrenceRow): ChainContext =
    ChainContext(
        ResolveContext(Slot(Instant.ofEpochMilli(occurrence.scheduledAt), occurrence.number), zoneOf(runtime), triggerValuesOf(parentRun.triggerValues)),
        scheduleLabel(runtime.label, occurrence.number),
    )

/**
 * Starts one chained item, recording `started` or `failed_to_start` on its run row: the held row if
 * it has one (catch-up), otherwise a new one. A row that has already moved on is left as it is and
 * its status returned, so no run starts for it.
 */
fun ScheduleTx.startChainItem(engine: ScheduleEngine, parentRun: ItemRunRow, item: RuntimeItemRow, ctx: ChainContext, now: Long): String {
    val existing = itemRunsOfOccurrence(parentRun.occurrenceId).firstOrNull { it.itemId == item.id }
    if (existing != null && existing.status !in STARTABLE_STATUSES) return existing.status
    return startScheduleItem(engine, ItemStart(
        occurrenceId = parentRun.occurrenceId, item = item, label = ctx.label, values = ctx.values, now = now,
        parentRun = ParentRun(parentRun.id, parentRun.runtimeLabel), existingRunId = existing?.id,
    ))
}

/** §6.3's table, up to "value source empty": the status a child gets without starting, or null to start it. */
private fun statusWithoutStart(item: RuntimeItemRow, ending: String, runtimeStatus: String): String? {
    if (item.triggerOn?.contains(ending) != true) return ItemRunStatus.NOT_TRIGGERED
    if (item.disabled) return ItemRunStatus.SKIPPED_DISABLED
    if (runtimeStatus == RuntimeScheduleStatus.ACTIVE) return null
    // A finished Runtime has no `started` rows (§6.5), so cannot get here; it must not start anything.
    return if (runtimeStatus == RuntimeScheduleStatus.PAUSED) ItemRunStatus.HELD else ItemRunStatus.CANCELLED
}

private fun ScheduleTx.processEnding(engine: ScheduleEngine, run: ItemRunRow, ended: ScheduleRunEnding, now: Long) {
    val parent = run.copy(
        status = ItemRunStatus.FINISHED, finalState = ended.finalState, finishedAt = ended.finishedAt,
        triggerValues = TriggerValues(ended.startingParams, ended.outputs).toJson(),
    )
    updateItemRun(parent)

    val occurrence = occurrence(run.occurrenceId) ?: error("no schedule occurrence ${run.occurrenceId}")
    val runtime = runtime(occurrence.runtimeId) ?: error("no runtime schedule ${occurrence.runtimeId}")
    // By position, then id (runtimeItems' order).
    val children = runtimeItems(runtime.id).filter { it.parentItemId == run.itemId }
    val decided = children.map { it to statusWithoutStart(it, ended.finalState, runtime.status) }

    val ctx = chainContext(parent, runtime, occurrence)
    for ((item, status) in decided) {
        if (status != null) {
            insertItemRun(ItemRunRow(
                id = UUID.randomUUID().toString(), occurrenceId = run.occurrenceId, itemId = item.id, parentRunId = run.id,
                workflowInstanceId = null, runtimeLabel = null, status = status, finalState = null, triggerValues = null,
                detail = null, acknowledgedAt = null, createdAt = now, finishedAt = null, lostSeenAt = null,
            ))
        } else {
            startChainItem(engine, parent, item, ctx, now)
        }
    }
}

/**
 * Processes runs that have ended, oldest ending first, at most 50 per call and one per
 * transaction. An ending that throws rolls back whole and stays `started` for a later tick, is
 * logged, and does not use up the 50; 100 attempts is the limit for one call either way. Returns
 * the endings processed.
 */
fun TickContext.processEndedRuns(now: Long): Int {
    // Single writer (S4): one read of the `started` rows and their endings replaces the reference's
    // per-attempt join on runtime_history with its `tried` exclusion. An error here is not one run's.
    val started = store.read { itemRunsWithStatus(STARTED, Int.MAX_VALUE) }
    val ended = started.mapNotNull { r -> r.workflowInstanceId?.let(engine::ending)?.let { r to it } }
        .sortedWith(compareBy<Pair<ItemRunRow, ScheduleRunEnding>>({ it.second.finishedAt }, { it.first.id }))

    var processed = 0
    var attempts = 0
    for ((run, ending) in ended) {
        if (processed >= MAX_ENDINGS_PER_CALL || attempts >= MAX_ATTEMPTS_PER_CALL) break
        attempts++
        try {
            val done = store.transaction {
                val row = itemRun(run.id)?.takeIf { it.status == ItemRunStatus.STARTED } ?: return@transaction false
                processEnding(engine, row, ending, now)
                true
            }
            if (done) processed++
        } catch (err: Exception) {
            val runtimeId = try { store.read { occurrence(run.occurrenceId)?.runtimeId } } catch (_: Exception) { null }
            log.logOnce(runtimeId ?: run.occurrenceId, reasonOf(err))
        }
    }
    return processed
}

/**
 * §6.3 lost runs: a `started` row whose instance and history are both gone. Its chain never fires.
 * Solo's "second look" is [ItemRunRow.lostSeenAt]: the first scan that finds the run gone records
 * when, the next one marks it `lost` (the reference asks for the row to be over a minute old). A run
 * found again clears the mark. Returns how many were marked `lost`.
 */
fun TickContext.markLostRuns(now: Long): Int {
    val started = store.read { itemRunsWithStatus(STARTED, Int.MAX_VALUE) }
    val gone = started.filter { r -> r.workflowInstanceId.let { it == null || (!engine.exists(it) && engine.ending(it) == null) } }.map { it.id }.toSet()
    return store.transaction {
        var lost = 0
        for (seen in started) {
            val row = itemRun(seen.id)?.takeIf { it.status == ItemRunStatus.STARTED } ?: continue
            when {
                row.id !in gone -> if (row.lostSeenAt != null) updateItemRun(row.copy(lostSeenAt = null))
                row.lostSeenAt == null -> updateItemRun(row.copy(lostSeenAt = now))
                else -> {
                    updateItemRun(row.copy(status = ItemRunStatus.LOST, detail = LOST_DETAIL, finishedAt = now))
                    lost++
                }
            }
        }
        lost
    }
}

/** §6.5: paused and cancelled Runtimes do not finish here; the status table has no such change. */
private fun nothingMoreToFire(r: RuntimeScheduleRow) =
    r.status == RuntimeScheduleStatus.ACTIVE && r.nextFireAt == null && r.missedFrom == null && r.catchupMode == null

private fun ScheduleTx.holdsOpen(runtimeId: String) = itemRunsOfRuntime(runtimeId, HOLDS_OPEN_STATUSES).isNotEmpty()

/** §6.5: each Runtime with nothing left to do becomes `finished`, its frozen specs dropped. Returns how many. */
fun TickContext.finishCompletedSchedules(now: Long): Int {
    val candidates = store.read { runtimes().filter { nothingMoreToFire(it) && !holdsOpen(it.id) }.map { it.id } }
    var finished = 0
    for (id in candidates) {
        try {
            val done = store.transaction {
                // Asked again inside the unit, as the reference does once its lock is held.
                val row = runtime(id)?.takeIf(::nothingMoreToFire) ?: return@transaction false
                if (holdsOpen(id)) return@transaction false
                updateRuntime(row.copy(status = RuntimeScheduleStatus.FINISHED, endedAt = now))
                for (item in runtimeItems(id)) updateRuntimeItem(item.copy(specJson = null))
                appendSystemEvent(id, "finished", now)
                true
            }
            if (done) finished++
        } catch (err: Exception) {
            log.logOnce(id, reasonOf(err))
        }
    }
    return finished
}
