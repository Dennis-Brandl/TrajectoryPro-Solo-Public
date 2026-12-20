// The read models the Schedules screens use: the Runtime list and detail, its occurrences and event
// log (reference runtime-dao.ts, read halves), the event log's wording (Commander's event-text.ts),
// and the schedule history summaries (history.ts reads). Pure reads: call them inside
// ScheduleStore.read.

package com.trajectorypro.solo.scheduling.views

import com.trajectorypro.solo.scheduling.enable.compareVersions
import com.trajectorypro.solo.scheduling.enable.currentPick
import com.trajectorypro.solo.scheduling.jsString
import com.trajectorypro.solo.scheduling.num
import com.trajectorypro.solo.scheduling.ports.ScheduleCatalog
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.store.ScheduleActorKind
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryRow
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import com.trajectorypro.solo.scheduling.str
import com.trajectorypro.solo.scheduling.tick.recurrenceOf
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** Failed and lost item runs not yet dismissed, and an undecided missed window. */
data class NeedsAttention(val failed: Int, val lost: Int, val missedWindow: Boolean) {
    val any get() = failed + lost > 0 || missedWindow
}

data class RuntimeScheduleView(
    val id: String,
    val label: String,
    val name: String,
    val status: String,
    val nextFireAt: Long?,
    /** The zone its slots are computed in (S2). */
    val zone: String,
    val needsAttention: NeedsAttention,
    /** Its runs still going (`started`). */
    val runsGoing: Int,
    val masterId: String?,
    /** The Master has been saved with a change since Enable (T9-4). */
    val masterChanged: Boolean,
    /** Ended, still listed, and nothing of it still going or waiting: Remove is allowed. */
    val removable: Boolean,
)

data class RuntimeItemView(
    val id: String,
    val parentItemId: String?,
    /** 0 on the start list, 1 for its chained items, and so on. */
    val depth: Int,
    val name: String,
    val version: String,
    val state: String,
    val triggerOn: List<String>?,
    val disabled: Boolean,
    /** Enable would now pick a higher version of this lineage (S1 order). */
    val newerVersion: Boolean,
)

data class OccurrenceRunView(
    val id: String,
    /** The item's frozen workflow name. */
    val itemName: String,
    val depth: Int,
    val status: String,
    val finalState: String?,
    val runtimeLabel: String?,
    /** The engine run to open, when one was created. */
    val instanceId: String?,
    val detail: String?,
    /** Failed or lost, and not dismissed. */
    val needsAttention: Boolean,
)

data class OccurrenceView(val id: String, val number: Int, val scheduledAt: Long, val firedAt: Long, val origin: String, val runs: List<OccurrenceRunView>)

data class RuntimeScheduleDetail(
    val view: RuntimeScheduleView,
    val recurrence: Recurrence,
    /** Depth first, each list in position order. */
    val items: List<RuntimeItemView>,
    /** Newest first, at most [DETAIL_OCCURRENCES]. */
    val occurrences: List<OccurrenceView>,
    /** Newest first, at most [DETAIL_EVENTS]. */
    val events: List<ScheduleEventRow>,
)

data class ScheduleHistorySummary(
    val id: String,
    val label: String,
    val scheduleName: String,
    val occurrenceNumber: Int,
    val scheduledAt: Long,
    val finishedAt: Long,
    /** `ran`, `completed`, `problems`, `notStarted` (history.ts `countsOf`). */
    val counts: Map<String, Int>,
    /** The pass's start (the row's `firedAt`, T9-1): History's duration. */
    val startedAt: Long? = null,
)

const val DETAIL_OCCURRENCES = 50
/** T9-5: the detail's event log is the newest 50, as its occurrences are. */
const val DETAIL_EVENTS = 50

private val ATTENTION = setOf(ItemRunStatus.FAILED_TO_START, ItemRunStatus.LOST)
private val OPEN = setOf(ItemRunStatus.STARTED, ItemRunStatus.HELD, ItemRunStatus.START_REQUESTED)
private val ENDED = setOf(RuntimeScheduleStatus.CANCELLED, RuntimeScheduleStatus.FINISHED)

// ------------------------------------------------------------------------------------ runtime views

private fun ScheduleTx.attentionOf(row: RuntimeScheduleRow): NeedsAttention {
    val flagged = itemRunsOfRuntime(row.id, ATTENTION).filter { it.acknowledgedAt == null }
    return NeedsAttention(
        failed = flagged.count { it.status == ItemRunStatus.FAILED_TO_START },
        lost = flagged.count { it.status == ItemRunStatus.LOST },
        missedWindow = row.missedFrom != null,
    )
}

