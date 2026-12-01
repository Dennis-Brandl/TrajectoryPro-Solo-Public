package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.engine.core.InstanceStatus
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.scheduling.EngineAdapter
import com.trajectorypro.solo.scheduling.FakeCatalog
import com.trajectorypro.solo.scheduling.definition.DefinitionParse
import com.trajectorypro.solo.scheduling.definition.ResolveContext
import com.trajectorypro.solo.scheduling.definition.parseScheduleDefinition
import com.trajectorypro.solo.scheduling.enable.enableMasterSchedule
import com.trajectorypro.solo.scheduling.masters.createMasterSchedule
import com.trajectorypro.solo.scheduling.ports.CatalogParam
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.ports.ScheduleEngine
import com.trajectorypro.solo.scheduling.ports.ZoneProvider
import com.trajectorypro.solo.scheduling.recurrence.Slot
import com.trajectorypro.solo.scheduling.store.InMemoryScheduleStore
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleStore
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of mission-control-db/src/scheduling/fire.test.ts (35 tests, 39 cases), test by test with the reference
 * names. Workflows A, B, C come from a [FakeCatalog] (S1) and run on a real engine ([EngineAdapter]);
 * the zone is UTC, as the reference's work center.
 *
 * Adapted, moved or dropped (SCHEDULING_CONFORMANCE.md, T6-1 .. T6-10):
 * - `the tolerance comes from the system setting` uses the [TickContext] tolerance (T6-2);
 *   `the tolerance setting defaults to 15 ...` is dropped (the setting is the app's, T6-2).
 * - `runScheduleTick reports the slots fired` moves to Task 7 (`TickTest`).
 * - `fireOneSlot locks the workflows ...` and `lockItemWorkflows takes share locks ...` are dropped:
 *   single writer, no row locks (T6-3).
 * - `a transient %s from an item rolls back the whole slot ...` and `any other database error from an
 *   item stays that item's failed_to_start` become one test: under S4 any exception from `createRun`
 *   rolls the whole slot back (T6-4).
 * - `the start list is not held back ...` checks S5's order (shared `queuedAt`, ascending
 *   `runtimeNumber`) instead of distinct `clock_timestamp()` stamps (T6-5).
 * - `an exception outside the items rolls back the whole slot ...` cannot assert the engine run is
 *   gone: the in-memory engine store is not in the schedule transaction (T6-6; device proof in Task 10).
 * - `an item with no workflow row` is an item with no frozen spec (T6-7).
 */
internal class FireTest {
    private val store = InMemoryScheduleStore()
    private val catalog = FakeCatalog()
    private val adapter = EngineAdapter()
    private val logs = ArrayList<String>()
    /** One for the whole test, as the app keeps one TickContext: its memory is what makes "once". */
    private val onceLog = OnceLog { logs += it }
    private val utc = ZoneOffset.UTC

    private fun ctx(
        tolerance: Long = 15 * MINUTE,
        s: ScheduleStore = store,
        engine: ScheduleEngine = adapter,
    ) = TickContext(s, engine, ZoneProvider { utc }, tolerance, onceLog)

    private fun fire(now: Long, tolerance: Long = 15 * MINUTE) = ctx(tolerance).fireDueSlots(now)

    init {
        for ((i, name) in listOf("A", "B", "C").withIndex()) {
            catalog.add(CatalogWorkflow(
                libraryMasterId = i + 1L, oid = "wf-$name", name = name, version = "1.0.0", state = "Effective",
                spec = EngineAdapter.passThroughSpec(name, params = listOf("BatchId", "Day", "Num")),
                needsV2 = false,
                startingParams = listOf("BatchId", "Day", "Num").map { CatalogParam(it, "", isProperty = false) },
                outputs = emptyList(),
            ))
        }
    }

    private var n = 0

    private fun item(name: String, params: String? = null) =
        """{"workflow":{"oid":"wf-$name","name":"$name"}${if (params != null) ""","params":$params""" else ""}}"""

    private val ABC = "[${item("A")},${item("B")},${item("C")}]"
    private val ONLY_A = "[${item("A")}]"

