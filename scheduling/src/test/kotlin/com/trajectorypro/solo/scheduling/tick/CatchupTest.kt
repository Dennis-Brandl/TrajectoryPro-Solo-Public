package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.engine.core.InstanceStatus
import com.trajectorypro.solo.scheduling.controls.ControlsFixture
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.BLEND_ONLY
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.HOURLY
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.MINUTE
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.NONE
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.TREE
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.at
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.iso
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.wf
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of mission-control-db/src/scheduling/catchup.test.ts, test by test with the reference names.
 *
 * Adapted or dropped (SCHEDULING_CONFORMANCE.md, T8-n):
 * - `a slot recorded by someone else in a race ...`: the reference's `race` trigger is
 *   [FaultyStore.raceOccurrence], which throws `schedule_occurrence_slot_uq` from the insert.
 * - `a transient error rolls the slot back ...` and `a chain that throws ...`: the `fail_run`
 *   trigger is [FlakyEngine.failWith] (with [FlakyEngine.failLabel] for `RS-1 %`); `console.error` is the fixture's log.
 * - `a Disable committed just before the Runtime lock is seen ...` runs the Disable before the
 *   catch-up: single writer, so a Disable is wholly before or wholly after a catch-up unit (T8-6).
 * - `the workflows a held chain needs are locked before its run ...` is dropped: no row locks (T6-3).
 */
internal class CatchupTest {
    private val s = ControlsFixture()

    /** Blend Batch's two chains, held and then asked to start. */
    private fun requested(): String {
        val id = s.enable()
        s.tick(at("01:00"))
        s.pause(id, at("01:30"))
        s.endRun(s.runs(id).getValue("Blend Batch"), at("01:40"))
        s.tick(at("01:40"))
        s.resume(id, NONE, at("01:50"))
        return id
    }

    private fun catchupRange(id: String, cursor: Long, to: Long, next: Long? = null) = s.setRuntime(id) {
        it.copy(catchupMode = "all", catchupCursor = cursor, catchupTo = to, nextFireAt = next ?: it.nextFireAt)
    }

    @Test
    fun `one tick fires at most 20 slots, oldest first, and the catch-up clears when they are done`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        catchupRange(id, at("01:00"), at("01:00", "11"), at("02:00", "11"))
        // 49 slots from the 9th at 01:00 to the 11th at 01:00.

        assertEquals(20, s.catchup(at("01:30", "11")))
        assertEquals(at("21:00"), s.rowOf(id).catchupCursor)
        val occurrences = s.occurrences(id)
        occurrences[0].let { assertEquals(1, it.number); assertEquals(at("01:00"), it.scheduledAt); assertEquals("resume", it.origin) }
        occurrences[19].let { assertEquals(20, it.number); assertEquals(at("20:00"), it.scheduledAt); assertEquals("resume", it.origin) }

        assertEquals(20, s.catchup(at("01:31", "11")))
        assertEquals(9, s.catchup(at("01:32", "11")))
        s.rowOf(id).let {
            assertNull(it.catchupMode); assertNull(it.catchupCursor); assertNull(it.catchupTo); assertEquals(at("02:00", "11"), it.nextFireAt)
        }
        assertEquals(49, s.occurrences(id).size)
        assertEquals(0, s.catchup(at("01:33", "11")))

