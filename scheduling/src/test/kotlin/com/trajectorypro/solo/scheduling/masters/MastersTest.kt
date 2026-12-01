package com.trajectorypro.solo.scheduling.masters

import com.trajectorypro.solo.scheduling.definition.DefinitionParse
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.parseScheduleDefinition
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.store.InMemoryScheduleStore
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Port of mission-control-db/src/scheduling/master-dao.test.ts (7 tests) and master-versions.test.ts
 * (4 tests), test by test with the reference names. Reference "audit rows" read as `masterChanges`
 * (S8); `master_created` / `master_deleted` events are seen through a recording [ScheduleTx].
 *
 * Not ported (removed from Solo): `upsert creates as api, ...` (REST, `external_key`, `source`),
 * `managedBy names the API client ...` (api_client), `sends through REST and package imports say where
 * they came from` (REST, `.WFcenterX`). Adapted: see each test's comment. Added (Solo): the tests at the end.
 */
internal class MastersTest {
    private val store = InMemoryScheduleStore()
    private val una = ScheduleActor.User("una")
    private var clock = 1_000L
    private fun now() = ++clock
    private val events = ArrayList<ScheduleEventRow>()

    /** A transaction whose `insertEvent` calls are also recorded in [events]. */
    private fun <T> tx(block: ScheduleTx.() -> T): T = store.transaction {
        val inner = this
        object : ScheduleTx by inner {
            override fun insertEvent(row: ScheduleEventRow) { events += row; inner.insertEvent(row) }
        }.block()
    }

    private fun parse(json: String): ScheduleDefinition =
        (parseScheduleDefinition(Json.parseToJsonElement(json)) as DefinitionParse.Ok).value

    private fun body(description: String = "d"): ScheduleDefinition = parse(
        """{"name":"Nightly","description":"$description","recurrence":{"type":"once","at":"2026-11-10T06:00"},"items":[
            {"workflow":{"oid":"oid-A","name":"A"},"params":{"P":{"value":"1"}},"chain":[
              {"workflow":{"oid":"oid-C1","name":"C1","version":"2.0"},"triggerOn":["completed","errored"]},
              {"workflow":{"oid":"oid-C2","name":"C2"},"triggerOn":["aborted"],"chain":[{"workflow":{"oid":"oid-D","name":"D"},"triggerOn":["stopped"]}]}
            ]},
            {"workflow":{"oid":"oid-B","name":"B"}}
        ]}""",
    )

    private fun def(name: String = "Nightly", at: String = "2026-11-10T06:00") = parse(
        """{"name":"$name","recurrence":{"type":"once","at":"$at"},"items":[{"workflow":{"oid":"oid-Blend","name":"Blend"}}]}""",
    )

    private fun errOf(block: () -> Unit): ScheduleError = assertThrows<ScheduleError> { block() }

    // ---------------------------------------------------------------- master-dao.test.ts

    /** Adapted: no `source` / `externalKey` (removed); `recurrenceText` is `describeRecurrence` at the screen. */
    @Test
    fun `create then read returns the same tree in input order`() {
        val m = tx { createMasterSchedule(body(), ScheduleActor.System, null, now()) }
        val got = tx { getMasterSchedule(m.id) }!!
        assertEquals(body().items, got.definition.items)
        assertEquals(body(), got.definition)
        assertEquals(1, got.revision)
        assertEquals(m, got)
        assertEquals(1, tx { listMasterSchedules() }.size)
    }

    @Test
    fun `reordering the start list shows the new order and bumps the revision`() {
        val m = tx { createMasterSchedule(body(), una, null, now()) }
        val b = body().let { it.copy(items = it.items.reversed()) }
        val r = tx { replaceMasterSchedule(m.id, b, una, "Reordered", now()) }
        assertEquals(2, r.revision)
        assertEquals(listOf("B", "A"), tx { getMasterSchedule(m.id) }!!.definition.items.map { it.workflow.name })
    }

    @Test
    fun `an identical replace keeps the revision`() {
        val m = tx { createMasterSchedule(body(), una, null, now()) }
        val r = tx { replaceMasterSchedule(m.id, body(), una, "Same", now()) }
        assertEquals(1, r.revision)
    }