    private fun enable(recurrence: String = DAILY, items: String = ABC): String {
        val json = """{"name":"Sched ${++n}","recurrence":$recurrence,"items":$items}"""
        val def = when (val r = parseScheduleDefinition(Json.parseToJsonElement(json))) {
            is DefinitionParse.Ok -> r.value
            is DefinitionParse.Invalid -> error("bad test body: ${r.problems}")
        }
        return store.transaction {
            val m = createMasterSchedule(def, ScheduleActor.System, null, ENABLED_AT)
            enableMasterSchedule(m.id, catalog, utc, ScheduleActor.System, ENABLED_AT).id
        }
    }

    private fun rowOf(id: String): RuntimeScheduleRow = store.read { runtime(id)!! }
    private fun update(id: String, f: (RuntimeScheduleRow) -> RuntimeScheduleRow) =
        store.transaction { updateRuntime(f(runtime(id)!!)) }
    private fun itemsOf(id: String) = store.read { runtimeItems(id) }
    private fun occurrences(id: String): List<OccurrenceRow> = store.read { occurrences(id, Int.MAX_VALUE) }.sortedBy { it.scheduledAt }
    private fun events(id: String): List<ScheduleEventRow> = store.read { events(id, Int.MAX_VALUE) }.reversed()

    /** Item runs of one occurrence, in the order of the start list. */
    private fun runsOf(occurrenceId: String, id: String): List<ItemRunRow> {
        val runs = store.read { itemRunsOfOccurrence(occurrenceId) }
        return itemsOf(id).flatMap { i -> runs.filter { it.itemId == i.id } }
    }

    private fun instances(): List<InstanceRow> = adapter.store.read {
        instancesByStatus(setOf(InstanceStatus.PENDING, InstanceStatus.QUEUED, InstanceStatus.RUNNING) + InstanceStatus.TERMINAL)
    }.sortedBy { it.runtimeNumber }

    private fun setItemParams(itemId: String, params: String) = store.transaction {
        updateRuntimeItem(runtimeItem(itemId)!!.copy(params = Json.parseToJsonElement(params).jsonObject))
    }

    private fun detail(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
        for ((k, v) in pairs) when (v) {
            null -> put(k, JsonNull)
            is Int -> put(k, v)
            is String -> put(k, v)
            else -> error("detail value $v")
        }
    }

    private fun assertDetailContains(expected: JsonObject, actual: JsonObject?) {
        assertNotNull(actual)
        for ((k, v) in expected) assertEquals(v, actual!![k], "detail.$k")
    }

    // ------------------------------------------------------------------ reference tests

    @Test
    fun `a due slot creates one occurrence and runs in list order, advances next_fire_at, and fires only once`() {
        val id = enable()
        val now = at("08:00") + 3 * SECOND

        assertEquals(1, fire(now))

        val occ = occurrences(id)
        assertEquals(1, occ.size)
        assertEquals(9, occ[0].number)
        assertEquals(at("08:00"), occ[0].scheduledAt)
        assertEquals("on_time", occ[0].origin)
        assertNotNull(occ[0].firedAt)

        val live = instances()
        assertEquals(listOf("A", "B", "C"), live.map { it.masterName })
        for (i in live) {
            assertEquals("queued", i.status)
            assertEquals("schedule", i.triggeredBy)
            assertEquals("RS-1 / occurrence 9", i.scheduleLabel)
        }
        val runs = runsOf(occ[0].id, id)
        assertEquals(listOf("started", "started", "started"), runs.map { it.status })
        for ((k, r) in runs.withIndex()) {
            assertEquals(live[k].id, r.workflowInstanceId)
            assertEquals(live[k].runtimeLabel, r.runtimeLabel)
            assertEquals(r.id, live[k].scheduleItemRunId)
            UUID.fromString(r.id)
        }

        assertEquals(at("08:00", "10"), rowOf(id).nextFireAt)
        val audit = events(id).filter { it.action == "slot_fired" }
        assertEquals(1, audit.size)
        assertEquals("system", audit[0].actorKind)
        assertEquals(
            detail("number" to 9, "scheduledAt" to iso(at("08:00")), "origin" to "on_time", "started" to 3, "failed" to 0, "skipped" to 0),
            audit[0].detail,
        )

        assertEquals(0, fire(now + 5 * SECOND))
        assertEquals(1, occurrences(id).size)
        assertEquals(3, instances().size)
    }

