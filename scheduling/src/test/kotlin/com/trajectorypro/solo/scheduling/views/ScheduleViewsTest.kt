package com.trajectorypro.solo.scheduling.views

import com.trajectorypro.solo.scheduling.controls.ControlsFixture
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.PERSON
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.at
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.iso
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.wf
import com.trajectorypro.solo.scheduling.masters.getMasterSchedule
import com.trajectorypro.solo.scheduling.masters.replaceMasterSchedule
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The read models the Schedules screens use (runtime-dao.ts read halves, event-text.ts). */
class ScheduleViewsTest {
    private val s = ControlsFixture()

    private fun list() = s.memory.read { listRuntimeSchedules() }
    private fun view(id: String) = list().single { it.id == id }
    private fun detail(id: String, catalog: Boolean = true) = s.memory.read { getRuntimeSchedule(id, if (catalog) s.catalog else null) }!!

    private fun addRun(occurrenceId: String, itemId: String, status: String) = ItemRunRow(
        id = UUID.randomUUID().toString(), occurrenceId = occurrenceId, itemId = itemId, parentRunId = null,
        workflowInstanceId = null, runtimeLabel = null, status = status, finalState = null, triggerValues = null,
        detail = "why", acknowledgedAt = null, createdAt = at("01:00"), finishedAt = null, lostSeenAt = null,
    ).also(s::insertItemRun)

    @Test
    fun needsAttentionCountsFailedLostAndMissed() {
        val id = s.enable()
        val quiet = s.enable()
        assertEquals(NeedsAttention(0, 0, false), view(id).needsAttention)
        assertFalse(view(id).needsAttention.any)
        assertEquals(0, s.memory.read { needsAttentionCount() })

        val occ = s.insertOccurrence(id, 1, at("01:00"))
        addRun(occ.id, s.itemNamed(id, "Blend Batch").id, ItemRunStatus.FAILED_TO_START)
        addRun(occ.id, s.itemNamed(id, "Move Material").id, ItemRunStatus.LOST)
        addRun(occ.id, s.itemNamed(id, "Clean Equipment").id, ItemRunStatus.LOST)
        assertEquals(NeedsAttention(1, 2, false), view(id).needsAttention)
        assertTrue(view(id).needsAttention.any)

        s.setRuntime(id) { it.copy(missedFrom = at("02:00"), missedTo = at("03:00")) }
        assertEquals(NeedsAttention(1, 2, true), view(id).needsAttention)
        assertTrue(NeedsAttention(0, 0, true).any)
        assertEquals(NeedsAttention(0, 0, false), view(quiet).needsAttention)
        assertEquals(1, s.memory.read { needsAttentionCount() })

        val runs = detail(id).occurrences.single().runs
        assertTrue(runs.all { it.needsAttention })
        assertEquals(listOf("why", "why", "why"), runs.map { it.detail })
    }

    @Test
    fun aDismissedFailureNoLongerCounts() {
        val id = s.enable()
        val occ = s.insertOccurrence(id, 1, at("01:00"))
        val failed = addRun(occ.id, s.itemNamed(id, "Blend Batch").id, ItemRunStatus.FAILED_TO_START)
        addRun(occ.id, s.itemNamed(id, "Move Material").id, ItemRunStatus.LOST)
        assertEquals(1, s.memory.read { needsAttentionCount() })

        s.acknowledge(id, listOf(failed.id), at("01:30"))
        assertEquals(NeedsAttention(0, 1, false), view(id).needsAttention)
        assertEquals(listOf(false, true), detail(id).occurrences.single().runs.map { it.needsAttention })
        s.acknowledge(id, null, at("01:31"))
        assertEquals(NeedsAttention(0, 0, false), view(id).needsAttention)
        assertEquals(0, s.memory.read { needsAttentionCount() })
    }

    @Test
    fun removedRuntimesAreNotListed() {
        val kept = s.enable()
        val gone = s.enable()
        assertEquals(listOf("RS-2", "RS-1"), list().map { it.label }) // runtime number, newest first
        assertFalse(view(gone).removable) // live

        s.tick(at("01:00"))
        s.cancel(gone, "done", at("01:10"))
        assertEquals(1, view(gone).runsGoing)
        assertFalse(view(gone).removable) // Blend Batch still running
        s.endRun(s.runs(gone).getValue("Blend Batch"), at("01:20"))
        s.tick(at("01:21"))
        assertEquals(0, view(gone).runsGoing)
        assertTrue(view(gone).removable)
        assertEquals(1, view(kept).runsGoing)

        s.remove(gone, at("01:30"))
        assertEquals(listOf(kept), list().map { it.id })
        // Still readable by id: its record stays (S7).
        assertEquals("RS-2", detail(gone).view.label)
        assertFalse(detail(gone).view.removable)
    }

