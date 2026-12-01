// Firing due slots and outage windows (reference fire.ts; spec 2026-11-08 §6.2, §6.4). One
// ScheduleStore.transaction per Runtime Schedule (S4): the scheduler is the single writer, which
// replaces the reference's row lock, and schedule_occurrence's unique key means a slot cannot fire
// twice. There are no savepoints: everything that makes one item failed_to_start (an unparsable or
// empty value, a missing spec, a parameter the spec does not accept) is decided before
// ScheduleEngine.createRun, which only inserts. Any exception rolls the whole slot back, so it stays
// due and is tried again on the next tick.

package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.definition.ResolveContext
import com.trajectorypro.solo.scheduling.definition.Resolved
import com.trajectorypro.solo.scheduling.definition.ValueSource
import com.trajectorypro.solo.scheduling.definition.parseValueSource
import com.trajectorypro.solo.scheduling.definition.resolveParams
import com.trajectorypro.solo.scheduling.enable.MAX_PARAM_LENGTH
import com.trajectorypro.solo.scheduling.ports.ScheduleEngine
import com.trajectorypro.solo.scheduling.ports.ZoneProvider
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.recurrence.RecurrenceParse
import com.trajectorypro.solo.scheduling.recurrence.Slot
import com.trajectorypro.solo.scheduling.recurrence.nextOccurrence
import com.trajectorypro.solo.scheduling.recurrence.parseStoredRecurrence
import com.trajectorypro.solo.scheduling.store.DuplicateKeyException
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.OccurrenceOrigin
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.store.ScheduleActorKind
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleStore
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What one tick works with. [zone] is the phone's zone (S2), used by the tick's zone step (Task 7);
 * firing reads each Runtime's stored `timeZone`. [lateTolerance] is the Settings tolerance in ms (the
 * reference's `schedule_late_tolerance_minutes`), read at each fire: the app keeps one context for its
 * lifetime (its [log] memory and the tick's lost-scan clock live with it) and passes the Settings value
 * as it changes. [log] takes the once-per-message error lines.
 */
data class TickContext(
    val store: ScheduleStore,
    val engine: ScheduleEngine,
    val zone: ZoneProvider,
    val lateTolerance: () -> Long,
    val log: OnceLog = OnceLog.STDERR,
) {
    /** A fixed tolerance of [lateToleranceMs]. */
    constructor(store: ScheduleStore, engine: ScheduleEngine, zone: ZoneProvider, lateToleranceMs: Long, log: OnceLog = OnceLog.STDERR) :
        this(store, engine, zone, { lateToleranceMs }, log)
}

const val MAX_ROWS_PER_CALL = 20
/** Rows that throw do not use up the 20, so this is what bounds a tick when many are broken. */
const val MAX_ATTEMPTS_PER_CALL = 100
const val SLOT_ALREADY_RECORDED = "schedule_occurrence_slot_uq"
/** A slot this close to due is on time: the tick itself can take this long to reach it. */
const val ON_TIME_WITHIN_MS = 60_000L

/** The frozen label a scheduled run carries (S9): `RS-12 / occurrence 7`. */
fun scheduleLabel(runtimeLabel: String, occurrenceNumber: Int) = "$runtimeLabel / occurrence $occurrenceNumber"

/** The exception's own message (the reference strips drizzle's wrapper; here there is none). */
fun reasonOf(err: Throwable): String = err.message ?: err.toString()

/** A broken row fails on every tick, so each message for each id goes to [sink] only once. */
class OnceLog(private val sink: (String) -> Unit) {
    private val logged = HashSet<String>()

    @Synchronized
    fun logOnce(runtimeId: String, message: String) {
        val key = "$runtimeId\n$message"
        if (key in logged) return
        if (logged.size >= MAX_REMEMBERED_LOGS) logged.clear()
        logged += key
        sink("[scheduling] Runtime Schedule $runtimeId: $message")
    }

    companion object {
        const val MAX_REMEMBERED_LOGS = 1000
        val STDERR = OnceLog { System.err.println(it) }
    }
}

// JS `Date.toISOString()`: always three fraction digits, so event details read as the reference's.
private val ISO_MILLIS: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

internal fun isoMillis(ms: Long): String = ISO_MILLIS.format(Instant.ofEpochMilli(ms))

/** The Runtime's frozen recurrence (any stored type, incl. `onceAt`, R1). */
internal fun recurrenceOf(row: RuntimeScheduleRow): Recurrence = when (val p = parseStoredRecurrence(row.recurrence)) {
    is RecurrenceParse.Ok -> p.value
    is RecurrenceParse.Invalid -> throw IllegalStateException(
        "stored recurrence is not valid: ${(p.problems + p.unknownFields.map { "unknown field $it" }).joinToString("; ")}",
    )
}

/** The zone the Runtime's slots are computed in: its stored `timeZone`, which the tick's zone step moves (S2, R6; Tick.kt). */
internal fun zoneOf(row: RuntimeScheduleRow): ZoneId = ZoneId.of(row.timeZone)

private fun Slot.ms() = at.toEpochMilli()

internal fun ScheduleTx.appendSystemEvent(runtimeId: String, action: String, now: Long, detail: JsonObject? = null) =
    insertEvent(ScheduleEventRow(
        id = UUID.randomUUID().toString(), runtimeId = runtimeId, masterId = null, at = now, action = action,
        actorKind = ScheduleActorKind.SYSTEM, actorName = null, reason = null, detail = detail,
    ))

/** A chained item's triggering run, whose label names it when a value is empty. */
data class ParentRun(val id: String, val runtimeLabel: String?)

data class ItemStart(
    val occurrenceId: String,
    val item: RuntimeItemRow,
    /** The frozen label the run carries: `<RS label> / occurrence <n>`. */
    val label: String,
    val values: ResolveContext,
    /** When the item run row is written (its `createdAt`). */
    val now: Long,
    /** A chained item: the run that triggered it. */
    val parentRun: ParentRun? = null,
    /** The item already has a run row, a held one: record the outcome there rather than adding one. */
    val existingRunId: String? = null,
)

/** Thrown before createRun for a reason that is this item's alone: it becomes failed_to_start. */
private class ItemFailure(message: String) : RuntimeException(message)

/** The frozen params as value sources; one that no longer parses fails the item. */
private fun paramsOf(item: RuntimeItemRow): Map<String, ValueSource> {
    val out = LinkedHashMap<String, ValueSource>()
    for ((id, json) in item.params) {
        out[id] = parseValueSource(json, allowTrigger = true).getOrElse { throw ItemFailure(reasonOf(it)) }
    }
    return out
}

/** The spec's starting parameter ids (instantiate.ts `startingParameterSpecs`: junk entries are dropped). */
private fun startingParameterIds(spec: JsonObject): Set<String> {
    val list = spec["starting_parameter_specifications"] as? JsonArray ?: return emptySet()
    return list.mapNotNull { p -> ((p as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content }.toSet()
}

/** instantiate.ts `validateStartingParams`, on resolved string values (the reference's createRuntimeWorkflow check). */
private fun validateStartingParams(spec: JsonObject, values: Map<String, String>) {
    val ids = startingParameterIds(spec)
    if (values.size > MAX_STARTING_PARAMS) throw ItemFailure("too many parameters")
    for ((key, v) in values) {
        if (key !in ids) throw ItemFailure("unknown parameter: $key")
        if (v.length > MAX_PARAM_LENGTH) throw ItemFailure("parameter $key exceeds length cap")
    }
}

/** instantiate.ts `MAX_STARTING_PARAMS`. */
const val MAX_STARTING_PARAMS = 200

/**
 * Starts one item and records the outcome on its run row: `started` or `failed_to_start`. Every
 * reason for failed_to_start is found before [ScheduleEngine.createRun] (S4), so one bad item never
 * stops the others. An exception from createRun or from a write is not this item's: it propagates and
 * the caller's whole transaction rolls back, to run again on a later tick.
 */
fun ScheduleTx.startScheduleItem(engine: ScheduleEngine, start: ItemStart): String {
    val item = start.item
    val itemRunId = start.existingRunId ?: UUID.randomUUID().toString()
    fun record(status: String, instanceId: String?, runtimeLabel: String?, detail: String?) {
        if (start.existingRunId != null) {
            val row = itemRun(start.existingRunId) ?: error("no schedule item run ${start.existingRunId}")
            updateItemRun(row.copy(status = status, workflowInstanceId = instanceId, runtimeLabel = runtimeLabel, detail = detail))
        } else {
            insertItemRun(ItemRunRow(
                id = itemRunId, occurrenceId = start.occurrenceId, itemId = item.id, parentRunId = start.parentRun?.id,
                workflowInstanceId = instanceId, runtimeLabel = runtimeLabel, status = status, finalState = null,
                triggerValues = null, detail = detail, acknowledgedAt = null, createdAt = start.now, finishedAt = null,
                lostSeenAt = null,
            ))
        }
    }

    val ready = try {
        val resolved = resolveParams(paramsOf(item), start.values)
        if (resolved is Resolved.Missing) {
            val from = start.parentRun?.runtimeLabel
            throw ItemFailure(if (from != null) resolved.reason.replace(Regex("the triggering run$"), Regex.escapeReplacement(from)) else resolved.reason)
        }
        val values = (resolved as Resolved.Ok).values
        val spec = item.specJson ?: throw ItemFailure("This schedule item has no workflow")
        validateStartingParams(spec, values)
        spec to values
    } catch (e: ItemFailure) {
        record(ItemRunStatus.FAILED_TO_START, null, null, e.message)
        return ItemRunStatus.FAILED_TO_START
    }
    // The run and its item-run row commit or roll back together (S4): a run with no item-run row
    // would never be seen to end.
    val run = engine.createRun(ready.first, ready.second, itemRunId, start.label)
    record(ItemRunStatus.STARTED, run.instanceId, run.runtimeLabel, null)
    return ItemRunStatus.STARTED
}

/**
 * Records one slot: its occurrence, one item run per start-list item, and the `slot_fired` event.
 * The caller advances `nextFireAt`. An occurrence that already exists throws [DuplicateKeyException]
 * `schedule_occurrence_slot_uq`, and any error other than one item's own rolls back the caller's
 * transaction.
 */
fun ScheduleTx.fireOneSlot(engine: ScheduleEngine, runtime: RuntimeScheduleRow, slot: Slot, origin: String, now: Long) {
    val occurrenceId = UUID.randomUUID().toString()
    insertOccurrence(OccurrenceRow(occurrenceId, runtime.id, slot.number, slot.ms(), now, origin, null))

    val items = runtimeItems(runtime.id).filter { it.parentItemId == null }
    val label = scheduleLabel(runtime.label, slot.number)
    val zone = zoneOf(runtime)
    var started = 0
    var failed = 0
    var skipped = 0
    for (item in items) {
        if (item.disabled) {
            insertItemRun(ItemRunRow(
                id = UUID.randomUUID().toString(), occurrenceId = occurrenceId, itemId = item.id, parentRunId = null,
                workflowInstanceId = null, runtimeLabel = null, status = ItemRunStatus.SKIPPED_DISABLED, finalState = null,
                triggerValues = null, detail = null, acknowledgedAt = null, createdAt = now, finishedAt = null, lostSeenAt = null,
            ))
            skipped++
            continue
        }
        val outcome = startScheduleItem(engine, ItemStart(occurrenceId, item, label, ResolveContext(slot, zone, null), now))
        if (outcome == ItemRunStatus.STARTED) started++ else failed++
    }

    appendSystemEvent(runtime.id, "slot_fired", now, buildJsonObject {
        put("number", slot.number)
        put("scheduledAt", isoMillis(slot.ms()))
        put("origin", origin)
        put("started", started)
        put("failed", failed)
        put("skipped", skipped)
    })
}

/** §6.4: the whole window up to now waits for a person's decision; only later slots go on. */
private fun ScheduleTx.recordMissedWindow(row: RuntimeScheduleRow, slot: Slot, now: Long) {
    val next = nextOccurrence(recurrenceOf(row), zoneOf(row), Instant.ofEpochMilli(now))
    updateRuntime(row.copy(missedFrom = row.missedFrom ?: slot.ms(), missedTo = now, nextFireAt = next?.ms()))
    appendSystemEvent(row.id, "slots_missed", now, buildJsonObject {
        put("from", isoMillis(slot.ms()))
        put("to", isoMillis(now))
    })
}

/** The slot already has an occurrence, so firing it can never succeed: move past it. */
fun ScheduleStore.advancePastRecordedSlot(seen: RuntimeScheduleRow, slot: Slot, now: Long) {
    transaction {
        val row = runtime(seen.id)
        // Paused, or already moved on: nothing to do here.
        if (row?.status != RuntimeScheduleStatus.ACTIVE || row.nextFireAt != seen.nextFireAt) return@transaction
        val next = nextOccurrence(recurrenceOf(row), zoneOf(row), slot.at)
        updateRuntime(row.copy(nextFireAt = next?.ms()))
        appendSystemEvent(row.id, "slot_already_recorded", now, buildJsonObject {
            put("number", slot.number)
            put("scheduledAt", isoMillis(slot.ms()))
        })
    }
}

private enum class Outcome { GONE, FIRED, NO_FIRE }

/**
 * Starts what is due, at most one slot per Runtime and 20 Runtimes per call; a Runtime further
 * behind takes its next slot on the next tick. A Runtime that throws is logged and does not use up
 * the 20, so a few broken rows cannot hold the healthy ones back; 100 attempts is the limit for one
 * call either way. Returns the slots fired.
 */
fun TickContext.fireDueSlots(now: Long): Int {
    // Single writer (S4): the due rows cannot change under this call, so one read replaces the
    // reference's per-attempt `FOR UPDATE SKIP LOCKED` query with its `tried` exclusion.
    val due = store.read { dueRuntimes(now, MAX_ATTEMPTS_PER_CALL) }
    var rows = 0
    var fired = 0
    for (candidate in due) {
        if (rows >= MAX_ROWS_PER_CALL) break
        var seenRow: RuntimeScheduleRow? = null
        var seenSlot: Slot? = null
        try {
            val outcome = store.transaction {
                // The status re-check inside the unit: a Pause or Cancel since the read means no fire.
                val row = runtime(candidate.id)
                    ?.takeIf { it.status == RuntimeScheduleStatus.ACTIVE && it.nextFireAt != null && it.nextFireAt <= now }
                    ?: return@transaction Outcome.GONE
                seenRow = row
                val recurrence = recurrenceOf(row)
                val zone = zoneOf(row)

                // The first slot at or after next_fire_at; normally next_fire_at itself.
                val slot = nextOccurrence(recurrence, zone, Instant.ofEpochMilli(row.nextFireAt!! - 1))
                if (slot == null || slot.ms() > now) {
                    updateRuntime(row.copy(nextFireAt = slot?.ms()))
                    appendSystemEvent(row.id, "next_fire_realigned", now, buildJsonObject {
                        put("from", isoMillis(row.nextFireAt))
                        if (slot != null) put("to", isoMillis(slot.ms())) else put("to", JsonNull)
                    })
                    return@transaction Outcome.NO_FIRE
                }
                seenSlot = slot

                val lateMs = now - slot.ms()
                if (lateMs > lateTolerance()) {
                    recordMissedWindow(row, slot, now)
                    return@transaction Outcome.NO_FIRE
                }
                fireOneSlot(engine, row, slot, if (lateMs > ON_TIME_WITHIN_MS) OccurrenceOrigin.LATE else OccurrenceOrigin.ON_TIME, now)
                val next = nextOccurrence(recurrence, zone, slot.at)
                updateRuntime(row.copy(nextFireAt = next?.ms()))
                Outcome.FIRED
            }
            if (outcome == Outcome.GONE) continue
            rows++
            if (outcome == Outcome.FIRED) fired++
        } catch (err: Exception) {
            val row = seenRow ?: candidate
            try {
                val slot = seenSlot
                if (slot != null && err is DuplicateKeyException && err.key == SLOT_ALREADY_RECORDED) {
                    store.advancePastRecordedSlot(row, slot, now)
                } else {
                    log.logOnce(row.id, reasonOf(err))
                }
            } catch (again: Exception) {
                log.logOnce(row.id, reasonOf(again))
            }
        }
    }
    return fired
}
