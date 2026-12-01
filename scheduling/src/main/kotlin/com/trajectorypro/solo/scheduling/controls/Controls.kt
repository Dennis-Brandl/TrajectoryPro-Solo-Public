// The controls on a Runtime Schedule (reference controls.ts; spec 2026-11-08 §7.2, §7.3). They only
// write state: status, catch-up columns, row statuses, and an event. The tick creates the runs
// (tick/Catchup.kt).
//
// Each control is a ScheduleTx extension: the caller runs it in one ScheduleStore.transaction on the
// engine thread (S4), so a refusal rolls back whatever it had written. Single writer: the
// reference's FOR UPDATE on the Runtime row, and the lock order it protects, are not needed.

package com.trajectorypro.solo.scheduling.controls

import com.trajectorypro.solo.scheduling.masters.actorKind
import com.trajectorypro.solo.scheduling.masters.eventActorName
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.recurrence.nextOccurrence
import com.trajectorypro.solo.scheduling.recurrence.previousOccurrence
import com.trajectorypro.solo.scheduling.recurrence.slotsBetween
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import com.trajectorypro.solo.scheduling.tick.isoMillis
import com.trajectorypro.solo.scheduling.tick.recordedSlotTimes
import com.trajectorypro.solo.scheduling.tick.recurrenceOf
import com.trajectorypro.solo.scheduling.tick.zoneOf
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The Resume dialog's answer for the missed starts. Stored and logged as `all` / `latest` / `skip`. */
enum class MissedChoice {
    ALL, LATEST, SKIP;

    val wire: String get() = name.lowercase()
}

/**
 * A Resume decision. [missed] is required when any start was missed. Each held chain is started
 * unless named in [skipHeld]; one named in [startHeld] is started (the reference's `heldChains`,
 * T8-2). Every id named must be a held row of this Runtime, and in only one of the sets.
 * [expectedMissedCount] is the count the person was shown: when it differs from the count now,
 * nothing is changed.
 */
data class ResumeChoice(
    val missed: MissedChoice? = null,
    val startHeld: Set<String> = emptySet(),
    val skipHeld: Set<String> = emptySet(),
    val expectedMissedCount: Int? = null,
)

data class HeldChainView(
    val id: String,
    val itemId: String,
    val name: String,
    val occurrenceNumber: Int,
    val scheduledAt: Long,
    val fromRunLabel: String?,
    val fromFinalState: String?,
    val fromFinishedAt: Long?,
    val disabled: Boolean,
)

data class ResumePreview(
    val missedCount: Int,
    val missedMore: Boolean,
    val missedFirst: Long?,
    val missedLast: Long?,
    val startAllAllowed: Boolean,
    val held: List<HeldChainView>,
    /** When it was paused and by whom (the latest `paused` event's actor), for the dialog's first line. */
    val pausedAt: Long? = null,
    val pausedBy: String? = null,
)

/** What a Resume decided. With [missedMore], more than [skippedSlots] were skipped: the count stops at the limit. */
data class ResumeResult(
    val startedSlots: Int,
    val startedChains: Int,
    val skippedSlots: Int,
    val skippedChains: Int,
    val missedMore: Boolean,
)

/** §7.3: "Start all" goes up to this many. Past it the count stops, so the answer stays cheap. */
const val START_ALL_LIMIT = 500
private const val SLOTS_PER_LOOK = START_ALL_LIMIT + 1
/** A window this long with too few undecided slots to stop at is reported as over the limit. */
private const val MAX_LOOKS = 20
private const val RECORDED_PER_LOOK = 1000

private val LIVE = RuntimeScheduleStatus.LIVE
private val HELD = setOf(ItemRunStatus.HELD)
private val WAITING = setOf(ItemRunStatus.HELD, ItemRunStatus.START_REQUESTED)
private val OPEN = setOf(ItemRunStatus.STARTED, ItemRunStatus.HELD, ItemRunStatus.START_REQUESTED)
private val DISMISSABLE = setOf(ItemRunStatus.FAILED_TO_START, ItemRunStatus.LOST)

private fun notFound(): Nothing = throw ScheduleError("RUNTIME_SCHEDULE_NOT_FOUND", "Runtime Schedule not found")

private fun ScheduleTx.runtimeOrThrow(id: String): RuntimeScheduleRow = runtime(id) ?: notFound()

private fun wrongState(row: RuntimeScheduleRow, control: String) =
    ScheduleError("RUNTIME_SCHEDULE_STATE", "${row.label} is ${row.status}: this schedule changed, so $control does not apply")