        val labels = s.adapter.store.read { instancesByStatus(InstanceStatus.ALL) }.sortedBy { it.runtimeNumber }.map { it.scheduleLabel }
        assertEquals("RS-1 / occurrence 1", labels[0])
        assertEquals("RS-1 / occurrence 49", labels[48])
    }

    @Test
    fun `a window whose remaining slots all have occurrences just clears`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.insertOccurrence(id, 1, at("01:00"))
        catchupRange(id, at("01:00"), at("01:30"), at("02:00"))
        assertEquals(0, s.catchup(at("01:40")))
        s.rowOf(id).let { assertNull(it.catchupMode); assertNull(it.catchupCursor); assertNull(it.catchupTo) }
        assertEquals(1, s.occurrences(id).size)
    }

    @Test
    fun `a slot recorded by someone else in a race is skipped, and the cursor moves on`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        catchupRange(id, at("01:00"), at("03:00"), at("04:00"))
        s.store.raceOccurrence = { it.number == 2 }

        assertEquals(2, s.catchup(at("03:30")))

        assertEquals(listOf(iso("01:00"), iso("03:00")), s.slotTimes(id))
        assertNull(s.rowOf(id).catchupMode)
        assertEquals(1, s.events(id, "slot_already_recorded").size)
    }

    @Test
    fun `a transient error rolls the slot back, leaves the cursor, and a later tick carries it out once`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        val other = s.enable(HOURLY, BLEND_ONLY)
        catchupRange(id, at("01:00"), at("02:00"), at("03:00"))
        catchupRange(other, at("01:30"), at("02:00"), at("03:00"))
        s.engine.failWith = "raised on purpose"
        s.engine.failLabel = { it.startsWith("RS-1 ") }

        // A broken Runtime does not hold up the others.
        assertEquals(1, s.catchup(at("02:30")))
        assertEquals(0, s.occurrences(id).size)
        assertEquals(at("01:00"), s.rowOf(id).catchupCursor)
        assertEquals(1, s.occurrences(other).size)
        assertEquals(1, s.logs.size)

        s.engine.failWith = null
        assertEquals(2, s.catchup(at("02:31")))
        assertEquals(listOf(iso("01:00"), iso("02:00")), s.slotTimes(id))
        assertEquals(3, s.queue().size)
    }

    @Test
    fun `a Runtime no longer active is passed over, slots and start_requested rows alike`() {
        val id = requested()
        s.setRuntime(id) { it.copy(status = "paused", catchupMode = "all", catchupCursor = at("02:00"), catchupTo = at("02:30")) }
        assertEquals(0, s.catchup(at("03:00")))
        assertEquals("start_requested", s.statuses(id)["Move Material"])
        assertEquals("start_requested", s.statuses(id)["Clean Equipment"])
        assertEquals(listOf(iso("01:00")), s.slotTimes(id))

        s.setRuntime(id) { it.copy(status = "active") }
        assertEquals(3, s.catchup(at("03:00")))
        assertEquals("started", s.statuses(id)["Move Material"])
        assertEquals("started", s.statuses(id)["Clean Equipment"])
    }

    @Test
    fun `an item disabled after Resume does not start, skipped_disabled`() {
        val id = requested()
        s.setDisabled(id, s.itemNamed(id, "Clean Equipment").id, true, at("01:55"))
        assertEquals(2, s.catchup(at("02:00")))
        assertEquals("started", s.statuses(id)["Move Material"])
        assertEquals("skipped_disabled", s.statuses(id)["Clean Equipment"])
        assertNull(s.runs(id).getValue("Clean Equipment").workflowInstanceId)
    }

    @Test
    fun `a Disable committed just before the Runtime lock is seen, the chain does not start`() {
        val id = requested()
        val move = s.itemNamed(id, "Move Material")
        val before = s.queue().size

        // Single writer (T8-6): the Disable commits before the catch-up's unit reads the item.
        s.setDisabled(id, move.id, true, at("01:59"))
        s.catchup(at("02:00"))

        assertEquals("skipped_disabled", s.statuses(id)["Move Material"])
        assertNull(s.runs(id).getValue("Move Material").workflowInstanceId)
        assertEquals(before + 1, s.queue().size) // Clean Equipment alone
    }

    @Test
    fun `a chain whose value is missing records failed_to_start and the rest go on`() {
        val id = s.enable(HOURLY, """[{"workflow":${wf("Blend Batch")},"chain":[
            {"workflow":${wf("Lab Test")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.output","name":"Yield"}}},
            {"workflow":${wf("Move Material")},"triggerOn":["completed"]}
        ]}]""")
        s.tick(at("01:00"))
        s.pause(id, at("01:30"))
        val blend = s.runs(id).getValue("Blend Batch")
        s.endRun(blend, at("01:40"))
        s.tick(at("01:40"))
        s.resume(id, NONE, at("01:50"))

        assertEquals(2, s.catchup(at("01:51")))

        assertEquals("failed_to_start", s.statuses(id)["Lab Test"])
        assertEquals("started", s.statuses(id)["Move Material"])
        assertEquals("Yield has no value from ${blend.runtimeLabel}", s.runs(id).getValue("Lab Test").detail)
    }

    /** [count] occurrences of a Runtime, each with a finished Blend Batch and its Move Material asked to start. */
    private fun manyRequested(id: String, count: Int) {
        val blend = s.itemNamed(id, "Blend Batch")
        val move = s.itemNamed(id, "Move Material")
        for (k in 1..count) {
            val occ = s.insertOccurrence(id, k, at("00:00", "20") + k * MINUTE)
            val parent = ItemRunRow(
                id = UUID.randomUUID().toString(), occurrenceId = occ.id, itemId = blend.id, parentRunId = null, workflowInstanceId = null,
                runtimeLabel = null, status = "finished", finalState = "completed",
                triggerValues = Json.parseToJsonElement("""{"inputs":{"BatchId":"B-$k"},"outputs":{}}""") as JsonObject,
                detail = null, acknowledgedAt = null, createdAt = 0, finishedAt = null, lostSeenAt = null,
            )
            s.insertItemRun(parent)
            s.insertItemRun(ItemRunRow(
                id = UUID.randomUUID().toString(), occurrenceId = occ.id, itemId = move.id, parentRunId = parent.id, workflowInstanceId = null,
                runtimeLabel = null, status = "start_requested", finalState = null, triggerValues = null, detail = null, acknowledgedAt = null,
                // Newest first on insert, so the order can only come from createdAt.
                createdAt = at("00:00", "20") - k * MINUTE, finishedAt = null, lostSeenAt = null,
            ))
        }
    }

    @Test
    fun `one tick starts at most 50 held chains, oldest first, and that Runtime's slots wait for all of them`() {
        val id = s.enable(HOURLY, TREE)
        manyRequested(id, 51)
        catchupRange(id, at("01:00"), at("01:00"), at("02:00"))

        assertEquals(50, s.catchup(at("01:30")))

        val params = s.batchIds()
        assertEquals("B-51", params[0])
        assertEquals("B-2", params[49])
        assertEquals("all", s.rowOf(id).catchupMode)
        assertFalse(iso("01:00") in s.slotTimes(id))

        assertEquals(2, s.catchup(at("01:31")))
        assertEquals("B-1", s.batchIds()[50])
        assertTrue(iso("01:00") in s.slotTimes(id))
        assertNull(s.rowOf(id).catchupMode)
    }

    @Test
    fun `another Runtime's waiting chains do not hold up this one's slots`() {
        val waiting = requested()
        val other = s.enable(HOURLY, BLEND_ONLY)
        catchupRange(other, at("01:00"), at("01:00"), at("02:00"))
        assertEquals(3, s.catchup(at("01:55")))
        assertEquals("started", s.statuses(waiting)["Move Material"])
        assertEquals(listOf(iso("01:00")), s.slotTimes(other))
    }

    @Test
    fun `a chain that throws is logged, stays start_requested for a later tick, and keeps its Runtime's slots back`() {
        val id = requested()
        s.setRuntime(id) { it.copy(catchupMode = "all", catchupCursor = at("01:00"), catchupTo = at("01:00")) }
        s.engine.failWith = "raised on purpose"
        val before = s.queue().size

        assertEquals(0, s.catchup(at("02:00")))
        assertEquals("start_requested", s.statuses(id)["Move Material"])
        assertEquals("start_requested", s.statuses(id)["Clean Equipment"])
        assertEquals(before, s.queue().size)
        assertEquals("all", s.rowOf(id).catchupMode)
        assertEquals(1, s.logs.size)

        s.engine.failWith = null
        assertEquals(2, s.catchup(at("02:01")))
        assertEquals("started", s.statuses(id)["Move Material"])
        assertEquals("started", s.statuses(id)["Clean Equipment"])
    }
}
