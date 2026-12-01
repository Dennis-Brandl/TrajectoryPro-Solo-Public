// Carrying out a Resume decision (reference catchup.ts; spec 2026-11-08 §7.3): the controls write it
// down and the tick creates the runs, one ScheduleStore.transaction per chain or slot (S4). Held
// chains go first, oldest first, then missed slots, oldest first.
//
// Single writer: every control and the tick run on the engine thread, so the reference's row locks,
// SKIP LOCKED and lockItemWorkflows are not needed. Each unit re-reads its rows inside its own
// transaction, so a Pause, Disable or Cancel that committed before it is seen.

package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.recurrence.Slot
import com.trajectorypro.solo.scheduling.recurrence.nextOccurrence
import com.trajectorypro.solo.scheduling.recurrence.slotsBetween
import com.trajectorypro.solo.scheduling.store.DuplicateKeyException
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.OccurrenceOrigin
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import java.time.Instant
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val MAX_CHAINS_PER_CALL = 50
const val MAX_CATCHUP_SLOTS_PER_CALL = 20
private const val SLOTS_PER_LOOK = 100
private val REQUESTED = setOf(ItemRunStatus.START_REQUESTED)

/** The times in this range (inclusive) that already have an occurrence, in epoch ms. */
fun ScheduleTx.recordedSlotTimes(runtimeId: String, from: Long, to: Long): Set<Long> =
    occurrenceTimes(runtimeId, from, to, Int.MAX_VALUE).toSet()

/** Starts one chain the Resume asked for. */
private fun ScheduleTx.startRequestedChain(ctx: TickContext, run: ItemRunRow, occurrence: OccurrenceRow, runtime: RuntimeScheduleRow, now: Long) {
    val item = runtimeItem(run.itemId) ?: error("no runtime schedule item ${run.itemId}")
    // §7.2: a disabled item does not start, whenever it was disabled.
    if (item.disabled) {
        updateItemRun(run.copy(status = ItemRunStatus.SKIPPED_DISABLED))
        return
    }
    val parent = run.parentRunId?.let(::itemRun)
    if (parent == null) {
        updateItemRun(run.copy(status = ItemRunStatus.FAILED_TO_START, detail = "The run that triggered this chain is gone"))
        return
    }
    startChainItem(ctx.engine, parent, item, chainContext(parent, runtime, occurrence), now)
}

private enum class ChainOutcome { SETTLED, PASSED, GONE }

/**
 * The `start_requested` rows, oldest first (createdAt, item position, id), at most 50 per call. One
 * whose Runtime is no longer active stays as it is for the next Resume, Pause or Cancel to settle.
 * One that throws stays too, is logged, and is tried again on the next tick. Returns the chains settled.
 */
private fun TickContext.startRequestedChains(now: Long): Int {
    // Single writer: one read replaces the reference's per-attempt query with its passed lists.
    val requested = store.read {
        val position = HashMap<String, Int>()
        itemRunsWithStatus(REQUESTED, Int.MAX_VALUE).sortedWith(
            compareBy<ItemRunRow>({ it.createdAt }, { position.getOrPut(it.itemId) { runtimeItem(it.itemId)?.position ?: 0 } }, { it.id }),
        )
    }
    val passedRuntimes = HashSet<String>()
    var settled = 0
    var attempts = 0
    for (candidate in requested) {
        if (settled >= MAX_CHAINS_PER_CALL || attempts >= MAX_ATTEMPTS_PER_CALL) break
        var runtimeId: String? = null
        try {
            val outcome = store.transaction {
                val run = itemRun(candidate.id)?.takeIf { it.status == ItemRunStatus.START_REQUESTED } ?: return@transaction ChainOutcome.GONE
                val occurrence = occurrence(run.occurrenceId) ?: error("no schedule occurrence ${run.occurrenceId}")
                runtimeId = occurrence.runtimeId
                if (occurrence.runtimeId in passedRuntimes) return@transaction ChainOutcome.GONE
                val runtime = runtime(occurrence.runtimeId)
                if (runtime?.status != RuntimeScheduleStatus.ACTIVE) return@transaction ChainOutcome.PASSED
                startRequestedChain(this@startRequestedChains, run, occurrence, runtime, now)
                ChainOutcome.SETTLED
            }
            if (outcome == ChainOutcome.GONE) continue
            attempts++
            if (outcome == ChainOutcome.SETTLED) settled++ else passedRuntimes += runtimeId!!
        } catch (err: Exception) {
            attempts++
            log.logOnce(runtimeId ?: candidate.occurrenceId, reasonOf(err))
        }
    }
    return settled
}