private fun earliest(a: Long?, b: Long?): Long? = if (a != null && b != null) minOf(a, b) else a ?: b
private fun latest(a: Long?, b: Long?): Long? = if (a != null && b != null) maxOf(a, b) else a ?: b

private fun ScheduleTx.appendEvent(row: RuntimeScheduleRow, action: String, actor: ScheduleActor, now: Long, detail: JsonObject) =
    insertEvent(ScheduleEventRow(
        id = UUID.randomUUID().toString(), runtimeId = row.id, masterId = null, at = now, action = action,
        actorKind = actorKind(actor), actorName = eventActorName(actor), reason = null, detail = detail,
    ))

private fun jsonIds(ids: List<String>) = JsonArray(ids.map(::JsonPrimitive))
private fun isoOrNull(ms: Long?) = ms?.let { JsonPrimitive(isoMillis(it)) } ?: JsonNull

// ---------------------------------------------------------------------------------- the missed window

private data class MissedWindow(val count: Int, val more: Boolean, val first: Long?, val last: Long?)

private val NOTHING_MISSED = MissedWindow(0, false, null, null)

/** The last slot at or before [now] with no occurrence, walking back from the end of the window. */
private fun ScheduleTx.lastUndecidedSlot(row: RuntimeScheduleRow, from: Long, now: Long): Long? {
    val recurrence = recurrenceOf(row)
    val zone = zoneOf(row)
    var slot = previousOccurrence(recurrence, zone, Instant.ofEpochMilli(now + 1))
    while (slot != null && slot.at.toEpochMilli() >= from) {
        val recorded = occurrenceTimes(row.id, from, slot.at.toEpochMilli(), RECORDED_PER_LOOK)
        val times = recorded.toHashSet()
        val oldest = recorded.lastOrNull() ?: Long.MAX_VALUE
        while (slot != null && slot.at.toEpochMilli() in times) slot = previousOccurrence(recurrence, zone, slot.at)
        if (slot == null || slot.at.toEpochMilli() < from) return null
        // Below what this look fetched, the slot may yet be recorded: look again from there.
        if (recorded.size < RECORDED_PER_LOOK || slot.at.toEpochMilli() >= oldest) return slot.at.toEpochMilli()
    }
    return null
}

/**
 * §6.4, §7.3: the slots from `missedFrom` (or else `nextFireAt`, when paused) up to [now] that have
 * no occurrence, read in the Runtime's stored zone (T8-3). An active Runtime has none unless an
 * outage left a window. It stops at the first undecided slot past the limit, so a long pause costs
 * one look at the recurrence.
 */
private fun ScheduleTx.missedWindow(row: RuntimeScheduleRow, now: Long): MissedWindow {
    val from = (if (row.status == RuntimeScheduleStatus.PAUSED) row.missedFrom ?: row.nextFireAt else row.missedFrom)
        ?: return NOTHING_MISSED
    val recurrence = recurrenceOf(row)
    val zone = zoneOf(row)

    var count = 0
    var first: Long? = null
    var last: Long? = null
    var cursor = from
    var more = true
    var look = 0
    while (look < MAX_LOOKS && more) {
        look++
        val range = slotsBetween(recurrence, zone, Instant.ofEpochMilli(cursor), Instant.ofEpochMilli(now), SLOTS_PER_LOOK)
        val end = range.slots.lastOrNull()?.at?.toEpochMilli()
        val recorded = if (end != null) recordedSlotTimes(row.id, cursor, end) else emptySet()
        for (slot in range.slots) {
            val ms = slot.at.toEpochMilli()
            if (ms in recorded) continue
            if (++count > START_ALL_LIMIT) break
            if (first == null) first = ms
            last = ms
        }
        if (count > START_ALL_LIMIT) break
        more = range.truncated
        if (end != null) cursor = end + 1
    }
    if (!more) return MissedWindow(count, false, first, last)

    val lastSlot = lastUndecidedSlot(row, from, now) ?: return NOTHING_MISSED
    return MissedWindow(START_ALL_LIMIT, true, first ?: lastSlot, lastSlot)
}