private fun ScheduleTx.toView(row: RuntimeScheduleRow): RuntimeScheduleView {
    val open = itemRunsOfRuntime(row.id, OPEN)
    val master = row.masterScheduleId?.let(::master)
    return RuntimeScheduleView(
        id = row.id, label = row.label, name = row.name, status = row.status, nextFireAt = row.nextFireAt, zone = row.timeZone,
        needsAttention = attentionOf(row),
        runsGoing = open.count { it.status == ItemRunStatus.STARTED },
        masterId = row.masterScheduleId,
        masterChanged = master != null && master.revision > row.masterRevision,
        removable = row.status in ENDED && row.removedAt == null && open.isEmpty(),
    )
}

/** Every Runtime Schedule not removed, newest (`RS-n`) first. */
fun ScheduleTx.listRuntimeSchedules(): List<RuntimeScheduleView> = runtimes().filter { it.removedAt == null }.map { toView(it) }

/** How many listed (not removed) Runtime Schedules need attention: the Schedules badge. */
fun ScheduleTx.needsAttentionCount(): Int = runtimes().filter { it.removedAt == null }.count { attentionOf(it).any }

/** The item tree depth first, each list in position order, with each item's depth. */
private fun treeOf(items: List<RuntimeItemRow>): List<Pair<RuntimeItemRow, Int>> {
    val byParent = items.groupBy { it.parentItemId } // runtimeItems' order: position, then id
    val out = ArrayList<Pair<RuntimeItemRow, Int>>(items.size)
    fun visit(parent: String?, depth: Int) {
        for (i in byParent[parent].orEmpty()) {
            out += i to depth
            visit(i.id, depth + 1)
        }
    }
    visit(null, 0)
    return out
}

/**
 * One Runtime Schedule with its item tree, its newest occurrences and events. With a [catalog], an
 * item shows `newerVersion` when Enable would now pick a higher version of its lineage (the S1
 * order, unpinned, as the reference resolves by name); with none, never.
 */
fun ScheduleTx.getRuntimeSchedule(id: String, catalog: ScheduleCatalog?): RuntimeScheduleDetail? {
    val row = runtime(id) ?: return null
    val tree = treeOf(runtimeItems(id))
    val newer = HashMap<String, Boolean>()
    if (catalog != null) {
        for ((oid, list) in tree.map { it.first }.groupBy { it.masterOid }) {
            val pick = currentPick(catalog, oid, list.first().masterName)
            for (i in list) newer[i.id] = pick != null && compareVersions(pick.version, i.masterVersion) > 0
        }
    }
    val items = tree.map { (i, depth) ->
        RuntimeItemView(
            id = i.id, parentItemId = i.parentItemId, depth = depth, name = i.masterName, version = i.masterVersion,
            state = i.masterState, triggerOn = i.triggerOn, disabled = i.disabled, newerVersion = newer[i.id] ?: false,
        )
    }

    val itemsById = tree.associate { (i, depth) -> i.id to Pair(i, depth) }
    val order = tree.withIndex().associate { (n, p) -> p.first.id to n }
    val occurrences = occurrences(id, DETAIL_OCCURRENCES).map { o ->
            val runs = itemRunsOfOccurrence(o.id).sortedWith(compareBy({ it.createdAt }, { order[it.itemId] ?: Int.MAX_VALUE })).map { r ->
                val item = itemsById[r.itemId]
                OccurrenceRunView(
                    id = r.id, itemName = item?.first?.masterName ?: "", depth = item?.second ?: 0, status = r.status,
                    finalState = r.finalState, runtimeLabel = r.runtimeLabel, instanceId = r.workflowInstanceId, detail = r.detail,
                    needsAttention = r.status in ATTENTION && r.acknowledgedAt == null,
                )
            }
            // T9-5: every Solo occurrence is recorded as it fires; an unfired one reads as its slot.
            OccurrenceView(o.id, o.number, o.scheduledAt, o.firedAt ?: o.scheduledAt, o.origin, runs)
        }
    return RuntimeScheduleDetail(toView(row), recurrenceOf(row), items, occurrences, events(id, DETAIL_EVENTS))
}

// -------------------------------------------------------------------------------- schedule history

private fun JsonObject.text(key: String): String? = str(this[key])

/** history.ts `countsOf`: workflows that ran, how many completed, how many failed, were lost or ended otherwise, and not started. */
fun countsOf(workflows: List<JsonElement>): Map<String, Int> {
    val rows = workflows.filterIsInstance<JsonObject>()
    val ran = rows.filter { it.text("status") == ItemRunStatus.FINISHED }
    val completed = ran.count { it.text("finalState") == "completed" }
    val failed = rows.count { it.text("status") == ItemRunStatus.FAILED_TO_START || it.text("status") == ItemRunStatus.LOST }
    return linkedMapOf(
        "ran" to ran.size, "completed" to completed, "problems" to ran.size - completed + failed,
        "notStarted" to rows.size - ran.size - failed,
    )
}