    /** Adapted: the bad body goes through [parseOrThrow] (the Kotlin functions take a parsed definition). */
    @Test
    fun `duplicate name and bad body give typed errors`() {
        tx { createMasterSchedule(body(), una, null, now()) }
        val dup = errOf { tx { createMasterSchedule(body(), una, null, now()) } }
        assertEquals("MASTER_SCHEDULE_NAME_CONFLICT", dup.code)
        assertEquals("A Master Schedule with that name already exists here", dup.message)
        // Solo: names are unique ignoring ASCII case (SQLite NOCASE), and a rename onto a taken name is refused too.
        assertEquals("MASTER_SCHEDULE_NAME_CONFLICT", errOf { tx { createMasterSchedule(def("NIGHTLY"), una, null, now()) } }.code)
        val other = tx { createMasterSchedule(def("Other"), una, null, now()) }
        assertEquals("MASTER_SCHEDULE_NAME_CONFLICT", errOf { tx { replaceMasterSchedule(other.id, def("nightly"), una, "Rename", now()) } }.code)
        assertEquals("Other", tx { getMasterSchedule(other.id) }!!.definition.name)

        val bad = errOf { parseOrThrow(Json.parseToJsonElement("""{"name":""}""")) }
        assertEquals("MASTER_SCHEDULE_INVALID", bad.code)
        assertEquals("The schedule is not valid", bad.message)
        assertTrue(bad.problems.isNotEmpty())
    }

    /** Adapted: the API client actor is [ScheduleActor.System]; the audit rows are the recorded events. */
    @Test
    fun `delete works when workflow names do not exist, cascades items, and is audited`() {
        val m = tx { createMasterSchedule(body(), ScheduleActor.System, null, now()) }
        tx { deleteMasterSchedule(m.id, ScheduleActor.System, now()) }
        assertNull(tx { getMasterSchedule(m.id) })
        assertEquals(0, tx { masterItems(m.id) }.size)
        assertEquals(listOf("master_created", "master_deleted"), events.map { it.action }.sorted())
        for (e in events) {
            assertNull(e.runtimeId)
            assertEquals(m.id, e.masterId)
            assertEquals("system", e.actorKind)
            assertNull(e.actorName)
        }
        assertEquals("MASTER_SCHEDULE_NOT_FOUND", errOf { tx { deleteMasterSchedule(m.id, ScheduleActor.System, now()) } }.code)
    }

    // ---------------------------------------------------------------- master-versions.test.ts

    @Test
    fun `each saved change makes the next version, and the history says when, who and why`() {
        val t1 = now()
        val m = tx { createMasterSchedule(def(), una, "Initial version", t1) }
        assertEquals(1, m.revision)
        val t2 = now()
        val v2 = tx { replaceMasterSchedule(m.id, def("Nightly", "2026-11-11T06:00"), una, "Moved a day later", t2) }
        assertEquals(2, v2.revision)
        val same = tx { replaceMasterSchedule(m.id, def("Nightly", "2026-11-11T06:00"), una, "Nothing really", now()) }
        assertEquals(2, same.revision) // unchanged: no new version, no history line
        val t4 = now()
        tx { replaceMasterSchedule(m.id, def("Nightly B", "2026-11-11T06:00"), una, "  Renamed  ", t4) }

        val changes = tx { listMasterScheduleChanges(m.id) }
        assertEquals(
            listOf(
                listOf(1, "una", "Initial version"),
                listOf(2, "una", "Moved a day later"),
                listOf(3, "una", "Renamed"),
            ),
            changes.map { listOf(it.version, it.actorName, it.reason) },
        )
        assertEquals(listOf(t1, t2, t4), changes.map { it.at })
        assertEquals(listOf("Nightly", "Nightly", "Nightly B"), changes.map { it.masterName })
    }

    @Test
    fun `a reason that cannot be stored is refused and nothing changes`() {
        val m = tx { createMasterSchedule(def(), una, "Initial version", now()) }
        for (bad in listOf("   ", "x".repeat(2001), "a\u0000b", "\ud800")) {
            assertEquals("CONFIRMATION_REQUIRED", errOf { tx { replaceMasterSchedule(m.id, def("Other"), una, bad, now()) } }.code)
        }
        assertEquals(1, tx { listMasterScheduleChanges(m.id) }.size)
        assertEquals("Nightly", tx { getMasterSchedule(m.id) }!!.definition.name)
    }