    @Test
    fun `a slot not yet due fires nothing`() {
        val id = enable()
        assertEquals(0, fire(at("08:00") - SECOND))
        assertEquals(0, occurrences(id).size)
        assertEquals(at("08:00"), rowOf(id).nextFireAt)
    }

    @ParameterizedTest(name = "a {0} Runtime fires nothing and next_fire_at stays put")
    @ValueSource(strings = ["paused", "cancelled"])
    fun `a status Runtime fires nothing and next_fire_at stays put`(status: String) {
        val id = enable()
        update(id) { it.copy(status = status) }
        assertEquals(0, fire(at("08:00") + 3 * SECOND))
        assertEquals(0, occurrences(id).size)
        assertEquals(0, instances().size)
        assertEquals(at("08:00"), rowOf(id).nextFireAt)
    }

    @Test
    fun `an active Runtime with no next_fire_at fires nothing and is not finished here`() {
        val id = enable(ONCE)
        assertEquals(1, fire(at("08:00") + 3 * SECOND))
        val after = rowOf(id)
        assertNull(after.nextFireAt)
        assertEquals("active", after.status)

        assertEquals(0, fire(at("08:00") + 60 * MINUTE))
        assertEquals(1, occurrences(id).size)
        assertEquals("active", rowOf(id).status)
    }

    @Test
    fun `a disabled start-list item records skipped_disabled and starts no run`() {
        val id = enable()
        val items = itemsOf(id)
        store.transaction { updateRuntimeItem(items[1].copy(disabled = true)) }

        assertEquals(1, fire(at("08:00")))

        val occ = occurrences(id).single()
        val runs = runsOf(occ.id, id)
        assertEquals(listOf("started", "skipped_disabled", "started"), runs.map { it.status })
        assertNull(runs[1].workflowInstanceId)
        assertEquals(listOf("A", "C"), instances().map { it.masterName })
        assertDetailContains(detail("started" to 2, "skipped" to 1, "failed" to 0), events(id).first { it.action == "slot_fired" }.detail)
    }

    @Test
    fun `an item failing validation records failed_to_start with the reason, the others still start`() {
        // Reference name: "... with the reason; the others still start" (`;` is not legal in a JVM method name).
        val id = enable()
        val items = itemsOf(id)
        setItemParams(items[1].id, """{"Nope":{"value":"x"}}""")

        assertEquals(1, fire(at("08:00")))

        val occ = occurrences(id).single()
        val runs = runsOf(occ.id, id)
        assertEquals(listOf("started", "failed_to_start", "started"), runs.map { it.status })
        assertEquals("unknown parameter: Nope", runs[1].detail)
        assertNull(runs[1].workflowInstanceId)
        // Decided before createRun (S4): no orphan run, and no row points at the failed item run.
        val live = instances()
        assertEquals(listOf("A", "C"), live.map { it.masterName })
        assertFalse(live.any { it.scheduleItemRunId == runs[1].id })
        assertDetailContains(detail("started" to 2, "failed" to 1), events(id).first { it.action == "slot_fired" }.detail)
    }

    @Test
    fun `a value that cannot be resolved records failed_to_start with the reason`() {
        val id = enable()
        val items = itemsOf(id)
        setItemParams(items[0].id, """{"BatchId":{"from":"trigger.output","name":"Yield"}}""")

        assertEquals(1, fire(at("08:00")))

        val occ = occurrences(id).single()
        val runs = runsOf(occ.id, id)
        assertEquals(listOf("failed_to_start", "started", "started"), runs.map { it.status })
        assertEquals("Yield has no value from the triggering run", runs[0].detail)
        assertEquals(listOf("B", "C"), instances().map { it.masterName })
    }

    @Test
    fun `an item with no workflow row records failed_to_start, the others still start`() {
        // T6-7: Solo's item has no workflow when its frozen spec is gone (specJson null).
        val id = enable()
        val items = itemsOf(id)
        store.transaction { updateRuntimeItem(items[2].copy(specJson = null)) }

        assertEquals(1, fire(at("08:00")))

        val occ = occurrences(id).single()
        val runs = runsOf(occ.id, id)
        assertEquals(listOf("started", "started", "failed_to_start"), runs.map { it.status })
        assertEquals("This schedule item has no workflow", runs[2].detail)
    }