/** The Runtime's held rows, oldest first (createdAt, item position, id), with what each would start from. */
private fun ScheduleTx.heldChains(id: String): List<HeldChainView> {
    val items = runtimeItems(id).associateBy { it.id }
    return itemRunsOfRuntime(id, HELD)
        .sortedWith(compareBy<ItemRunRow>({ it.createdAt }, { items[it.itemId]?.position ?: 0 }, { it.id }))
        .map { run ->
            val occurrence = occurrence(run.occurrenceId) ?: error("no schedule occurrence ${run.occurrenceId}")
            val item = items[run.itemId] ?: error("no runtime schedule item ${run.itemId}")
            val parent = run.parentRunId?.let(::itemRun)
            HeldChainView(
                id = run.id, itemId = run.itemId, name = item.masterName, occurrenceNumber = occurrence.number,
                scheduledAt = occurrence.scheduledAt, fromRunLabel = parent?.runtimeLabel, fromFinalState = parent?.finalState,
                fromFinishedAt = parent?.finishedAt, disabled = item.disabled,
            )
        }
}

private fun ScheduleTx.pausedByName(id: String): String? = lastEventOf(id, "paused")?.actorName

/**
 * What the Resume dialog shows. An active Runtime with no window waiting simply has nothing to show.
 * The window is read in the Runtime's stored zone, not [zone] (T8-3): a paused Runtime is not moved
 * by a phone zone change until it is active again (R9).
 */
fun ScheduleTx.getResumePreview(id: String, @Suppress("UNUSED_PARAMETER") zone: ZoneId, now: Long): ResumePreview {
    val row = runtimeOrThrow(id)
    if (row.status !in LIVE) throw wrongState(row, "Resume")
    val window = missedWindow(row, now)
    return ResumePreview(
        missedCount = window.count, missedMore = window.more, missedFirst = window.first, missedLast = window.last,
        startAllAllowed = !window.more, held = heldChains(id),
        pausedAt = row.pausedAt, pausedBy = if (row.status == RuntimeScheduleStatus.PAUSED) pausedByName(id) else null,
    )
}

// ------------------------------------------------------------------------------------------- pause

fun ScheduleTx.pauseRuntimeSchedule(id: String, actor: ScheduleActor, now: Long) {
    val row = runtimeOrThrow(id)
    if (row.status != RuntimeScheduleStatus.ACTIVE) throw wrongState(row, "Pause")

    // §7.3: slots a catch-up has not started go back to the undecided window, and merge with any
    // outage window. nextFireAt stays where it was (§5.4).
    val returnedFrom = if (row.catchupMode != null) row.catchupCursor else null
    updateRuntime(row.copy(
        status = RuntimeScheduleStatus.PAUSED, pausedAt = now,
        missedFrom = earliest(row.missedFrom, returnedFrom),
        missedTo = latest(row.missedTo, if (returnedFrom != null) row.catchupTo else null),
        catchupMode = null, catchupCursor = null, catchupTo = null,
    ))
    val requested = itemRunsOfRuntime(id, setOf(ItemRunStatus.START_REQUESTED))
    for (r in requested) updateItemRun(r.copy(status = ItemRunStatus.HELD))

    appendEvent(row, "paused", actor, now, buildJsonObject {
        put("catchupReturnedFrom", isoOrNull(returnedFrom))
        put("chainsHeldAgain", requested.size)
    })
}

// ------------------------------------------------------------------------------------------ resume

private data class Catchup(val mode: String?, val cursor: Long?, val to: Long?)

/**
 * The catch-up columns after a choice. A catch-up already running only ever coexists with an outage
 * window. Only `all` can merge with it: a declined slot leaves no row, so a range reaching over it,
 * or a Pause returning that range to the window, would start it after all.
 */
private fun catchupAfter(row: RuntimeScheduleRow, missed: MissedChoice?, window: MissedWindow, now: Long): Catchup {
    if (missed != null && missed != MissedChoice.ALL && row.catchupMode != null) {
        throw ScheduleError(
            "RUNTIME_SCHEDULE_STATE",
            "${row.label} is still catching up, so these starts cannot be declined yet. Choose all, or try again when it has finished.",
        )
    }
    return when (missed) {
        // Since a running catch-up's window closed, slots have fired or are in this window, and none
        // can have been declined (above), so one range covers both.
        MissedChoice.ALL -> Catchup(MissedChoice.ALL.wire, earliest(row.catchupCursor, window.first), now)
        MissedChoice.LATEST -> Catchup(MissedChoice.LATEST.wire, window.last, window.last)
        else -> Catchup(row.catchupMode, row.catchupCursor, row.catchupTo)
    }
}

private data class HeldSettled(val started: Int, val skipped: Int)