    @Test
    fun theItemTreeIsDepthFirstInPositionOrder() {
        val items = """[{"workflow":${wf("Blend Batch")},"params":{"BatchId":{"from":"occurrence.datetime"}},"chain":[
            {"workflow":${wf("Move Material")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.input","name":"BatchId"}},"chain":[
                {"workflow":${wf("Lab Test")},"triggerOn":["completed","errored"],"params":{"BatchId":{"from":"trigger.input","name":"BatchId"}}}
            ]},
            {"workflow":${wf("Clean Equipment")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.input","name":"BatchId"}}}
        ]},{"workflow":${wf("Clean Equipment")},"params":{"BatchId":{"from":"occurrence.date"}}}]"""
        val id = s.enable(items = items)
        val tree = detail(id).items
        assertEquals(listOf("Blend Batch", "Move Material", "Lab Test", "Clean Equipment", "Clean Equipment"), tree.map { it.name })
        assertEquals(listOf(0, 1, 2, 1, 0), tree.map { it.depth })
        assertEquals(listOf(null, tree[0].id, tree[1].id, tree[0].id, null), tree.map { it.parentItemId })
        assertEquals(listOf(null, listOf("completed"), listOf("completed", "errored"), listOf("completed"), null), tree.map { it.triggerOn })
        assertTrue(tree.all { it.version == "1.0.0" && it.state == "Effective" && !it.disabled && !it.newerVersion })

        // A newer in-force version of Clean Equipment: both of its items show it, and only with a catalog.
        val clean = s.catalog.versions("wf-Clean Equipment").single()
        s.catalog.add(clean.copy(libraryMasterId = 99, version = "1.1.0"))
        // A newer Draft of Move Material does not count: the Effective 1.0.0 is still the pick.
        val move = s.catalog.versions("wf-Move Material").single()
        s.catalog.add(move.copy(libraryMasterId = 98, version = "2.0.0", state = "Draft"))
        assertEquals(listOf(false, false, false, true, true), detail(id).items.map { it.newerVersion })
        assertTrue(detail(id, catalog = false).items.none { it.newerVersion })

        s.setDisabled(id, tree[2].id, true, at("00:30"))
        assertEquals(listOf(false, false, true, false, false), detail(id).items.map { it.disabled })
        assertTrue(detail(id).recurrence is Recurrence.Interval)
    }

    @Test
    fun masterChangedIsTrueAfterASaveSinceEnable() {
        val id = s.enable()
        val masterId = s.rowOf(id).masterScheduleId!!
        assertEquals(masterId, view(id).masterId)
        assertFalse(view(id).masterChanged)

        val def = s.memory.read { getMasterSchedule(masterId) }!!.definition
        s.store.transaction { replaceMasterSchedule(masterId, def, PERSON, "no change", at("00:10")) }
        assertFalse(view(id).masterChanged) // a save that changes nothing keeps the revision (S8)

        s.store.transaction { replaceMasterSchedule(masterId, def.copy(description = "Edited"), PERSON, "edited", at("00:20")) }
        assertTrue(view(id).masterChanged)
    }

    @Test
    fun theDetailListsOccurrencesNewestFirstWithTheirRunsAndEvents() {
        val id = s.enable()
        s.tick(at("01:00"))
        s.endRun(s.runs(id).getValue("Blend Batch"), at("01:20"))
        s.tick(at("01:21"))
        s.tick(at("02:00"))
        val d = detail(id)
        assertEquals(listOf(2, 1), d.occurrences.map { it.number })
        assertEquals(listOf(at("02:00"), at("01:00")), d.occurrences.map { it.scheduledAt })
        assertEquals(listOf(at("02:00"), at("01:00")), d.occurrences.map { it.firedAt })
        assertEquals("on_time", d.occurrences[0].origin)
        val first = d.occurrences[1].runs
        assertEquals(listOf("Blend Batch", "Move Material", "Clean Equipment"), first.map { it.itemName })
        assertEquals(listOf(0, 1, 1), first.map { it.depth })
        assertEquals(listOf("finished", "started", "started"), first.map { it.status })
        assertEquals("completed", first[0].finalState)
        assertTrue(first.all { it.instanceId != null && it.runtimeLabel!!.startsWith("RW-") && !it.needsAttention })
        assertEquals(3, d.view.runsGoing)
        assertEquals(ControlsFixture.ZONE.id, d.view.zone)
        assertEquals(at("03:00"), d.view.nextFireAt)
        assertEquals("active", d.view.status)
        assertEquals(listOf("slot_fired", "slot_fired", "enabled"), d.events.map { it.action })
    }