    @Test
    fun `the start list is not held back by earlier runs still going`() {
        enable()
        assertEquals(1, fire(at("08:00")))
        // All three are live together: no item waits for the one before it to end.
        val live = instances()
        assertEquals(listOf("queued", "queued", "queued"), live.map { it.status })
        // S5 (T6-5): one unit shares queuedAt, and runtimeNumber follows the start list.
        assertEquals(1, live.map { it.queuedAt }.toSet().size)
        assertEquals(listOf("A", "B", "C"), live.sortedBy { it.runtimeNumber }.map { it.masterName })
        assertEquals(live.map { it.runtimeNumber }.sorted().distinct(), live.map { it.runtimeNumber })
    }

    @Test
    fun `the 09h00 slot fires while the 08h00 run is running`() {
        // Reference name: "the 09:00 slot fires while the 08:00 run is running" (`:` is not legal in a JVM method name).
        val id = enable(HOURLY, ONLY_A)
        assertEquals(1, fire(at("08:00")))
        adapter.store.transaction { for (i in instancesByStatus(setOf("queued"))) updateInstance(i.copy(status = "running")) }

        assertEquals(1, fire(at("09:00")))

        assertEquals(listOf(1, 2), occurrences(id).map { it.number })
        assertEquals(listOf("queued", "running"), instances().map { it.status }.sorted())
    }

    @Test
    @DisplayName("late within tolerance fires with origin late; a normal tick delay stays on_time")
    fun lateWithinToleranceFiresWithOriginLateANormalTickDelayStaysOnTime() {
        val id = enable(HOURLY, ONLY_A)
        assertEquals(1, fire(at("08:00") + 60 * SECOND))
        assertEquals(1, fire(at("09:00") + 10 * MINUTE))
        assertEquals(1, fire(at("10:00") + 15 * MINUTE))
        assertEquals(listOf(1 to "on_time", 2 to "late", 3 to "late"), occurrences(id).map { it.number to it.origin })
        val after = rowOf(id)
        assertNull(after.missedFrom)
        assertNull(after.missedTo)
    }

    @Test
    @DisplayName("late beyond tolerance: no occurrence, window set, next_fire_at past now, and the next due slot still fires")
    fun lateBeyondToleranceNoOccurrenceWindowSetNextFireAtPastNowAndTheNextDueSlotStillFires() {
        val id = enable(HOURLY, ONLY_A)
        val now = at("08:00") + 20 * MINUTE

        assertEquals(0, fire(now))

        assertEquals(0, occurrences(id).size)
        assertEquals(0, instances().size)
        val after = rowOf(id)
        assertEquals(at("08:00"), after.missedFrom)
        assertEquals(now, after.missedTo)
        assertEquals(at("09:00"), after.nextFireAt)
        assertEquals("active", after.status)
        val audit = events(id).first { it.action == "slots_missed" }
        assertEquals("system", audit.actorKind)
        assertEquals(detail("from" to iso(at("08:00")), "to" to iso(now)), audit.detail)

        assertEquals(1, fire(at("09:00")))
        assertEquals(listOf(2 to "on_time"), occurrences(id).map { it.number to it.origin })
        val fired = rowOf(id)
        assertEquals(at("08:00"), fired.missedFrom)
        assertEquals(now, fired.missedTo)
        assertEquals(at("10:00"), fired.nextFireAt)
    }

    @Test
    fun `the window takes every slot up to now`() {
        val id = enable(HOURLY, ONLY_A)
        // 08:00 is too late. 09:00 and 10:00 are in the window too, though 10:00 is only 5 minutes old.
        val now = at("10:00") + 5 * MINUTE
        assertEquals(0, fire(now))
        assertEquals(0, occurrences(id).size)
        val after = rowOf(id)
        assertEquals(at("08:00"), after.missedFrom)
        assertEquals(now, after.missedTo)
        assertEquals(at("11:00"), after.nextFireAt)
    }