/** Applies the choice to the held rows. A disabled item's row is skipped_disabled whatever was asked. */
private fun ScheduleTx.settleHeldRows(choice: ResumeChoice, held: List<HeldChainView>): HeldSettled {
    val heldIds = held.map { it.id }.toSet()
    val named = choice.startHeld.toList() + choice.skipHeld.toList()
    if (named.toSet().size != named.size || !named.all { it in heldIds }) {
        throw ScheduleError("RUNTIME_SCHEDULE_STATE", "The chains waiting have changed: review them and try again")
    }
    var started = 0
    var skipped = 0
    for (h in held) {
        val status = when {
            h.disabled -> ItemRunStatus.SKIPPED_DISABLED
            h.id in choice.skipHeld -> ItemRunStatus.SKIPPED_ON_RESUME
            else -> ItemRunStatus.START_REQUESTED
        }
        if (status == ItemRunStatus.START_REQUESTED) started++ else skipped++
        val run = itemRun(h.id) ?: error("no schedule item run ${h.id}")
        updateItemRun(run.copy(status = status))
    }
    return HeldSettled(started, skipped)
}

/**
 * Writes the decision down; the tick carries it out ([com.trajectorypro.solo.scheduling.tick.runCatchup]).
 * Also resolves an outage window on an active Runtime (§6.4). The window and the next slot are read
 * in the Runtime's stored zone, not [zone] (T8-3).
 */
fun ScheduleTx.resumeRuntimeSchedule(
    id: String, choice: ResumeChoice, @Suppress("UNUSED_PARAMETER") zone: ZoneId, actor: ScheduleActor, now: Long,
): ResumeResult {
    val row = runtimeOrThrow(id)
    val windowWaiting = row.status == RuntimeScheduleStatus.ACTIVE && row.missedFrom != null
    if (row.status != RuntimeScheduleStatus.PAUSED && !windowWaiting) throw wrongState(row, "Resume")

    val window = missedWindow(row, now)
    // The person chose from a count they were shown; a paused schedule keeps missing slots, so the
    // count may have grown while the dialog was open. Decide nothing on a number they did not see.
    if (choice.expectedMissedCount != null && choice.expectedMissedCount != window.count) {
        throw ScheduleError(
            "RESUME_CHOICE_REQUIRED",
            "The number of missed starts changed: ${if (window.more) "more than $START_ALL_LIMIT" else window.count} now.",
        )
    }
    val missed = if (window.count > 0) choice.missed else null
    if (window.count > 0 && missed == null) {
        throw ScheduleError("RESUME_CHOICE_REQUIRED", "Scheduled starts were missed: choose all, latest or skip")
    }
    if (missed == MissedChoice.ALL && window.more) {
        throw ScheduleError(
            "RESUME_CHOICE_REQUIRED",
            "More than $START_ALL_LIMIT scheduled starts were missed, which is too many to start all: choose latest or skip",
        )
    }

    val catchup = catchupAfter(row, missed, window, now)
    val held = heldChains(id)
    val chains = settleHeldRows(choice, held)
    val next = nextOccurrence(recurrenceOf(row), zoneOf(row), Instant.ofEpochMilli(now))
    updateRuntime(row.copy(
        status = RuntimeScheduleStatus.ACTIVE, pausedAt = null, missedFrom = null, missedTo = null,
        nextFireAt = next?.at?.toEpochMilli(), catchupMode = catchup.mode, catchupCursor = catchup.cursor, catchupTo = catchup.to,
    ))

    val startedSlots = when (missed) {
        MissedChoice.ALL -> window.count
        MissedChoice.LATEST -> 1
        else -> 0
    }
    // Counting stops at the limit: with missedMore, more than this many were skipped.
    val result = ResumeResult(startedSlots, chains.started, window.count - startedSlots, chains.skipped, window.more)
    val heldIds = held.map { it.id }
    appendEvent(row, "resumed", actor, now, buildJsonObject {
        put("missed", missed?.wire?.let(::JsonPrimitive) ?: JsonNull)
        // T8-2: always the named lists, in held order (the reference also logs 'start' / 'skip').
        put("heldChains", buildJsonObject {
            put("start", jsonIds(heldIds.filter { it in choice.startHeld }))
            put("skip", jsonIds(heldIds.filter { it in choice.skipHeld }))
        })
        put("missedCount", window.count)
        put("window", if (window.first != null) buildJsonObject {
            put("from", isoMillis(window.first))
            put("to", isoMillis(now))
        } else JsonNull)
        put("startedSlots", result.startedSlots)
        put("startedChains", result.startedChains)
        put("skippedSlots", result.skippedSlots)
        put("skippedChains", result.skippedChains)
        put("missedMore", result.missedMore)
    })
    return result
}

