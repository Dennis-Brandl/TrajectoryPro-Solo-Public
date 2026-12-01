package com.trajectorypro.solo.scheduling.controls

import com.trajectorypro.solo.engine.core.InstanceStatus
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.scheduling.EngineAdapter
import com.trajectorypro.solo.scheduling.FakeCatalog
import com.trajectorypro.solo.scheduling.definition.DefinitionParse
import com.trajectorypro.solo.scheduling.definition.parseScheduleDefinition
import com.trajectorypro.solo.scheduling.enable.enableMasterSchedule
import com.trajectorypro.solo.scheduling.masters.createMasterSchedule
import com.trajectorypro.solo.scheduling.ports.CatalogParam
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.ports.ZoneProvider
import com.trajectorypro.solo.scheduling.store.InMemoryScheduleStore
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.tick.EndingEngine
import com.trajectorypro.solo.scheduling.tick.FaultyStore
import com.trajectorypro.solo.scheduling.tick.FlakyEngine
import com.trajectorypro.solo.scheduling.tick.OnceLog
import com.trajectorypro.solo.scheduling.tick.ScheduleTick
import com.trajectorypro.solo.scheduling.tick.TickContext
import com.trajectorypro.solo.scheduling.tick.fireDueSlots
import com.trajectorypro.solo.scheduling.tick.isoMillis
import com.trajectorypro.solo.scheduling.tick.runCatchup
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.assertThrows

/**
 * The reference's `setupSchedules()` (test/helpers/schedule-fixture.ts): an enabled hourly Runtime
 * Schedule in UTC on a real engine whose endings the test sets ([EndingEngine]), behind a
 * [FlakyEngine] and a [FaultyStore]. Time is whatever each call is told. Every control runs in its
 * own store transaction, as the app's engine-thread write does. The reference's `person` (an API
 * client named ERP) is the user `ERP` (S3).
 */
internal class ControlsFixture {
    val memory = InMemoryScheduleStore()
    val store = FaultyStore(memory)
    val catalog = FakeCatalog()
    val endings = EndingEngine(EngineAdapter())
    val engine = FlakyEngine(endings)
    val adapter get() = endings.adapter
    val logs = ArrayList<String>()
    val ctx = TickContext(store, engine, ZoneProvider { ZONE }, 15 * MINUTE, OnceLog { logs += it })
    private val ticker = ScheduleTick(ctx)

    init {
        for ((i, name) in WORKFLOWS.withIndex()) {
            catalog.add(CatalogWorkflow(
                libraryMasterId = i + 1L, oid = "wf-$name", name = name, version = "1.0.0", state = "Effective",
                spec = EngineAdapter.passThroughSpec("wf-$name", params = listOf("BatchId"), outputs = mapOf("Yield" to "Yield")),
                needsV2 = false, startingParams = listOf(CatalogParam("BatchId", "", isProperty = false)), outputs = listOf("Yield"),
            ))
        }
    }

    private var n = 0

    fun enable(recurrence: String = HOURLY, items: String = TREE): String {
        val json = """{"name":"Sched ${++n}","recurrence":$recurrence,"items":$items}"""
        val def = when (val r = parseScheduleDefinition(Json.parseToJsonElement(json))) {
            is DefinitionParse.Ok -> r.value
            is DefinitionParse.Invalid -> error("bad test body: ${r.problems}")
        }
        return store.transaction {
            val m = createMasterSchedule(def, PERSON, null, ENABLED_AT)
            enableMasterSchedule(m.id, catalog, ZONE, PERSON, ENABLED_AT).id
        }
    }

    fun tick(now: Long) = ticker.run(now)
    fun catchup(now: Long) = ctx.runCatchup(now)
    fun fireDue(now: Long) = ctx.fireDueSlots(now)

    // ---------------------------------------------------------------- the controls, one unit each

    fun preview(id: String, now: Long) = store.read { getResumePreview(id, ZONE, now) }
    fun pause(id: String, now: Long, actor: ScheduleActor = PERSON) = store.transaction { pauseRuntimeSchedule(id, actor, now) }
    fun resume(id: String, choice: ResumeChoice, now: Long, actor: ScheduleActor = PERSON) =
        store.transaction { resumeRuntimeSchedule(id, choice, ZONE, actor, now) }
    fun cancel(id: String, reason: String, now: Long, actor: ScheduleActor = PERSON) =
        store.transaction { cancelRuntimeSchedule(id, reason, actor, now) }
    fun remove(id: String, now: Long, actor: ScheduleActor = PERSON) = store.transaction { removeRuntimeSchedule(id, actor, now) }
    fun setDisabled(id: String, itemId: String, disabled: Boolean, now: Long, actor: ScheduleActor = PERSON) =
        store.transaction { setRuntimeItemDisabled(id, itemId, disabled, actor, now) }
    fun acknowledge(id: String, runIds: List<String>?, now: Long, actor: ScheduleActor = PERSON) =
        store.transaction { acknowledgeRuntimeItems(id, runIds, actor, now) }

    // ---------------------------------------------------------------- rows