    @Test
    @DisplayName("one second past tolerance misses the last slot: next_fire_at null, the window waiting for a decision")
    fun oneSecondPastToleranceMissesTheLastSlotNextFireAtNullTheWindowWaitingForADecision() {
        val id = enable(ONCE)
        assertEquals(0, fire(at("08:00") + 15 * MINUTE + SECOND))
        assertEquals(0, occurrences(id).size)
        val after = rowOf(id)
        assertNull(after.nextFireAt)
        assertEquals(at("08:00"), after.missedFrom)
        assertEquals("active", after.status)
    }

    @Test
    fun `a second outage before a decision extends missed_to and keeps missed_from`() {
        val id = enable(HOURLY, ONLY_A)
        fire(at("08:00") + 20 * MINUTE)
        assertEquals(1, fire(at("09:00")))

        val second = at("12:00") + 30 * MINUTE
        assertEquals(0, fire(second))

        val after = rowOf(id)
        assertEquals(at("08:00"), after.missedFrom)
        assertEquals(second, after.missedTo)
        assertEquals(at("13:00"), after.nextFireAt)
        // The slot that fired in between keeps its occurrence, so it is not counted as undecided.
        assertEquals(listOf(2), occurrences(id).map { it.number })
    }

    @Test
    fun `the tolerance comes from the system setting`() {
        // T6-2: the setting is the TickContext tolerance.
        val id = enable(HOURLY, ONLY_A)
        assertEquals(1, fire(at("08:00") + 20 * MINUTE, tolerance = 30 * MINUTE))
        assertEquals(listOf("late"), occurrences(id).map { it.origin })
    }

    @Test
    fun aToleranceChangedInSettingsReachesTheOneTickContextTheAppKeeps() {
        // Solo (Task 11): the app keeps one TickContext for its lifetime, so the setting is read at each fire.
        val id = enable(HOURLY, ONLY_A)
        var tolerance = 30 * MINUTE
        val kept = TickContext(store, adapter, ZoneProvider { utc }, { tolerance }, onceLog)
        tolerance = 5 * MINUTE
        assertEquals(0, kept.fireDueSlots(at("08:00") + 6 * MINUTE))
        assertEquals(at("08:00"), rowOf(id).missedFrom)
    }

    @Test
    fun `occurrence values reach starting_params`() {
        enable(DAILY, """[${item("A", """{"Num":{"from":"occurrence.number"},"Day":{"from":"occurrence.date"},"BatchId":{"template":"B-{occurrence.date}-{occurrence.number}"}}""")}]""")
        assertEquals(1, fire(at("08:00")))
        val run = instances().single()
        assertEquals(
            buildJsonObject { put("Num", "9"); put("Day", "2026-11-09"); put("BatchId", "B-2026-11-09-9") },
            run.startingParams,
        )
    }

    @Test
    fun `a slot already recorded does not leave next_fire_at stuck`() {
        val id = enable(HOURLY, ONLY_A)
        store.transaction {
            insertOccurrence(OccurrenceRow(UUID.randomUUID().toString(), id, 1, at("08:00"), null, "on_time", null))
        }

        assertEquals(0, fire(at("08:00")))

        assertEquals(1, occurrences(id).size)
        assertEquals(0, instances().size)
        assertEquals(at("09:00"), rowOf(id).nextFireAt)
        assertTrue(events(id).map { it.action }.contains("slot_already_recorded"))

        assertEquals(1, fire(at("09:00")))
        assertEquals(listOf(1, 2), occurrences(id).map { it.number })
    }

    @Test
    fun `an exception outside the items rolls back the whole slot, which stays due and fires on a later tick`() {
        val id = enable(HOURLY, ONLY_A)
        val faulty = FaultyStore(store)
        faulty.failEvent = { it.action == "slot_fired" }

        assertEquals(0, ctx(s = faulty).fireDueSlots(at("08:00")))

        // The audit is the slot's last write: everything before it was undone (schedule side; T6-6).
        assertEquals(0, occurrences(id).size)
        assertEquals(0, store.read { itemRunsOfRuntime(id, null) }.size)
        assertEquals(at("08:00"), rowOf(id).nextFireAt)
        assertEquals(1, logs.size)
        assertTrue(logs[0].contains(id))
        assertTrue(logs[0].contains("audit is down"))

        faulty.failEvent = null
        assertEquals(1, ctx(s = faulty).fireDueSlots(at("08:00") + 5 * SECOND))
        val occ = occurrences(id).single()
        val run = runsOf(occ.id, id).single()
        assertEquals("started", run.status)
        assertEquals(run.id, adapter.engine.instance(run.workflowInstanceId!!)!!.scheduleItemRunId)
        assertEquals(at("09:00"), rowOf(id).nextFireAt)
    }