fun summaryOf(row: ScheduleHistoryRow) = ScheduleHistorySummary(
    id = row.id, label = row.label, scheduleName = row.scheduleName, occurrenceNumber = row.occurrenceNumber,
    scheduledAt = row.scheduledAt, finishedAt = row.finishedAt, counts = countsOf(row.workflows),
    startedAt = row.firedAt,
)

/** The newest [limit] recorded passes, newest finished first. */
fun ScheduleTx.scheduleHistorySummaries(limit: Int): List<ScheduleHistorySummary> = scheduleHistory(limit).map(::summaryOf)

fun ScheduleTx.scheduleHistoryDetail(id: String): ScheduleHistoryRow? = scheduleHistory(id)

/** Delete the passes [ids] from History; ids with no pass are ignored. Returns how many were deleted. */
fun ScheduleTx.deleteScheduleHistories(ids: Collection<String>): Int = ids.count { deleteScheduleHistory(it) }

// -------------------------------------------------------------------------------------- event text

private val IN_ZONE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE MMM d, HH:mm", Locale.US)

/** schedule-format.ts `formatInZone`: "Mon Nov 9, 09:00" in [zone]. Text that is not an instant is shown as it is. */
private fun formatInZone(iso: String, zone: ZoneId): String =
    try { IN_ZONE.format(Instant.parse(iso).atZone(zone)) } catch (_: Exception) { iso }

/** A JS number as JS prints it: whole numbers without a fraction. */
private fun jsNumber(n: Double): String =
    if (n == Math.rint(n) && Math.abs(n) < 1e15) n.toLong().toString() else n.toString()

/**
 * A log row in plain words, e.g. "Paused by jsmith" or "Resumed by jsmith: started 2 of 97 missed,
 * skipped 95" (Commander's event-text.ts, verbatim). [zone] is the zone times are shown in.
 * Not ported (T9-6): `run_once` (S10) and the `api_client` actor (no REST). Solo adds
 * `time_zone_changed` (S2).
 */
fun eventText(e: ScheduleEventRow, zone: ZoneId): String {
    val d: Map<String, JsonElement> = e.detail ?: emptyMap()
    fun n(k: String): Double = num(d[k]) ?: 0.0
    fun ns(k: String) = jsNumber(n(k))
    fun plural(k: String, one: String, many: String) = "${ns(k)} ${if (n(k) == 1.0) one else many}"
    val by = if (e.actorKind == ScheduleActorKind.SYSTEM) "" else " by ${e.actorName ?: "a user"}"
    fun nameOr(fallback: String) = d["name"]?.takeUnless { it is JsonNull }?.let(::jsString) ?: fallback
    return when (e.action) {
        "enabled" -> "Enabled$by"
        "paused" -> "Paused$by"
        "resumed" -> {
            val parts = ArrayList<String>()
            if (n("missedCount") > 0) parts += "started ${ns("startedSlots")} of ${ns("missedCount")} missed, skipped ${ns("skippedSlots")}"
            if (n("startedChains") + n("skippedChains") > 0) parts += "${plural("startedChains", "chain", "chains")} started, ${ns("skippedChains")} skipped"
            "Resumed$by${if (parts.isNotEmpty()) ": ${parts.joinToString("; ")}" else ""}"
        }
        "removed" -> "Removed from the list$by"
        "cancelled" -> "Cancelled$by${str(d["reason"])?.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ""}"
        "item_disabled" -> "Disabled ${nameOr("an item")}$by"
        "item_enabled" -> "Re-enabled ${nameOr("an item")}$by"
        "items_acknowledged" -> "Dismissed ${plural("count", "item", "items")}$by"
        "slot_fired" -> {
            val failed = n("failed")
            val whenText = str(d["scheduledAt"])?.let { " (scheduled ${formatInZone(it, zone)})" } ?: ""
            "Occurrence ${ns("number")} started$whenText: ${ns("started")} started${if (failed != 0.0) ", ${ns("failed")} failed" else ""}"
        }
        "slots_missed" -> {
            val from = str(d["from"])
            val to = str(d["to"])
            val w = if (from != null && to != null) " between ${formatInZone(from, zone)} and ${formatInZone(to, zone)}" else ""
            "Scheduled starts were missed$w"
        }
        "catchup_finished" -> "Catch-up finished"
        "finished" -> "Finished"
        "slot_already_recorded" -> "A start was already recorded, so it was not repeated"
        "next_fire_realigned" -> "Next start moved to match the schedule"
        // Solo (S2, R10, T9-6): the phone's zone moved, with the starts skipped by flying east.
        "time_zone_changed" -> {
            val skipped = if (n("skipped") > 0) ": ${plural("skipped", "start", "starts")} skipped" else ""
            "Time zone changed from ${str(d["from"]) ?: "?"} to ${str(d["to"]) ?: "?"}$skipped$by"
        }
        else -> {
            val t = e.action.replace('_', ' ')
            t.replaceFirstChar { it.uppercaseChar() } + by
        }
    }
}