    @Test
    fun eventTextMatchesTheReference() {
        val utc: ZoneId = ZoneOffset.UTC
        fun e(action: String, detail: String? = null, actor: String? = "jsmith", kind: String = "user") = ScheduleEventRow(
            id = "e", runtimeId = "r", masterId = null, at = 0, action = action, actorKind = kind, actorName = actor,
            reason = null, detail = detail?.let { Json.parseToJsonElement(it) as JsonObject },
        )
        fun sys(action: String, detail: String? = null) = e(action, detail, actor = null, kind = "system")
        fun t(ev: ScheduleEventRow) = eventText(ev, utc)

        assertEquals("Enabled by jsmith", t(e("enabled")))
        assertEquals("Enabled by a user", t(e("enabled", actor = null)))
        assertEquals("Paused by jsmith", t(e("paused")))
        assertEquals("Resumed by jsmith", t(e("resumed", """{"missedCount":0,"startedChains":0,"skippedChains":0}""")))
        assertEquals(
            "Resumed by jsmith: started 2 of 97 missed, skipped 95",
            t(e("resumed", """{"missedCount":97,"startedSlots":2,"skippedSlots":95}""")),
        )
        assertEquals(
            "Resumed by jsmith: started 1 of 3 missed, skipped 2; 1 chain started, 2 skipped",
            t(e("resumed", """{"missedCount":3,"startedSlots":1,"skippedSlots":2,"startedChains":1,"skippedChains":2}""")),
        )
        assertEquals("Resumed by jsmith: 0 chains started, 4 skipped", t(e("resumed", """{"startedChains":0,"skippedChains":4}""")))
        assertEquals("Removed from the list by jsmith", t(e("removed")))
        assertEquals("Cancelled by jsmith: Plan changed", t(e("cancelled", """{"reason":"Plan changed"}""")))
        assertEquals("Cancelled by jsmith", t(e("cancelled", """{"reason":""}""")))
        assertEquals("Disabled Move Material by jsmith", t(e("item_disabled", """{"name":"Move Material"}""")))
        assertEquals("Disabled an item by jsmith", t(e("item_disabled")))
        assertEquals("Re-enabled Move Material by jsmith", t(e("item_enabled", """{"name":"Move Material"}""")))
        assertEquals("Dismissed 1 item by jsmith", t(e("items_acknowledged", """{"count":1}""")))
        assertEquals("Dismissed 3 items by jsmith", t(e("items_acknowledged", """{"count":3}""")))
        assertEquals(
            "Occurrence 7 started (scheduled Mon Nov 9, 09:00): 2 started",
            t(sys("slot_fired", """{"number":7,"scheduledAt":"${iso("09:00")}","started":2,"failed":0}""")),
        )
        assertEquals(
            "Occurrence 7 started (scheduled Mon Nov 9, 18:00): 1 started, 1 failed",
            eventText(sys("slot_fired", """{"number":7,"scheduledAt":"${iso("09:00")}","started":1,"failed":1}"""), ZoneId.of("Asia/Tokyo")),
        )
        assertEquals("Occurrence 3 started: 1 started", t(sys("slot_fired", """{"number":3,"started":1}""")))
        assertEquals(
            "Scheduled starts were missed between Mon Nov 9, 01:00 and Mon Nov 9, 03:30",
            t(sys("slots_missed", """{"from":"${iso("01:00")}","to":"${iso("03:30")}"}""")),
        )
        assertEquals("Scheduled starts were missed", t(sys("slots_missed")))
        assertEquals("Catch-up finished", t(sys("catchup_finished", """{"mode":"all"}""")))
        assertEquals("Finished", t(sys("finished")))
        assertEquals("A start was already recorded, so it was not repeated", t(sys("slot_already_recorded")))
        assertEquals("Next start moved to match the schedule", t(sys("next_fire_realigned")))
        // Anything else: the action in words, then who.
        assertEquals("Something new by jsmith", t(e("something_new")))
        assertEquals("Something new", t(sys("something_new")))
        // Solo (T9-6): the phone's zone change, with the starts skipped by flying east.
        assertEquals(
            "Time zone changed from America/New_York to Europe/Berlin",
            t(sys("time_zone_changed", """{"from":"America/New_York","to":"Europe/Berlin"}""")),
        )
        assertEquals(
            "Time zone changed from America/New_York to Europe/Berlin: 1 start skipped",
            t(sys("time_zone_changed", """{"from":"America/New_York","to":"Europe/Berlin","skipped":1}""")),
        )
        assertEquals(
            "Time zone changed from Europe/Berlin to Asia/Tokyo: 2 starts skipped",
            t(sys("time_zone_changed", """{"from":"Europe/Berlin","to":"Asia/Tokyo","skipped":2}""")),
        )
    }
}