    @Test
    fun `a bad Runtime does not stop the others, and is logged once per message`() {
        val bad = enable()
        val good = enable()
        // Moved a second earlier, so the bad one is always reached first.
        update(bad) { it.copy(timeZone = "Not/AZone", nextFireAt = at("08:00") - SECOND) }

        assertEquals(1, fire(at("08:00")))
        assertEquals(1, occurrences(good).size)
        assertEquals(0, occurrences(bad).size)
        assertEquals(at("08:00") - SECOND, rowOf(bad).nextFireAt)
        assertEquals(1, logs.size)
        assertTrue(logs[0].contains(bad))
        assertTrue(logs[0].contains("Not/AZone"))

        // Still bad on the next tick: still tried, not logged again.
        assertEquals(0, fire(at("08:00") + 5 * SECOND))
        assertEquals(1, logs.size)

        // A different message for the same id is logged.
        update(bad) { it.copy(timeZone = "Also/Bad") }
        fire(at("08:00") + 10 * SECOND)
        assertEquals(2, logs.size)
    }

    @Test
    fun `at most 20 rows fire in one call, the rest fire on the next`() {
        // Reference name: "at most 20 rows fire in one call; the rest fire on the next".
        repeat(21) { enable(DAILY, ONLY_A) }
        assertEquals(20, fire(at("08:00")))
        assertEquals(1, fire(at("08:00") + 5 * SECOND))
        assertEquals(0, fire(at("08:00") + 10 * SECOND))
    }

    @Test
    fun `Runtimes that throw do not use up the 20 rows`() {
        val bad = (0 until 20).map { enable(DAILY, ONLY_A) }
        val good = enable(DAILY, ONLY_A)
        for (id in bad) update(id) { it.copy(timeZone = "Not/AZone", nextFireAt = at("08:00") - SECOND) }
        assertEquals(1, fire(at("08:00")))
        assertEquals(1, occurrences(good).size)
    }

    @Test
    fun `one call fires one slot per Runtime, the next tick takes the next slot`() {
        // Reference name: "one call fires one slot per Runtime; the next tick takes the next slot".
        val id = enable("""{"type":"interval","every":1,"unit":"minutes","startAt":"2026-11-09T08:00"}""", ONLY_A)
        val now = at("08:00") + 2 * MINUTE
        assertEquals(1, fire(now))
        assertEquals(listOf(1), occurrences(id).map { it.number })
        assertEquals(1, fire(now))
        assertEquals(listOf(1, 2), occurrences(id).map { it.number })
    }

    @Test
    fun `next_fire_at off the pattern moves to the next slot without firing`() {
        val id = enable()
        update(id) { it.copy(nextFireAt = at("08:30")) }
        assertEquals(0, fire(at("08:31")))
        assertEquals(0, occurrences(id).size)
        assertEquals(at("08:00", "10"), rowOf(id).nextFireAt)
    }

    @Test
    fun `fireOneSlot records the given origin and leaves next_fire_at to the caller`() {
        val id = enable()
        val row = rowOf(id)
        store.transaction { fireOneSlot(adapter, row, Slot(Instant.ofEpochMilli(at("08:00", "08")), 8), "resume", at("08:00")) }
        val occ = occurrences(id)
        assertEquals(listOf(8 to "resume"), occ.map { it.number to it.origin })
        assertEquals(listOf("started", "started", "started"), runsOf(occ[0].id, id).map { it.status })
        assertEquals(row.nextFireAt, rowOf(id).nextFireAt)
    }