    fun rowOf(id: String): RuntimeScheduleRow = memory.read { runtime(id)!! }
    fun setRuntime(id: String, f: (RuntimeScheduleRow) -> RuntimeScheduleRow) = memory.transaction { updateRuntime(f(runtime(id)!!)) }
    fun itemsOf(id: String): List<RuntimeItemRow> = memory.read { runtimeItems(id) }
    fun itemNamed(id: String, name: String) = itemsOf(id).single { it.masterName == name }
    fun occurrences(id: String): List<OccurrenceRow> = memory.read { occurrences(id, Int.MAX_VALUE) }.sortedBy { it.scheduledAt }
    fun slotTimes(id: String): List<String> = occurrences(id).map { isoMillis(it.scheduledAt) }
    fun setItemRun(row: ItemRunRow) = memory.transaction { updateItemRun(row) }
    fun insertItemRun(row: ItemRunRow) = memory.transaction { insertItemRun(row) }

    /** The reference's `rawDb.insert(scheduleOccurrence)`. */
    fun insertOccurrence(id: String, number: Int, scheduledAt: Long, origin: String = "on_time"): OccurrenceRow {
        val row = OccurrenceRow(UUID.randomUUID().toString(), id, number, scheduledAt, null, origin, null)
        memory.transaction { insertOccurrence(row) }
        return row
    }

    /** The item runs of one occurrence of a Runtime, by workflow name. */
    fun runs(id: String, occurrenceIndex: Int = 0): Map<String, ItemRunRow> {
        val occ = occurrences(id)[occurrenceIndex]
        val items = itemsOf(id)
        return memory.read { itemRunsOfOccurrence(occ.id) }.associateBy { r -> items.single { it.id == r.itemId }.masterName }
    }

    fun statuses(id: String, occurrenceIndex: Int = 0): Map<String, String> = runs(id, occurrenceIndex).mapValues { it.value.status }

    fun instanceOf(run: ItemRunRow): InstanceRow = adapter.engine.instance(run.workflowInstanceId!!)!!

    data class Queued(val name: String, val params: Map<String, String>, val status: String)

    /** Every run created, in the order it was queued (runtime number: one instant for all, S5). */
    fun queue(): List<Queued> {
        val itemNames = memory.read { runtimes().flatMap { runtimeItems(it.id) } }.associate { it.id to it.masterName }
        return adapter.store.read { instancesByStatus(InstanceStatus.ALL) }.sortedBy { it.runtimeNumber }.map { i ->
            val itemId = memory.read { itemRun(i.scheduleItemRunId!!)!!.itemId }
            Queued(itemNames.getValue(itemId), i.startingParams?.mapValues { (it.value as JsonPrimitive).content } ?: emptyMap(), i.status)
        }
    }

    fun batchIds(): List<String> = queue().map { it.params.getValue("BatchId") }

    /** What settleTerminal leaves behind: the history row is the proof of an ending. */
    fun endRun(run: ItemRunRow, finishedAt: Long, finalState: String = "completed") =
        endings.end(run.workflowInstanceId!!, finalState, emptyMap(), finishedAt)

    /** The Runtime's events with [action], oldest first. */
    fun events(id: String, action: String): List<ScheduleEventRow> = memory.read { events(id, Int.MAX_VALUE) }.reversed().filter { it.action == action }

    companion object {
        const val MINUTE = 60_000L
        val ZONE: ZoneId = ZoneOffset.UTC
        val PERSON = ScheduleActor.User("ERP")
        val ENABLED_AT: Long = Instant.parse("2026-11-08T12:00:00Z").toEpochMilli()
        const val NO_SUCH_ID = "00000000-0000-4000-8000-000000000000"
        fun at(hhmm: String, day: String = "09"): Long = Instant.parse("2026-11-${day}T$hhmm:00Z").toEpochMilli()
        fun iso(hhmm: String, day: String = "09") = isoMillis(at(hhmm, day))
        fun instant(s: String): Long = Instant.parse(s).toEpochMilli()

        val WORKFLOWS = listOf("Blend Batch", "Move Material", "Clean Equipment", "Lab Test")
        fun wf(name: String) = """{"oid":"wf-$name","name":"$name"}"""

        const val HOURLY = """{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-09T01:00"}"""
        fun hourlyEndAfter(n: Int) = """{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-09T01:00","range":{"endAfter":$n}}"""
        const val EVERY_MINUTE = """{"type":"interval","every":1,"unit":"minutes","startAt":"2026-11-09T01:00"}"""

        /** §9.3: Blend Batch, chained to Move Material and Clean Equipment. */
        val TREE = """[{"workflow":${wf("Blend Batch")},"params":{"BatchId":{"from":"occurrence.datetime"}},"chain":[
            {"workflow":${wf("Move Material")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.input","name":"BatchId"}}},
            {"workflow":${wf("Clean Equipment")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.input","name":"BatchId"}}}
        ]}]"""
        val BLEND_ONLY = """[{"workflow":${wf("Blend Batch")},"params":{"BatchId":{"from":"occurrence.datetime"}}}]"""

        fun choice(
            missed: MissedChoice? = null, start: Set<String> = emptySet(), skip: Set<String> = emptySet(), expected: Int? = null,
        ) = ResumeChoice(missed, start, skip, expected)

        val ALL = choice(MissedChoice.ALL)
        val LATEST = choice(MissedChoice.LATEST)
        val SKIP = choice(MissedChoice.SKIP)
        val NONE = choice()

        /** The refusal [block] throws. */
        fun refused(block: () -> Unit): ScheduleError = assertThrows<ScheduleError> { block() }
    }
}
