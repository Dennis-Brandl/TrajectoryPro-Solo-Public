package com.trajectorypro.solo.scheduling.tick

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
import com.trajectorypro.solo.scheduling.ports.ScheduleRunEnding
import com.trajectorypro.solo.scheduling.ports.ZoneProvider
import com.trajectorypro.solo.scheduling.store.InMemoryScheduleStore
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The chain suite's `setup()` (chain.test.ts): workflows named [WORKFLOWS] in a [FakeCatalog] (S1),
 * run on a real engine whose endings the test sets ([EndingEngine]), behind a [FlakyEngine] and a
 * [FaultyStore] for fault injection. The phone zone is [phoneZone] (UTC unless a test moves it).
 */
internal class TickFixture(adapter: EngineAdapter = EngineAdapter()) {
    val memory = InMemoryScheduleStore()
    val store = FaultyStore(memory)
    val catalog = FakeCatalog()
    val endings = EndingEngine(adapter)
    val engine = FlakyEngine(endings)
    val adapter get() = endings.adapter
    val logs = ArrayList<String>()
    private val onceLog = OnceLog { logs += it }
    var phoneZone: ZoneId = ZoneOffset.UTC

    /** One for the whole test, as the app keeps one: its log memory is what makes "once". */
    val ctx = TickContext(store, engine, ZoneProvider { phoneZone }, 15 * MINUTE, onceLog)

    init {
        for ((i, name) in WORKFLOWS.withIndex()) addWorkflow(i + 1L, name, EngineAdapter.passThroughSpec(oidOf(name), params = PARAMS, outputs = mapOf("Yield" to "Yield", "Result" to "Result")))
    }

    fun addWorkflow(libraryId: Long, name: String, spec: JsonObject, outputs: List<String> = listOf("Yield", "Result")) = catalog.add(CatalogWorkflow(
        libraryMasterId = libraryId, oid = "wf-${oidOf(name)}", name = name, version = "1.0.0", state = "Effective",
        spec = spec, needsV2 = false, startingParams = PARAMS.map { CatalogParam(it, "", isProperty = false) },
        outputs = outputs,
    ))

    private var n = 0

    /** Enables a new Master with [items] (a JSON array) at [ENABLED_AT], reading times in [zone]. */
    fun enable(recurrence: String = ONCE, items: String = TREE, zone: ZoneId = phoneZone, now: Long = ENABLED_AT): String {
        val json = """{"name":"Sched ${++n}","recurrence":$recurrence,"items":$items}"""
        val def = when (val r = parseScheduleDefinition(Json.parseToJsonElement(json))) {
            is DefinitionParse.Ok -> r.value
            is DefinitionParse.Invalid -> error("bad test body: ${r.problems}")
        }
        return memory.transaction {
            val m = createMasterSchedule(def, ScheduleActor.System, null, now)
            enableMasterSchedule(m.id, catalog, zone, ScheduleActor.System, now).id
        }
    }

    fun fire(now: Long = at("08:00")) = ctx.fireDueSlots(now)
    fun process(now: Long = NOW) = ctx.processEndedRuns(now)

    fun rowOf(id: String): RuntimeScheduleRow = memory.read { runtime(id)!! }
    fun setRuntime(id: String, f: (RuntimeScheduleRow) -> RuntimeScheduleRow) = memory.transaction { updateRuntime(f(runtime(id)!!)) }
    fun itemsOf(id: String): List<RuntimeItemRow> = memory.read { runtimeItems(id) }
    fun itemNamed(id: String, name: String) = itemsOf(id).single { it.masterName == name }
    fun setDisabled(id: String, name: String) = memory.transaction { updateRuntimeItem(itemNamed(id, name).copy(disabled = true)) }
    fun setItemRun(row: ItemRunRow) = memory.transaction { updateItemRun(row) }
    fun occurrences(id: String): List<OccurrenceRow> = memory.read { occurrences(id, Int.MAX_VALUE) }.sortedBy { it.scheduledAt }
    fun events(id: String): List<ScheduleEventRow> = memory.read { events(id, Int.MAX_VALUE) }.reversed()

    /** The item runs of one Runtime (of its first occurrence unless told otherwise), by workflow name. */
    fun runs(id: String, occurrenceIndex: Int = 0): Map<String, ItemRunRow> {
        val occ = occurrences(id)[occurrenceIndex]
        val items = itemsOf(id)
        return memory.read { itemRunsOfOccurrence(occ.id) }.associateBy { r -> items.single { it.id == r.itemId }.masterName }
    }

    fun statuses(id: String, occurrenceIndex: Int = 0): Map<String, String> = runs(id, occurrenceIndex).mapValues { it.value.status }

    fun instanceOf(run: ItemRunRow): InstanceRow = adapter.engine.instance(run.workflowInstanceId!!)!!
    fun paramsOf(run: ItemRunRow): Map<String, String> =
        instanceOf(run).startingParams?.mapValues { (it.value as JsonPrimitive).content } ?: emptyMap()

    fun instanceCount(): Int = adapter.store.read { instancesByStatus(InstanceStatus.ALL) }.size

    /** What settleTerminal leaves behind: the history row is the proof of an ending. */
    fun endRun(run: ItemRunRow, finalState: String, outputs: Map<String, String> = emptyMap(), finishedAt: Long = NOW): ScheduleRunEnding =
        endings.end(run.workflowInstanceId!!, finalState, outputs, finishedAt)

    companion object {
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        val ENABLED_AT: Long = Instant.parse("2026-11-08T12:00:00Z").toEpochMilli()
        fun at(hhmm: String, day: String = "09"): Long = Instant.parse("2026-11-${day}T$hhmm:00Z").toEpochMilli()
        val NOW = at("12:00")

        val WORKFLOWS = listOf("Blend Batch", "Move Material", "Lab Test", "Release Batch", "Clean Equipment")
        val PARAMS = listOf("BatchId", "Size", "Yield", "LabResult", "Reason")
        fun oidOf(name: String) = name.replace(' ', '-')
        fun wf(name: String) = """{"oid":"wf-${oidOf(name)}","name":"$name"}"""

        const val ONCE = """{"type":"once","at":"2026-11-09T08:00"}"""
        const val HOURLY = """{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-09T08:00"}"""
        const val ALL_ENDINGS = """["completed","stopped","aborted","errored"]"""

        // The tree of spec §8.4.
        val TREE = """[{"workflow":${wf("Blend Batch")},"params":{"BatchId":{"value":"B-88123"},"Size":{"value":"2500"}},"chain":[
            {"workflow":${wf("Move Material")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.input","name":"BatchId"}}},
            {"workflow":${wf("Lab Test")},"triggerOn":["completed"],"params":{
                "BatchId":{"from":"trigger.input","name":"BatchId"},
                "Yield":{"from":"trigger.output","name":"Yield","fallback":"unknown"}},
             "chain":[{"workflow":${wf("Release Batch")},"triggerOn":["completed"],"params":{"LabResult":{"from":"trigger.output","name":"Result"}}}]},
            {"workflow":${wf("Clean Equipment")},"triggerOn":$ALL_ENDINGS,"params":{"Reason":{"value":"Post-batch clean"}}}
        ]}]"""

        val NO_FALLBACK = """[{"workflow":${wf("Blend Batch")},"chain":[
            {"workflow":${wf("Lab Test")},"triggerOn":["completed"],"params":{"Yield":{"from":"trigger.output","name":"Yield"}},
             "chain":[{"workflow":${wf("Release Batch")},"triggerOn":$ALL_ENDINGS}]},
            {"workflow":${wf("Move Material")},"triggerOn":["completed"]}
        ]}]"""
    }
}
