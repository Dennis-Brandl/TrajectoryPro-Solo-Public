package com.trajectorypro.solo.scheduling.enable

import com.trajectorypro.solo.scheduling.FakeCatalog
import com.trajectorypro.solo.scheduling.definition.DefinitionParse
import com.trajectorypro.solo.scheduling.definition.DefinitionProblem
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.parseScheduleDefinition
import com.trajectorypro.solo.scheduling.masters.MasterScheduleView
import com.trajectorypro.solo.scheduling.masters.createMasterSchedule
import com.trajectorypro.solo.scheduling.masters.replaceMasterSchedule
import com.trajectorypro.solo.scheduling.ports.CatalogParam
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.recurrence.RecurrenceParse
import com.trajectorypro.solo.scheduling.recurrence.nextOccurrence
import com.trajectorypro.solo.scheduling.recurrence.parseStoredRecurrence
import com.trajectorypro.solo.scheduling.store.InMemoryScheduleStore
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Port of mission-control-db/src/scheduling/enable.test.ts (22 tests), test by test with the
 * reference names. Workflows come from a [FakeCatalog] (S1: by lineage oid `oid-<name>`); the zone is
 * the `zone` argument (S2: the phone zone, America/Chicago here, as the reference's work center).
 *
 * Ported or adapted: see each test's comment. Not ported here (see SCHEDULING_CONFORMANCE.md, T5-9):
 * the read-model tests (`masterChanged ...`, `newerVersionAvailable ...`, `needsAttention ...`,
 * `listOccurrences ...`) are Task 9's; `deleteWorkflow refuses ...` is Task 11's library guard; the work
 * center tests (`effectiveTimeZone ...`, `deleteWorkCenter ...`, `workCenterDeleteImpact ...`) and
 * `replaceWorkflowEntry retains removed nodes ...` have no Solo counterpart; `a pinned future-dated
 * Effective version ...` (T5-3) has no Solo check.
 */
internal class EnableTest {
    private val store = InMemoryScheduleStore()
    private val catalog = FakeCatalog()
    private val una = ScheduleActor.User("Una")
    private val chicago: ZoneId = ZoneId.of("America/Chicago")
    private var nextLibraryId = 1L

    private val FUTURE = """{"type":"once","at":"2026-11-10T06:00"}"""
    private val DAILY = """{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""

    /** The reference's `spec()` starting parameters. */
    private fun params() = listOf(
        CatalogParam("BatchId", "", isProperty = false),
        CatalogParam("Size", "25", isProperty = false),
        CatalogParam("FromProp", "Some.Prop", isProperty = true),
    )

    private fun specOf(name: String, version: String, marker: String = "v1") = buildJsonObject {
        put("local_id", name); put("version", version); put("marker", marker)
    }

    /** The reference's `wf(name, version, state)`: one stored library version of lineage `oid-<name>`. */
    private fun wf(
        name: String,
        version: String = "1.0.0",
        state: String = "Effective",
        needsV2: Boolean = false,
        startingParams: List<CatalogParam> = params(),
    ): CatalogWorkflow = CatalogWorkflow(
        libraryMasterId = nextLibraryId++, oid = "oid-$name", name = name, version = version, state = state,
        spec = specOf(name, version), needsV2 = needsV2, startingParams = startingParams, outputs = listOf("Yield"),
    ).also { catalog.add(it) }

    private fun seedFlows() { wf("Blend Batch"); wf("Move"); wf("Lab"); wf("Inspect") }

    private fun ref(name: String, version: String? = null) =
        """{"oid":"oid-$name","name":"$name"${if (version != null) ""","version":"$version"""" else ""}}"""

    private fun parse(json: String): ScheduleDefinition =
        when (val r = parseScheduleDefinition(Json.parseToJsonElement(json))) {
            is DefinitionParse.Ok -> r.value
            is DefinitionParse.Invalid -> error("bad test body: ${r.problems}")
        }

    private fun def(name: String, recurrence: String, items: String) =
        parse("""{"name":"$name","recurrence":$recurrence,"items":$items}""")

    private val NIGHTLY_ITEMS = """[
        {"workflow":${ref("Blend Batch")},"params":{"BatchId":{"value":"B-1"}},"chain":[
          {"workflow":${ref("Move")},"triggerOn":["completed"]},
          {"workflow":${ref("Lab")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.input","name":"BatchId"},"Size":{"from":"trigger.output","name":"Yield"}}}
        ]},
        {"workflow":${ref("Inspect")}}
    ]"""

    private fun create(d: ScheduleDefinition): MasterScheduleView =
        store.transaction { createMasterSchedule(d, una, null, NOW) }

    /** The reference's `master(db, wcId, extra)`. */
    private fun master(name: String = "Nightly", recurrence: String = FUTURE, items: String = NIGHTLY_ITEMS) =
        create(def(name, recurrence, items))

    private fun enable(masterId: String, zone: ZoneId = chicago, now: Long = NOW): RuntimeScheduleRow =
        store.transaction { enableMasterSchedule(masterId, catalog, zone, una, now) }

    private fun preview(masterId: String, zone: ZoneId = chicago, now: Long = NOW): EnablePreview =
        store.read { previewEnable(masterId, catalog, zone, now) }

    private fun errOf(block: () -> Unit): ScheduleError = assertThrows<ScheduleError> { block() }

    private fun items(runtimeId: String): List<RuntimeItemRow> = store.read { runtimeItems(runtimeId) }

    /** Start-list items, then each one's chain, in position order. */
    private fun startList(runtimeId: String) = items(runtimeId).filter { it.parentItemId == null }.sortedBy { it.position }
    private fun chainOf(item: RuntimeItemRow) = items(item.runtimeId).filter { it.parentItemId == item.id }.sortedBy { it.position }

    private fun end(r: RuntimeScheduleRow, status: String) =
        store.transaction { updateRuntime(runtime(r.id)!!.copy(status = status, endedAt = NOW)) }

    private fun paths(e: ScheduleError) = e.problems.map { "${it.path}|${it.code}" }

    private fun v(s: String) = JsonObject(mapOf("value" to JsonPrimitive(s)))

    // ---------------------------------------------------------------- enable.test.ts

    /** Adapted: the view fields (`masterChanged`, `needsAttention`, the list) are Task 9's read models; the rows are checked. */
    @Test
    fun `enable creates RS-1 then RS-2 with the frozen tree, specs, zone and first fire`() {
        seedFlows()
        val m = master()
        val runtime = enable(m.id)
        assertEquals("RS-1", runtime.label)
        assertEquals(1, runtime.runtimeNumber)
        assertEquals("Nightly", runtime.name)
        assertEquals(RuntimeScheduleStatus.ACTIVE, runtime.status)
        assertEquals("America/Chicago", runtime.timeZone)
        assertEquals(m.id, runtime.masterScheduleId)
        assertEquals(m.revision, runtime.masterRevision)
        assertEquals(NOW, runtime.enabledAt)
        assertNull(runtime.missedFrom); assertNull(runtime.pausedAt); assertNull(runtime.endedAt)
        assertEquals(Instant.parse("2026-11-10T12:00:00Z").toEpochMilli(), runtime.nextFireAt) // 06:00 CST
        assertEquals(runtime, store.read { runtime(runtime.id) })

        val top = startList(runtime.id)
        assertEquals(listOf("Blend Batch", "Inspect"), top.map { it.masterName })
        assertEquals(listOf("Move", "Lab"), chainOf(top[0]).map { it.masterName })
        assertEquals(listOf(0, 1), chainOf(top[0]).map { it.position })
        assertEquals(listOf(listOf("completed"), listOf("completed")), chainOf(top[0]).map { it.triggerOn })
        assertNull(top[0].triggerOn)
        val first = top[0]
        assertEquals(false, first.disabled)
        assertEquals("1.0.0", first.masterVersion)
        assertEquals("Effective", first.masterState)
        assertEquals("oid-Blend Batch", first.masterOid)
        val rows = items(runtime.id)
        assertEquals(4, rows.size)
        assertTrue(rows.all { it.specJson != null })
        assertEquals(catalog.versions("oid-Blend Batch").single().libraryMasterId, first.libraryMasterId)
        assertEquals(catalog.versions("oid-Blend Batch").single().spec, first.specJson)

        end(runtime, RuntimeScheduleStatus.CANCELLED)
        val second = enable(m.id)
        assertEquals("RS-2", second.label)
        assertEquals(listOf("RS-2"), store.read { runtimes() }.filter { it.status == RuntimeScheduleStatus.ACTIVE }.map { it.label })
    }

    @Test
    fun `a literal default left out of the params is frozen in`() {
        seedFlows()
        val m = master()
        val top = startList(enable(m.id).id)
        assertEquals(JsonObject(mapOf("BatchId" to v("B-1"), "Size" to v("25"))), top[0].params)
        // property-typed parameter is not frozen as a value; empty literal default is not either
        assertEquals(JsonObject(mapOf("Size" to v("25"))), top[1].params)
    }

    @Test
    fun `every problem is reported together under ENABLE_INVALID`() {
        wf("Parent"); wf("Kid")
        val m = create(def("Bad", """{"type":"once","at":"2026-11-01T06:00"}""", """[
            {"workflow":${ref("Missing")}},
            {"workflow":${ref("Parent")},"params":{"Nope":{"value":"x"}},"chain":[
              {"workflow":${ref("Kid")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.output","name":"NotAnOutput"}}},
              {"workflow":${ref("Kid")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.input","name":"BatchId"}}},
              {"workflow":${ref("Kid")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.input","name":"FromProp"}}}
            ]}
        ]"""))
        val err = errOf { enable(m.id) }
        assertEquals("ENABLE_INVALID", err.code)
        assertEquals("The schedule cannot be enabled", err.message)
        assertEquals(
            setOf(
                "items[0].workflow|WORKFLOW_NOT_FOUND",
                "items[1].params.Nope|PARAM_UNKNOWN",
                "items[1].chain[0].params.BatchId|TRIGGER_OUTPUT_UNKNOWN",
                "items[1].chain[1].params.BatchId|TRIGGER_INPUT_NO_VALUE",
                "items[1].chain[2].params.BatchId|TRIGGER_INPUT_PROPERTY",
                "|NO_FUTURE_START",
            ),
            paths(err).toSet(),
        )
        assertEquals(6, err.problems.size)
        assertTrue(err.problems.first { it.code == "TRIGGER_INPUT_PROPERTY" }.message.contains("output", ignoreCase = true))
        assertEquals(emptyList<RuntimeScheduleRow>(), store.read { runtimes() })
    }

    @Test
    @DisplayName("pinned versions: Superseded and Obsolete refused, Draft used without a warning; unpinned picks in-force Effective, else the fallback")
    fun `pinned versions - Superseded and Obsolete refused, Draft used without a warning, unpinned picks in-force Effective, else the fallback`() {
        wf("Old", "1.0.0", "Superseded"); wf("Gone", "1.0.0", "Obsolete")
        wf("Dr", "2.0.0", "Draft"); wf("Pick", "1.0.0", "Effective"); wf("Pick", "2.0.0", "Draft")
        wf("OnlyDraft", "1.0.0", "Draft")
        val bad = create(def("Bad", FUTURE, """[{"workflow":${ref("Old", "1.0.0")}},{"workflow":${ref("Gone", "1.0.0")}}]"""))
        val err = errOf { enable(bad.id) }
        assertEquals("ENABLE_INVALID", err.code)
        assertEquals(listOf("WORKFLOW_UNUSABLE", "WORKFLOW_UNUSABLE"), err.problems.map { it.code })

        val ok = create(def("Ok", FUTURE, """[{"workflow":${ref("Dr", "2.0.0")}},{"workflow":${ref("Pick")}},{"workflow":${ref("OnlyDraft")}}]"""))
        val p = preview(ok.id)
        val runtime = enable(ok.id)
        assertEquals(
            listOf(listOf("Dr", "2.0.0", "Draft"), listOf("Pick", "1.0.0", "Effective"), listOf("OnlyDraft", "1.0.0", "Draft")),
            startList(runtime.id).map { listOf(it.masterName, it.masterVersion, it.masterState) },
        )
        // A version that is not Effective is not warned about (user ruling 2026-11-23).
        assertEquals(emptyList<String>(), p.warnings)
        assertEquals(emptyList<String>(), warningsOf(runtime))
    }

    @Test
    @DisplayName("a second Enable while live is RUNTIME_ACTIVE; allowed again after it ends")
    fun `a second Enable while live is RUNTIME_ACTIVE, allowed again after it ends`() {
        seedFlows()
        val m = master()
        val first = enable(m.id)
        val again = errOf { enable(m.id) }
        assertEquals("RUNTIME_ACTIVE", again.code)
        assertEquals("RS-1 is already on for this Master Schedule; cancel it first", again.message)
        end(first, RuntimeScheduleStatus.PAUSED)
        assertEquals("RUNTIME_ACTIVE", errOf { enable(m.id) }.code)
        end(first, RuntimeScheduleStatus.FINISHED)
        assertEquals("RS-2", enable(m.id).label)
    }

    private fun enableReplacing(masterId: String, reason: String? = null): RuntimeScheduleRow =
        store.transaction { enableMasterSchedule(masterId, catalog, chicago, una, NOW, replace = true, reason = reason) }

    private fun statusOf(r: RuntimeScheduleRow) = store.read { runtime(r.id)!!.status }
    private fun cancelEventsOf(r: RuntimeScheduleRow) = store.read { events(r.id, 100) }.filter { it.action == "cancelled" }

    /** Reference f4066543 (enable.test.ts). */
    @Test
    fun `Enable with replace cancels the live copy and enables the new version in one go`() {
        seedFlows()
        val m = master()
        val first = enable(m.id)
        store.transaction { replaceMasterSchedule(m.id, def("Nightly", FUTURE, """[{"workflow":${ref("Inspect")}}]"""), una, "New time", NOW) }
        val r = enableReplacing(m.id, "  New time ")
        assertEquals("RS-2", r.label)
        assertEquals(RuntimeScheduleStatus.ACTIVE, statusOf(r))
        assertEquals(RuntimeScheduleStatus.CANCELLED, statusOf(first))
        val ev = cancelEventsOf(first)
        assertEquals(1, ev.size)
        assertEquals("Replaced by version 2: New time", ev[0].detail!!["reason"]!!.jsonPrimitive.content)
    }

    @Test
    fun `replace with no reason records Replaced by version N`() {
        seedFlows()
        val m = master()
        val first = enable(m.id)
        enableReplacing(m.id)
        assertEquals("Replaced by version 1", cancelEventsOf(first)[0].detail!!["reason"]!!.jsonPrimitive.content)
    }

    @Test
    fun `replace refused - the old copy stays on`() {
        seedFlows()
        val m = master()
        val first = enable(m.id)
        store.transaction {
            replaceMasterSchedule(m.id, def("Nightly", """{"type":"once","at":"2026-11-01T06:00"}""", """[{"workflow":${ref("Inspect")}}]"""), una, "Past", NOW)
        }
        assertEquals("ENABLE_INVALID", errOf { enableReplacing(m.id) }.code)
        assertEquals(RuntimeScheduleStatus.ACTIVE, statusOf(first))
        assertEquals(0, cancelEventsOf(first).size)
        assertEquals(listOf(first.id), store.read { liveRuntimeOfMaster(m.id) }?.let { listOf(it.id) })
    }

    @Test
    fun `replace with nothing on just enables`() {
        seedFlows()
        assertEquals("RS-1", enableReplacing(master().id).label)
    }

    @Test
    fun `previewEnable reports the live copy Enable would replace`() {
        seedFlows()
        val m = master()
        assertNull(preview(m.id).live)
        val first = enable(m.id)
        assertEquals(LiveCopy(first.id, "RS-1"), preview(m.id).live)
    }

    /** Adapted: up to 3 first starts (the brief's `firstStarts`; the reference returns 5 `nextFireTimes`, T5-6). */
    @Test
    fun `previewEnable returns problems, warnings and the next fire times without writing`() {
        seedFlows()
        val m = master(recurrence = DAILY)
        val p = preview(m.id)
        assertEquals(emptyList<DefinitionProblem>(), p.problems)
        assertEquals(chicago, p.zone)
        assertEquals(3, p.firstStarts.size)
        assertTrue(p.firstStarts[0].toEpochMilli() > NOW)
        assertEquals(86_400_000L, p.firstStarts[1].toEpochMilli() - p.firstStarts[0].toEpochMilli())
        assertEquals(Instant.parse("2026-11-09T12:00:00Z"), p.firstStarts[0])
        assertEquals(emptyList<RuntimeScheduleRow>(), store.read { runtimes() })
        val bad = master(name = "Bad", items = """[{"workflow":${ref("Nope")}}]""")
        assertEquals(listOf("WORKFLOW_NOT_FOUND"), preview(bad.id).problems.map { it.code })
    }

    /**
     * Adapted (S2): no work center zone. A Runtime keeps the zone and recurrence it was enabled with,
     * and a `once` is frozen to its instant, so a later zone (another Enable call's zone) moves nothing.
     */
    @Test
    @DisplayName("Review Focus: changing the work center zone after Enable changes nothing frozen")
    fun `Review Focus - changing the work center zone after Enable changes nothing frozen`() {
        seedFlows()
        val m = master()
        val before = enable(m.id)
        val tokyo = ZoneId.of("Asia/Tokyo")
        assertEquals("RUNTIME_ACTIVE", errOf { enable(m.id, zone = tokyo) }.code)
        val after = store.read { runtime(before.id) }!!
        assertEquals("America/Chicago", after.timeZone)
        assertEquals(before.nextFireAt, after.nextFireAt)
        assertEquals(before.recurrence, after.recurrence)
        val frozen = (parseStoredRecurrence(after.recurrence) as RecurrenceParse.Ok).value
        assertEquals(Recurrence.OnceAt(Instant.parse("2026-11-10T12:00:00Z")), frozen)
        assertEquals(after.nextFireAt, nextOccurrence(frozen, tokyo, Instant.ofEpochMilli(NOW))!!.at.toEpochMilli())
    }

    @Test
    fun `problem paths point at the workflow of a chained item, and an unknown parent parameter has its own code`() {
        wf("Parent"); wf("Kid")
        val m = create(def("Paths", FUTURE, """[{"workflow":${ref("Parent")},"chain":[
            {"workflow":${ref("Kid")},"triggerOn":["completed"]},
            {"workflow":${ref("Absent")},"triggerOn":["completed"]},
            {"workflow":${ref("Kid")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.input","name":"NoSuchParam"}}}
        ]}]"""))
        assertEquals(
            listOf("items[0].chain[1].workflow|WORKFLOW_NOT_FOUND", "items[0].chain[2].params.BatchId|UNKNOWN_PARENT_PARAMETER"),
            paths(errOf { enable(m.id) }),
        )
    }

    /** Adapted: the re-import is `FakeCatalog.replace` of the same Draft version (the library's re-import keeps its id). */
    @Test
    fun `a Draft reload after Enable leaves the frozen spec unchanged`() {
        val first = wf("Mix", "1.0.0", "Draft")
        val m = create(def("S", FUTURE, """[{"workflow":${ref("Mix")}}]"""))
        val runtime = enable(m.id)
        assertEquals(first.spec, items(runtime.id).single().specJson)

        catalog.replace(first.copy(spec = specOf("Mix", "1.0.0", marker = "Confirm twice")))
        val live = catalog.versions("oid-Mix").single()
        assertNotEquals(first.spec, live.spec)
        assertEquals(first.spec, items(runtime.id).single().specJson)
    }

    @Test
    fun `enabling a Master that no longer exists is MASTER_SCHEDULE_NOT_FOUND`() {
        assertEquals("MASTER_SCHEDULE_NOT_FOUND", errOf { enable("00000000-0000-0000-0000-000000000000") }.code)
        assertEquals("MASTER_SCHEDULE_NOT_FOUND", errOf { preview("00000000-0000-0000-0000-000000000000") }.code)
    }

    /** Adapted: the paging read model is Task 9's; here the `enabled` event Enable appends (S3). */
    @Test
    fun `listRuntimeScheduleEvents returns the log newest first, with actor and detail, and pages`() {
        seedFlows()
        val m = master()
        val runtime = enable(m.id)
        val events = store.read { events(runtime.id, Int.MAX_VALUE) }
        assertEquals(listOf("enabled"), events.map { it.action })
        val e = events.single()
        assertEquals("user", e.actorKind)
        assertEquals("Una", e.actorName)
        assertEquals(m.id, e.masterId)
        assertEquals(NOW, e.at)
        assertNull(e.reason)
        assertEquals(
            buildJsonObject { put("label", "RS-1"); put("name", "Nightly"); put("masterRevision", 1); put("warnings", JsonArray(emptyList())) },
            e.detail,
        )
    }

    // ---------------------------------------------------------------- Solo

    /** Review Focus 3: a re-import of the same version, then its removal, leaves the frozen spec. */
    @Test
    fun frozenSpecSurvivesAReload() {
        val solo = wf("Solo")
        val m = create(def("S", FUTURE, """[{"workflow":${ref("Solo")}}]"""))
        val runtime = enable(m.id)
        catalog.replace(solo.copy(spec = specOf("Solo", "1.0.0", marker = "reloaded")))
        assertEquals(solo.spec, items(runtime.id).single().specJson)
        catalog.remove(solo.libraryMasterId)
        assertEquals(solo.spec, items(runtime.id).single().specJson)
        assertEquals(setOf(solo.libraryMasterId), store.read { liveLibraryMasterIds() })
    }

    @Test
    fun aNeedsV2WorkflowIsRefused() {
        wf("Proxy", needsV2 = true)
        val m = create(def("V2", FUTURE, """[{"workflow":${ref("Proxy")}}]"""))
        val err = errOf { enable(m.id) }
        assertEquals("ENABLE_INVALID", err.code)
        assertEquals(listOf(DefinitionProblem("items[0].workflow", "WORKFLOW_NEEDS_V2", "\"Proxy\" needs Mission Solo version 2.")), err.problems)
    }

    @Test
    fun literalDefaultsAreFilledIntoTheFrozenParams() {
        wf("Solo", startingParams = listOf(CatalogParam("Count", "5", isProperty = false), CatalogParam("Where", "Site.Name", isProperty = true)))
        val m = create(def("S", FUTURE, """[{"workflow":${ref("Solo")}}]"""))
        val item = items(enable(m.id).id).single()
        assertEquals(JsonObject(mapOf("Count" to v("5"))), item.params)
    }

    @Test
    fun aPinnedSupersededVersionIsRefused() {
        wf("Solo", "1.0.0", "Superseded"); wf("Solo", "2.0.0", "Effective")
        val m = create(def("S", FUTURE, """[{"workflow":${ref("Solo", "1.0.0")}}]"""))
        assertEquals(
            listOf(DefinitionProblem("items[0].workflow", "WORKFLOW_UNUSABLE", "Master Workflow \"Solo\" version 1.0.0 is Superseded and cannot be scheduled")),
            errOf { enable(m.id) }.problems,
        )
    }

    @Test
    fun aOnceInThePastIsRefused() {
        wf("Solo")
        val m = create(def("S", """{"type":"once","at":"2026-11-08T05:59"}""", """[{"workflow":${ref("Solo")}}]"""))
        // NOW is 06:00 in Chicago.
        assertEquals(
            listOf(DefinitionProblem("", "NO_FUTURE_START", "This schedule has no future start: its times have passed in America/Chicago, where it is now 2026-11-08 06:00")),
            errOf { enable(m.id) }.problems,
        )
        val later = create(def("T", """{"type":"once","at":"2026-11-08T06:01"}""", """[{"workflow":${ref("Solo")}}]"""))
        assertEquals(Instant.parse("2026-11-08T12:01:00Z").toEpochMilli(), enable(later.id).nextFireAt)
    }

    @Test
    fun unpinnedPicksTheNewestVersionByNumberInEachState() {
        wf("Solo", "1.10.0", "Effective"); wf("Solo", "1.9.0", "Effective"); wf("Solo", "3.0", "Draft")
        wf("Kid", "2", "Draft"); wf("Kid", "10", "InTest"); wf("Kid", "11", "Draft")
        val m = create(def("S", FUTURE, """[{"workflow":${ref("Solo")},"chain":[{"workflow":${ref("Kid")},"triggerOn":["completed"]}]}]"""))
        val r = enable(m.id)
        val top = startList(r.id).single()
        assertEquals("1.10.0", top.masterVersion)
        assertEquals("10" to "InTest", chainOf(top).single().let { it.masterVersion to it.masterState })
        assertEquals(emptyList<String>(), warningsOf(r)) // a non-Effective version is not warned about
    }

    @Test
    fun runtimeNumbersAreOneAppWideCounter() {
        seedFlows()
        val a = master(name = "A")
        val b = master(name = "B", recurrence = DAILY)
        assertEquals("RS-1", enable(a.id).label)
        val rb = enable(b.id)
        assertEquals("RS-2", rb.label)
        assertEquals(2, rb.runtimeNumber)
        // A daily is stored as it is: only `once` is frozen to an instant (S2).
        assertEquals(Json.parseToJsonElement(DAILY), rb.recurrence)
    }

    @Test
    fun theFrozenRuntimeRecordsTheMasterRevisionAndTheZoneOfTheCall() {
        seedFlows()
        val m = master()
        store.transaction {
            replaceMasterSchedule(m.id, def("Nightly", FUTURE, """[{"workflow":${ref("Inspect")}}]"""), una, "Fewer items", NOW)
        }
        val paris = ZoneId.of("Europe/Paris")
        val r = enable(m.id, zone = paris)
        assertEquals(2, r.masterRevision)
        assertEquals("Europe/Paris", r.timeZone)
        assertEquals(Instant.parse("2026-11-10T05:00:00Z").toEpochMilli(), r.nextFireAt) // 06:00 CET
        assertEquals(listOf("Inspect"), items(r.id).map { it.masterName })
    }

    /** T5-4 (R7): a fixed value over MAX_PARAM_LENGTH (10,000, P13) is refused with the reference message. */
    @Test
    fun `a fixed value that fails validation is a problem`() {
        wf("Solo")
        val m = create(def("Long", FUTURE, """[{"workflow":${ref("Solo")},"params":{"BatchId":{"value":"${"x".repeat(10_001)}"}}}]"""))
        val err = errOf { enable(m.id) }
        assertEquals(listOf("PARAM_INVALID"), err.problems.map { it.code })
        assertEquals(
            listOf(DefinitionProblem("items[0].params.BatchId", "PARAM_INVALID", "parameter BatchId exceeds length cap")),
            err.problems,
        )
        assertEquals(emptyList<RuntimeScheduleRow>(), store.read { runtimes() })
    }

    /** T5-4 (R7): exactly MAX_PARAM_LENGTH characters is accepted and frozen as given. */
    @Test
    fun aFixedValueOfExactlyTheCapIsAccepted() {
        wf("Solo")
        val m = create(def("Cap", FUTURE, """[{"workflow":${ref("Solo")},"params":{"BatchId":{"value":"${"x".repeat(10_000)}"}}}]"""))
        val item = items(enable(m.id).id).single()
        assertEquals(10_000, (item.params["BatchId"] as JsonObject)["value"]!!.jsonPrimitive.content.length)
    }

    @Test
    fun aTemplateNamingTheTriggeringRunIsChecked() {
        wf("Parent"); wf("Kid")
        val m = create(def("T", FUTURE, """[{"workflow":${ref("Parent")},"params":{"BatchId":{"value":"B"}},"chain":[
            {"workflow":${ref("Kid")},"triggerOn":["completed"],"params":{"BatchId":{"template":"{trigger.input.BatchId}-{trigger.output.Nope}-{trigger.input.Size}"}}}
        ]}]"""))
        // BatchId is given and Size is a frozen default, so only the unknown output is a problem.
        assertEquals(listOf("items[0].chain[0].params.BatchId|TRIGGER_OUTPUT_UNKNOWN"), paths(errOf { enable(m.id) }))
    }

    @Test
    fun aWorkflowNotInTheLibraryAndAMissingPinnedVersionAreNotFound() {
        wf("Solo", "1.0.0")
        val m = create(def("S", FUTURE, """[{"workflow":${ref("Gone")}},{"workflow":${ref("Solo", "9.9.9")}}]"""))
        assertEquals(
            listOf(
                DefinitionProblem("items[0].workflow", "WORKFLOW_NOT_FOUND", "Master Workflow \"Gone\" not found in the library"),
                DefinitionProblem("items[1].workflow", "WORKFLOW_NOT_FOUND", "Master Workflow \"Solo\" has no version 9.9.9 in the library"),
            ),
            errOf { enable(m.id) }.problems,
        )
    }

    @Test
    fun aLineageWithOnlySupersededOrObsoleteVersionsHasNoUsableVersion() {
        wf("Solo", "1.0.0", "Superseded"); wf("Solo", "2.0.0", "Obsolete")
        val m = create(def("S", FUTURE, """[{"workflow":${ref("Solo")}}]"""))
        assertEquals(
            listOf(DefinitionProblem("items[0].workflow", "WORKFLOW_NOT_FOUND", "Master Workflow \"Solo\" has no usable version (only Superseded or Obsolete versions)")),
            errOf { enable(m.id) }.problems,
        )
    }

    private fun warningsOf(r: RuntimeScheduleRow): List<String> =
        (store.read { events(r.id, Int.MAX_VALUE) }.single { it.action == "enabled" }.detail!!["warnings"] as JsonArray).map { it.jsonPrimitive.content }

    companion object {
        /** 2026-11-08T12:00:00Z (06:00 in Chicago). */
        val NOW: Long = Instant.parse("2026-11-08T12:00:00Z").toEpochMilli()
    }
}