    /**
     * Adapted from `a save from before reasons were asked for reads as having none, and the history
     * outlives a delete`: Solo has no save without a reason (create defaults to "Initial version",
     * replace requires one; T4-2), so only the second half carries over.
     */
    @Test
    fun `a create without a reason records Initial version, and the history outlives a delete`() {
        val m = tx { createMasterSchedule(def(), una, null, now()) }
        tx { replaceMasterSchedule(m.id, def("Nightly", "2026-11-11T06:00"), una, "Moved", now()) }
        tx { deleteMasterSchedule(m.id, una, now()) }
        assertEquals(
            listOf(listOf(1, "Initial version"), listOf(2, "Moved")),
            tx { listMasterScheduleChanges(m.id) }.map { listOf(it.version, it.reason) },
        )
    }

    // ---------------------------------------------------------------- Solo

    @Test
    fun aSaveThatChangesNothingKeepsTheRevisionAndAddsNoChange() {
        val m = tx { createMasterSchedule(body(), una, null, now()) }
        events.clear()
        val r = tx { replaceMasterSchedule(m.id, body(), una, "No-op", now()) }
        assertEquals(m, r) // same revision and updatedAt
        assertEquals(1, tx { listMasterScheduleChanges(m.id) }.size)
        assertTrue(events.isEmpty())
        // A changed description is a change.
        val d = tx { replaceMasterSchedule(m.id, body("other"), una, "Described", now()) }
        assertEquals(2, d.revision)
        assertTrue(d.updatedAt > m.updatedAt)
        assertEquals(m.createdAt, d.createdAt)
        assertEquals(2, tx { listMasterScheduleChanges(m.id) }.size)
    }

    @Test
    fun replaceAndDeleteOfAMissingMasterAreNotFound() {
        assertEquals("MASTER_SCHEDULE_NOT_FOUND", errOf { tx { replaceMasterSchedule("nope", def(), una, "Why", now()) } }.code)
        assertEquals("MASTER_SCHEDULE_NOT_FOUND", errOf { tx { deleteMasterSchedule("nope", una, now()) } }.code)
    }

    @Test
    fun checkChangeReasonTrimsAndGivesTheReferenceMessages() {
        assertNull(checkChangeReason(null))
        assertEquals("Why", checkChangeReason("  Why\n"))
        assertEquals("x".repeat(2000), checkChangeReason("x".repeat(2000)))
        val cases = listOf(
            "  " to "A reason for the change is required",
            "x".repeat(2001) to "The reason is over 2000 characters",
            "a\u0000b" to "The reason cannot contain the NUL character (\\u0000)",
            "a\udc00" to "The reason cannot contain half of a Unicode character",
        )
        for ((bad, message) in cases) {
            val e = errOf { checkChangeReason(bad) }
            assertEquals("CONFIRMATION_REQUIRED", e.code)
            assertEquals(message, e.message)
        }
    }

    @Test
    fun createAndUpdateWriteMasterEventsWithTheActorAndReason() {
        val m = tx { createMasterSchedule(def(), una, null, now()) }
        tx { replaceMasterSchedule(m.id, def("Nightly", "2026-11-12T06:00"), una, "Later", now()) }
        assertEquals(listOf("master_created", "master_updated"), events.map { it.action })
        assertEquals(listOf("user", "user"), events.map { it.actorKind })
        assertEquals(listOf("una", "una"), events.map { it.actorName })
        assertEquals(listOf("Initial version", "Later"), events.map { it.reason })
        assertEquals(listOf<JsonElement>(JsonPrimitive(1), JsonPrimitive(2)), events.map { it.detail!!["revision"] })
    }

    @Test
    fun aSystemChangeIsCreditedToSystem() {
        val m = tx { createMasterSchedule(def(), ScheduleActor.System, null, now()) }
        assertEquals("System", tx { listMasterScheduleChanges(m.id) }.single().actorName)
    }

    @Test
    fun listIsInNameOrderIgnoringCase() {
        tx { createMasterSchedule(def("beta"), una, null, now()) }
        tx { createMasterSchedule(def("Alpha"), una, null, now()) }
        tx { createMasterSchedule(def("Gamma"), una, null, now()) }
        assertEquals(listOf("Alpha", "beta", "Gamma"), tx { listMasterSchedules() }.map { it.definition.name })
    }
}
