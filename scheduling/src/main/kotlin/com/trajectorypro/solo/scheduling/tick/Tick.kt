// One schedule tick (reference tick.ts; spec 2026-11-08 §6.1), run by EngineRuntime.settle() after
// every pump (S6) and at the wake time it asks for: follow the phone's zone (S2), process ended
// runs, carry out Resume decisions, fire due slots, then the housekeeping that follows from them,
// last of all writing each pass that has completed to schedule history.

package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.recurrence.Slot
import com.trajectorypro.solo.scheduling.recurrence.nextOccurrence
import com.trajectorypro.solo.scheduling.recurrence.slotsBetween
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import java.time.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val LOST_SCAN_EVERY_MS = 60_000L

data class TickResult(
    val chains: Int,
    val catchup: Int,
    val fired: Int,
    val lost: Int,
    val finished: Int,
    val recorded: Int,
    val zoneChanges: Int,
)

/** R6: only calendar patterns follow the phone's zone; `interval` keeps its Enable zone and `onceAt` is an instant. */
private fun followsPhoneZone(r: Recurrence) =
    r is Recurrence.Daily || r is Recurrence.Weekly || r is Recurrence.Monthly || r is Recurrence.Yearly

/**
 * S2 / R6: an active calendar Runtime whose stored zone is not the phone's has its next slot
 * recomputed in the phone's zone (`nextOccurrence(r, newZone, after = now)`), the new zone stored,
 * and a `system` event `time_zone_changed` `{from, to}`. A 07:00 daily stays 07:00 local.
 *
 * A Runtime is left for a later call while a slot is due (`nextFireAt <= now`): the tick fires it
 * (or records it missed, or realigns it) in the zone it was due in, and then runs this step again,
 * which moves it. Also left: one with a catch-up being carried out, one with no next slot, and a
 * paused one (Resume sees the window it was paused in; it moves once active). A day already fired
 * in the old zone is not fired again in the new one: the next slot is moved past the last
 * occurrence number.
 *
 * Moving east can pass old-zone slots that had not fired (07:00 New York is 13:00 Berlin; landing at
 * 07:30 Berlin, the next 07:00 is tomorrow's). They are not fired and no missed window is opened
 * (R10): the event records them as `skipped` (a count) with `skippedFrom` / `skippedTo` (the first
 * and last skipped old-zone instants), and leaves those keys out when nothing was skipped. One
 * transaction per Runtime; returns how many moved.
 */
fun TickContext.followPhoneZone(now: Long): Int {
    val phone = zone.zone()
    val candidates = store.read {
        runtimes().filter {
            it.status == RuntimeScheduleStatus.ACTIVE && it.timeZone != phone.id && it.catchupMode == null &&
                it.nextFireAt != null && it.nextFireAt > now
        }
    }
    var moved = 0
    for (candidate in candidates) {
        try {
            val done = store.transaction {
                val row = runtime(candidate.id)?.takeIf { it == candidate } ?: return@transaction false
                val recurrence = recurrenceOf(row)
                if (!followsPhoneZone(recurrence)) return@transaction false
                val lastNumber = maxOccurrenceNumber(row.id)
                var next = nextOccurrence(recurrence, phone, Instant.ofEpochMilli(now))
                while (next != null && lastNumber != null && next.number <= lastNumber) next = nextOccurrence(recurrence, phone, next.at)
                val skipped = skippedOldZoneSlots(recurrence, zoneOf(row), row.nextFireAt!!, next)
                updateRuntime(row.copy(timeZone = phone.id, nextFireAt = next?.at?.toEpochMilli()))
                appendSystemEvent(row.id, "time_zone_changed", now, buildJsonObject {
                    put("from", row.timeZone)
                    put("to", phone.id)
                    if (skipped.isNotEmpty()) {
                        put("skipped", skipped.size)
                        put("skippedFrom", isoMillis(skipped.first().at.toEpochMilli()))
                        put("skippedTo", isoMillis(skipped.last().at.toEpochMilli()))
                    }
                })
                true
            }
            if (done) moved++
        } catch (err: Exception) {
            log.logOnce(candidate.id, reasonOf(err))
        }
    }
    return moved
}

/** Zones differ by at most 26 hours, so the old zone's unfired slots lie within this of its next one. */
private const val ZONE_SPREAD_MS = 2 * 24 * 3_600_000L

/**
 * R10: the old zone's slots from its pending `nextFireAt` up to the new next slot, less those whose
 * day the new zone still fires (a number at or past the new next slot's). None of them has fired.
 */
private fun skippedOldZoneSlots(r: Recurrence, oldZone: java.time.ZoneId, oldNext: Long, newNext: Slot?): List<Slot> {
    val to = (newNext?.at?.toEpochMilli() ?: (oldNext + ZONE_SPREAD_MS)) - 1
    if (to < oldNext) return emptyList()
    val slots = slotsBetween(r, oldZone, Instant.ofEpochMilli(oldNext), Instant.ofEpochMilli(to), MAX_SKIPPED_LISTED).slots
    return if (newNext == null) slots else slots.filter { it.number < newNext.number }
}

private const val MAX_SKIPPED_LISTED = 1000

class ScheduleTick(private val ctx: TickContext) {
    /** This tick's own lost-scan clock (the reference's is module-wide). */
    private var lastLostScanAt: Long? = null

    fun run(now: Long): TickResult {
        var zoneChanges = ctx.followPhoneZone(now)
        val chains = ctx.processEndedRuns(now)
        val catchup = ctx.runCatchup(now)
        val fired = ctx.fireDueSlots(now)
        // A Runtime left alone above because a slot was due has now fired it, recorded it missed or
        // realigned it, so its next slot is past now: move it before the app arms the wake.
        zoneChanges += ctx.followPhoneZone(now)
        val lost = scanForLostRuns(now)
        val finished = ctx.finishCompletedSchedules(now)
        val recorded = ctx.recordFinishedPasses(now)
        return TickResult(chains, catchup, fired, lost, finished, recorded, zoneChanges)
    }

    /**
     * When the app must run the next tick (S6): [now] while a catch-up is being carried out or a
     * `start_requested` row waits; otherwise the earliest of the active Runtimes' `nextFireAt` and,
     * for a `started` row seen gone once, its `lostSeenAt` + 1 minute (R11: the second look, so a
     * lost run is confirmed and a `once` Runtime can finish with nothing else going on); null when
     * there is neither. Ended runs need no wake: the app ticks after every engine settle.
     */
    fun nextWakeAt(now: Long): Long? = ctx.store.read {
        val active = runtimes().filter { it.status == RuntimeScheduleStatus.ACTIVE }
        when {
            active.any { it.catchupMode != null } -> now
            itemRunsWithStatus(setOf(ItemRunStatus.START_REQUESTED), 1).isNotEmpty() -> now
            else -> {
                val slot = active.mapNotNull(RuntimeScheduleRow::nextFireAt).minOrNull()
                val secondLook = itemRunsWithStatus(setOf(ItemRunStatus.STARTED), Int.MAX_VALUE)
                    .mapNotNull { it.lostSeenAt }.minOrNull()?.plus(LOST_SCAN_EVERY_MS)
                listOfNotNull(slot, secondLook).minOrNull()
            }
        }
    }

    /** Once a minute at most (§6.3). A clock that moved backwards scans now rather than waiting it out. */
    private fun scanForLostRuns(now: Long): Int {
        val last = lastLostScanAt
        if (last != null) {
            val sinceLast = now - last
            if (sinceLast in 0 until LOST_SCAN_EVERY_MS) return 0
        }
        lastLostScanAt = now
        return ctx.markLostRuns(now)
    }
}