    @Test
    fun `an exception from createRun rolls back the whole slot, which fires once it clears`() {
        // T6-4: replaces `a transient %s from an item rolls back the whole slot ...` (40P01 / 40001 /
        // 55P03) and `any other database error from an item stays that item's failed_to_start`.
        val id = enable()
        val flaky = FlakyEngine(adapter)
        flaky.failWith = "raised on purpose"

        assertEquals(0, ctx(engine = flaky).fireDueSlots(at("08:00")))

        assertEquals(0, occurrences(id).size)
        assertEquals(0, store.read { itemRunsOfRuntime(id, null) }.size)
        assertEquals(at("08:00"), rowOf(id).nextFireAt)
        assertEquals(0, instances().size)
        assertEquals(1, logs.size)
        assertTrue(logs[0].contains("raised on purpose"))

        flaky.failWith = null
        assertEquals(1, ctx(engine = flaky).fireDueSlots(at("08:00") + 5 * SECOND))
        assertEquals(1, occurrences(id).size)
        assertEquals(3, instances().size)
    }

    @Test
    fun `moving next_fire_at back onto the pattern is audited with the old and new values`() {
        val id = enable()
        update(id) { it.copy(nextFireAt = at("08:30")) }
        fire(at("08:31"))
        val audit = events(id).filter { it.action == "next_fire_realigned" }
        assertEquals(1, audit.size)
        assertEquals("system", audit[0].actorKind)
        assertEquals(detail("from" to iso(at("08:30")), "to" to iso(at("08:00", "10"))), audit[0].detail)
    }

    @Test
    fun `next_fire_at past the last slot becomes null, audited`() {
        val id = enable(ONCE)
        update(id) { it.copy(nextFireAt = at("08:30")) }
        assertEquals(0, fire(at("08:31")))
        assertNull(rowOf(id).nextFireAt)
        assertEquals(0, occurrences(id).size)
        assertEquals(detail("from" to iso(at("08:30")), "to" to null), events(id).first { it.action == "next_fire_realigned" }.detail)
    }

    @Test
    fun `one call makes at most 100 attempts, however many rows are broken`() {
        store.transaction {
            for (i in 1..105) insertRuntime(RuntimeScheduleRow(
                id = UUID.randomUUID().toString(), masterScheduleId = null, runtimeNumber = i, label = "RS-$i",
                name = "Broken $i", recurrence = Json.parseToJsonElement(DAILY).jsonObject, timeZone = "Not/AZone",
                masterRevision = 1, status = "active", nextFireAt = at("08:00"), missedFrom = null, missedTo = null,
                catchupMode = null, catchupCursor = null, catchupTo = null, enabledAt = ENABLED_AT,
                pausedAt = null, endedAt = null, removedAt = null,
            ))
        }

        assertEquals(0, fire(at("08:00")))

        // Every id is distinct, so each attempt logs exactly one line.
        assertEquals(100, logs.size)
    }

    @ParameterizedTest(name = "advancing past a recorded slot changes nothing when the row was {0}")
    @ValueSource(strings = ["paused", "moved on"])
    fun `advancing past a recorded slot changes nothing when the row was how`(how: String) {
        val id = enable(HOURLY, ONLY_A)
        val seen = rowOf(id)
        update(id) { if (how == "paused") it.copy(status = "paused") else it.copy(nextFireAt = at("11:00")) }
        val before = rowOf(id)

        store.advancePastRecordedSlot(seen, Slot(Instant.ofEpochMilli(at("08:00")), 1), at("08:00"))

        assertEquals(before, rowOf(id))
        assertFalse(events(id).map { it.action }.contains("slot_already_recorded"))
    }

    // ------------------------------------------------------------------ Solo tests (plan, Task 6)