/** The first slot from the cursor to the window's end with no occurrence, or null when none is left. */
private fun ScheduleTx.nextOpenSlot(row: RuntimeScheduleRow): Slot? {
    val to = row.catchupTo ?: return null
    var from = row.catchupCursor ?: return null
    val recurrence = recurrenceOf(row)
    val zone = zoneOf(row)
    while (true) {
        val slots = slotsBetween(recurrence, zone, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to), SLOTS_PER_LOOK).slots
        val last = slots.lastOrNull() ?: return null
        val recorded = recordedSlotTimes(row.id, from, last.at.toEpochMilli())
        slots.firstOrNull { it.at.toEpochMilli() !in recorded }?.let { return it }
        from = last.at.toEpochMilli() + 1
    }
}

/** What follows a handled slot: the cursor moves to the next one, or the catch-up is over. */
private fun ScheduleTx.moveCursorPast(row: RuntimeScheduleRow, slot: Slot, now: Long) {
    val next = nextOccurrence(recurrenceOf(row), zoneOf(row), slot.at)
    if (next != null && next.at.toEpochMilli() <= row.catchupTo!!) {
        updateRuntime(row.copy(catchupCursor = next.at.toEpochMilli()))
    } else {
        finishCatchup(row, now)
    }
}

private fun ScheduleTx.finishCatchup(row: RuntimeScheduleRow, now: Long) {
    updateRuntime(row.copy(catchupMode = null, catchupCursor = null, catchupTo = null))
    appendSystemEvent(row.id, "catchup_finished", now, buildJsonObject {
        put("mode", row.catchupMode?.let(::JsonPrimitive) ?: JsonNull)
    })
}

/** The slot has an occurrence after all, so firing it can never succeed. False if the row has moved on. */
private fun TickContext.skipRecordedSlot(seen: RuntimeScheduleRow, slot: Slot, now: Long): Boolean = store.transaction {
    val row = runtime(seen.id)
    if (row?.status != RuntimeScheduleStatus.ACTIVE || row.catchupCursor != seen.catchupCursor) return@transaction false
    moveCursorPast(row, slot, now)
    appendSystemEvent(row.id, "slot_already_recorded", now, buildJsonObject {
        put("number", slot.number)
        put("scheduledAt", isoMillis(slot.at.toEpochMilli()))
    })
    true
}

private enum class SlotOutcome { NONE, FIRED, CLEARED }

/**
 * Missed slots, oldest first (catch-up cursor, then id), at most 20 per call and one per
 * transaction. A Runtime's slots wait until its chains have all started (§7.3). A Runtime that throws
 * is logged and passed over for the rest of the call, and does not use up the 20. Returns the slots fired.
 */
private fun TickContext.fireCatchupSlots(now: Long): Int {
    val tried = HashSet<String>()
    var fired = 0
    var attempts = 0
    while (fired < MAX_CATCHUP_SLOTS_PER_CALL && attempts < MAX_ATTEMPTS_PER_CALL) {
        attempts++
        var seenRow: RuntimeScheduleRow? = null
        var seenSlot: Slot? = null
        try {
            val outcome = store.transaction {
                val row = runtimes()
                    .filter { it.status == RuntimeScheduleStatus.ACTIVE && it.catchupMode != null && it.id !in tried }
                    .filter { itemRunsOfRuntime(it.id, REQUESTED).isEmpty() }
                    .minWithOrNull(compareBy<RuntimeScheduleRow>({ it.catchupCursor }, { it.id }))
                    ?: return@transaction SlotOutcome.NONE
                seenRow = row
                val slot = nextOpenSlot(row)
                if (slot == null) {
                    finishCatchup(row, now)
                    return@transaction SlotOutcome.CLEARED
                }
                seenSlot = slot
                fireOneSlot(engine, row, slot, OccurrenceOrigin.RESUME, now)
                moveCursorPast(row, slot, now)
                SlotOutcome.FIRED
            }
            if (outcome == SlotOutcome.NONE) break
            if (outcome == SlotOutcome.FIRED) fired++
        } catch (err: Exception) {
            // No row yet means the query for one failed, which is not one Runtime's fault.
            val row = seenRow ?: throw err
            try {
                val slot = seenSlot
                val moved = slot != null && err is DuplicateKeyException && err.key == SLOT_ALREADY_RECORDED && skipRecordedSlot(row, slot, now)
                if (!moved) {
                    tried += row.id
                    log.logOnce(row.id, reasonOf(err))
                }
            } catch (again: Exception) {
                tried += row.id
                log.logOnce(row.id, reasonOf(again))
            }
        }
    }
    return fired
}

/** One tick's share of the Resume decisions. Returns the chains settled plus the slots fired. */
fun TickContext.runCatchup(now: Long): Int {
    val chains = startRequestedChains(now)
    val slots = fireCatchupSlots(now)
    return chains + slots
}
