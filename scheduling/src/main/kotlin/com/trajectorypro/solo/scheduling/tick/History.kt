// Schedule history (reference history.ts; design 2026-11-08 §12c): one record per completed pass of
// a Runtime Schedule, listed in History beside the workflow runs. A pass is complete when none of
// its runs is still going or waiting to start. A parent's ending and its chained starts commit
// together (Chain.kt), so once nothing is open, nothing more can join the pass. Single writer (S4):
// no `skip locked`; the `historyRecordedAt` check inside the unit keeps a pass written once.

package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.jsString
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryRow
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val OPEN = setOf(ItemRunStatus.STARTED, ItemRunStatus.HELD, ItemRunStatus.START_REQUESTED)
const val MAX_PASSES_PER_CALL = 50

private fun isOpen(runs: List<ItemRunRow>) = runs.any { it.status in OPEN }

/** The reference's `asValues`: an object's values as text (`null` as ""); anything else is null. */
private fun asValues(v: JsonElement?): JsonObject? {
    if (v !is JsonObject) return null
    return JsonObject(v.mapValues { (_, x) -> JsonPrimitive(if (x is JsonNull) "" else jsString(x)) })
}

private fun isoOrNull(ms: Long?): JsonElement = ms?.let { JsonPrimitive(isoMillis(it)) } ?: JsonNull

/** Writes one pass, unless it is still open or already written. True when written. */
private fun TickContext.recordPass(occurrenceId: String, now: Long): Boolean = store.transaction {
    val occ = occurrence(occurrenceId)?.takeIf { it.historyRecordedAt == null } ?: return@transaction false
    val all = itemRunsOfOccurrence(occurrenceId)
    if (isOpen(all)) return@transaction false

    val runtime = runtime(occ.runtimeId)
    if (runtime == null || all.isEmpty()) return@transaction false
    val items = runtimeItems(runtime.id).associateBy { it.id }
    // Runs started together share a timestamp, so the schedule's own order breaks the tie.
    val runs = all.sortedWith(compareBy<ItemRunRow>({ it.createdAt }, { items[it.itemId]?.position ?: Int.MAX_VALUE }, { it.id }))

    var firstStart: Long? = null
    var lastEnd: Long? = null
    val workflows = runs.map { run ->
        val item = items[run.itemId]
        val instanceId = run.workflowInstanceId
        val ran = instanceId != null
        // The engine's ending stands in for the reference's runtime_history row; read only when needed.
        val ending by lazy { instanceId?.let(engine::ending) }
        // `trigger_values.inputs ?? history.startingParams`, as the reference.
        val recorded = run.triggerValues?.get("inputs")?.takeUnless { it is JsonNull }
        // The reference's `h?.startedAt ?? run.createdAt`: a held chain's row was created when it was held.
        val startedAt = if (ran) ending?.startedAt ?: run.createdAt else null
        val finishedAt = run.finishedAt ?: ending?.finishedAt
        if (startedAt != null) firstStart = minOf(firstStart ?: startedAt, startedAt)
        if (finishedAt != null) lastEnd = maxOf(lastEnd ?: finishedAt, finishedAt)
        buildJsonObject {
            put("runId", run.id)
            put("parentRunId", run.parentRunId?.let(::JsonPrimitive) ?: JsonNull)
            put("name", item?.masterName?.let(::JsonPrimitive) ?: JsonNull)
            put("version", item?.masterVersion?.let(::JsonPrimitive) ?: JsonNull)
            put("status", run.status)
            put("finalState", run.finalState?.let(::JsonPrimitive) ?: JsonNull)
            put("runtimeLabel", run.runtimeLabel?.let(::JsonPrimitive) ?: JsonNull)
            put("workflowInstanceId", instanceId?.let(::JsonPrimitive) ?: JsonNull)
            put("startedAt", isoOrNull(startedAt))
            put("finishedAt", isoOrNull(finishedAt))
            val values = if (!ran) null else asValues(recorded ?: ending?.startingParams?.let { p -> JsonObject(p.mapValues { JsonPrimitive(it.value) }) })
            put("startingValues", values ?: JsonNull)
            put("detail", run.detail?.let(::JsonPrimitive) ?: JsonNull)
        }
    }

    insertScheduleHistory(ScheduleHistoryRow(
        id = UUID.randomUUID().toString(), runtimeId = runtime.id, occurrenceId = occurrenceId,
        label = runtime.label, scheduleName = runtime.name, occurrenceNumber = occ.number,
        scheduledAt = occ.scheduledAt,
        // T9-1: the reference's `startedAt`: the first workflow's start, else when the slot fired.
        firedAt = firstStart ?: occ.firedAt,
        finishedAt = lastEnd ?: now,
        origin = occ.origin, workflows = JsonArray(workflows),
    ))
    updateOccurrence(occ.copy(historyRecordedAt = now))
    true
}

/** The tick's last step: writes every pass that has just completed, at most 50 per call. Returns how many. */
fun TickContext.recordFinishedPasses(now: Long): Int {
    val candidates = store.read {
        occurrencesWithoutHistory().filter { o -> itemRunsOfOccurrence(o.id).let { it.isNotEmpty() && !isOpen(it) } }
            .take(MAX_PASSES_PER_CALL)
    }
    var recorded = 0
    for (occ in candidates) {
        try {
            if (recordPass(occ.id, now)) recorded++
        } catch (err: Exception) {
            log.logOnce(occ.id, "pass ${occ.id} not recorded yet: ${reasonOf(err)}")
        }
    }
    return recorded
}