// ------------------------------------------------------------------------------------------ cancel

fun ScheduleTx.cancelRuntimeSchedule(id: String, reason: String, actor: ScheduleActor, now: Long) {
    val why = reason.trim()
    if (why.isEmpty()) throw ScheduleError("CONFIRMATION_REQUIRED", "Cancel needs a reason")
    val row = runtimeOrThrow(id)
    if (row.status !in LIVE) throw wrongState(row, "Cancel")

    updateRuntime(row.copy(
        status = RuntimeScheduleStatus.CANCELLED, endedAt = now, nextFireAt = null, missedFrom = null, missedTo = null,
        catchupMode = null, catchupCursor = null, catchupTo = null,
    ))
    val waiting = itemRunsOfRuntime(id, WAITING)
    for (r in waiting) updateItemRun(r.copy(status = ItemRunStatus.CANCELLED))
    for (item in runtimeItems(id)) updateRuntimeItem(item.copy(specJson = null))

    appendEvent(row, "cancelled", actor, now, buildJsonObject {
        put("reason", why)
        put("cancelledChains", waiting.size)
    })
}

/**
 * Takes an ended Runtime Schedule off the list; the row stays (S7, §12b). It is refused while a run
 * it started is still going, as that run still reports back here. Removing one already removed
 * changes nothing and logs nothing.
 */
fun ScheduleTx.removeRuntimeSchedule(id: String, actor: ScheduleActor, now: Long) {
    val row = runtimeOrThrow(id)
    if (row.status in LIVE) throw wrongState(row, "Remove")
    if (row.removedAt != null) return
    if (itemRunsOfRuntime(id, OPEN).isNotEmpty()) {
        throw ScheduleError("RUNTIME_SCHEDULE_STATE", "${row.label} still has runs going. Remove it when they have ended.")
    }
    updateRuntime(row.copy(removedAt = now))
    appendEvent(row, "removed", actor, now, buildJsonObject {
        put("label", row.label)
        put("name", row.name)
    })
}

// ----------------------------------------------------------------------------- disable and re-enable

/** §7.2: a disabled item does not start. Runs already going are untouched, and re-enabling back-fills nothing. */
fun ScheduleTx.setRuntimeItemDisabled(runtimeId: String, itemId: String, disabled: Boolean, actor: ScheduleActor, now: Long) {
    val item = runtimeItem(itemId)?.takeIf { it.runtimeId == runtimeId }
        ?: throw ScheduleError("RUNTIME_SCHEDULE_NOT_FOUND", "Runtime Schedule item not found")
    val row = runtimeOrThrow(runtimeId)
    if (row.status !in LIVE) throw wrongState(row, if (disabled) "Disable" else "Re-enable")
    if (item.disabled == disabled) return

    updateRuntimeItem(item.copy(disabled = disabled, disabledAt = if (disabled) now else null))
    appendEvent(row, if (disabled) "item_disabled" else "item_enabled", actor, now, buildJsonObject {
        put("itemId", itemId)
        put("name", item.masterName)
    })
}

// ------------------------------------------------------------------------------------- acknowledge

/**
 * §7.2 Dismiss: clears Needs attention for failed and lost rows of this Runtime, named or all
 * ([itemRunIds] null). Any other row, or one already dismissed, is left out of the count. Allowed
 * after the Runtime has ended, since its failures still show. Returns how many were dismissed.
 */
fun ScheduleTx.acknowledgeRuntimeItems(runtimeId: String, itemRunIds: List<String>?, actor: ScheduleActor, now: Long): Int {
    val row = runtimeOrThrow(runtimeId)
    if (itemRunIds != null && itemRunIds.isEmpty()) return 0
    val named = itemRunIds?.toSet()
    val dismissed = itemRunsOfRuntime(runtimeId, DISMISSABLE)
        .filter { it.acknowledgedAt == null && (named == null || it.id in named) }
    if (dismissed.isEmpty()) return 0
    for (r in dismissed) updateItemRun(r.copy(acknowledgedAt = now))
    appendEvent(row, "items_acknowledged", actor, now, buildJsonObject {
        put("count", dismissed.size)
        put("runIds", jsonIds(dismissed.map { it.id }))
    })
    return dismissed.size
}