    /** Replaces the reference's "two tick loops" (row locks): sequential ticks, the unique key and advancePastRecordedSlot. */
    @Test
    fun aSecondTickForTheSameSlotStartsNothing() {
        val id = enable(HOURLY, ABC)
        assertEquals(1, fire(at("08:00")))
        assertEquals(0, fire(at("08:00")))
        assertEquals(1, occurrences(id).size)
        assertEquals(3, instances().size)

        // A stale next_fire_at pointing at the slot already recorded: the unique key refuses the
        // second occurrence, nothing starts, and the Runtime moves on past it.
        update(id) { it.copy(nextFireAt = at("08:00")) }
        assertEquals(0, fire(at("08:00") + SECOND))
        assertEquals(1, occurrences(id).size)
        assertEquals(3, instances().size)
        assertEquals(3, store.read { itemRunsOfRuntime(id, null) }.size)
        assertEquals(at("09:00"), rowOf(id).nextFireAt)
        assertEquals(1, events(id).count { it.action == "slot_already_recorded" })
        assertEquals(detail("number" to 1, "scheduledAt" to iso(at("08:00"))), events(id).first { it.action == "slot_already_recorded" }.detail)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun lateWithinToleranceFiresLate() {
        val id = enable(DAILY_0700, ONLY_A)
        assertEquals(1, fire(at("07:00") + 14 * MINUTE))
        assertEquals(listOf(9 to "late"), occurrences(id).map { it.number to it.origin })
        assertNull(rowOf(id).missedFrom)
    }

    @Test
    fun beyondToleranceIsAMissedWindow() {
        // T6-1: missedTo is the tick's now (07:16), as the reference code (`missedTo: now`).
        val id = enable(DAILY_0700, ONLY_A)
        val now = at("07:00") + 16 * MINUTE
        assertEquals(0, fire(now))
        assertEquals(0, occurrences(id).size)
        val after = rowOf(id)
        assertEquals(at("07:00"), after.missedFrom)
        assertEquals(now, after.missedTo)
        assertEquals(at("07:00", "10"), after.nextFireAt)
    }

    @Test
    fun oneFailedItemDoesNotStopTheOthers() {
        val id = enable()
        setItemParams(itemsOf(id)[1].id, """{"BatchId":{"from":"trigger.input","name":"Lot"}}""")
        assertEquals(1, fire(at("08:00")))
        val runs = runsOf(occurrences(id).single().id, id)
        assertEquals(listOf("started", "failed_to_start", "started"), runs.map { it.status })
        assertEquals("Lot has no value from the triggering run", runs[1].detail)
        assertEquals(listOf("A", "C"), instances().map { it.masterName })
    }

    @Test
    fun scheduleLabelNamesTheRuntimeAndTheOccurrence() {
        assertEquals("RS-12 / occurrence 7", scheduleLabel("RS-12", 7))
    }

    @Test
    fun aFixedValueOverTheLengthCapFailsToStart() {
        val id = enable()
        setItemParams(itemsOf(id)[0].id, """{"BatchId":{"value":"${"x".repeat(10_001)}"}}""")
        assertEquals(1, fire(at("08:00")))
        val runs = runsOf(occurrences(id).single().id, id)
        assertEquals("parameter BatchId exceeds length cap", runs[0].detail)
        assertEquals(listOf("failed_to_start", "started", "started"), runs.map { it.status })
    }

    @Test
    fun startScheduleItemRecordsOnAnExistingRunRow() {
        val id = enable()
        val item = itemsOf(id)[0]
        val occId = UUID.randomUUID().toString()
        val heldId = UUID.randomUUID().toString()
        val slot = Slot(Instant.ofEpochMilli(at("08:00")), 9)
        val outcome = store.transaction {
            insertOccurrence(OccurrenceRow(occId, id, 9, at("08:00"), at("08:00"), "on_time", null))
            insertItemRun(ItemRunRow(heldId, occId, item.id, null, null, null, "held", null, null, null, null, at("08:00"), null, null))
            startScheduleItem(adapter, ItemStart(occId, item, scheduleLabel("RS-1", 9), ResolveContext(slot, utc, null), now = at("08:00"), existingRunId = heldId))
        }
        assertEquals("started", outcome)
        val run = store.read { itemRunsOfOccurrence(occId) }.single()
        assertEquals(heldId, run.id)
        assertEquals("started", run.status)
        assertEquals(heldId, adapter.engine.instance(run.workflowInstanceId!!)!!.scheduleItemRunId)
    }

    companion object {
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        val ENABLED_AT: Long = Instant.parse("2026-11-08T12:00:00Z").toEpochMilli()

        fun at(hhmm: String, day: String = "09"): Long = Instant.parse("2026-11-${day}T$hhmm:00Z").toEpochMilli()
        fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString().let { if (it.length == 20) it.dropLast(1) + ".000Z" else it }

        // Slot numbers count from the range start: 2026-11-09 08:00 is the 9th daily slot.
        const val DAILY = """{"type":"daily","every":1,"times":["08:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""
        const val DAILY_0700 = """{"type":"daily","every":1,"times":["07:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""
        const val HOURLY = """{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-09T08:00"}"""
        const val ONCE = """{"type":"once","at":"2026-11-09T08:00"}"""

    }
}
