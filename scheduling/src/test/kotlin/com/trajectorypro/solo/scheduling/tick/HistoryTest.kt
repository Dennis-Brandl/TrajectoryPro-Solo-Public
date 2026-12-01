package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.controls.ControlsFixture
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.PERSON
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.at
import com.trajectorypro.solo.scheduling.masters.deleteMasterSchedule
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryRow
import com.trajectorypro.solo.scheduling.views.scheduleHistoryDetail
import com.trajectorypro.solo.scheduling.views.scheduleHistorySummaries
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Port of history.test.ts (design §12c) on [ControlsFixture] (the reference's `setupSchedules()`).
 *
 * - The first three tests are ported as they are, less the columns Solo drops (work center,
 *   `runOnce`, `timeZone`, T9-1) and the `historyId` link and History delete (T9-2).
 * - `a pass outlives Remove, and the purge clears it for good`: Solo History has no delete or purge,
 *   so the purge half is dropped; it keeps "outlives Remove" and "not written again" (T9-3).
 * - `the History list mixes passes with workflow runs ...`: the mixed list is the app's History
 *   merge; here its scheduling half, the pass summaries, newest first with their counts (T9-3).
 * - `a work center deleted later leaves the pass ...`: no work centers; a Master deleted later
 *   leaves the pass with its frozen names (T9-3).
 */
class HistoryTest {
    private val s = ControlsFixture()

    private fun passes(): List<ScheduleHistoryRow> = s.memory.read { scheduleHistory(Int.MAX_VALUE) }

    /** Fires 01:00, ends Blend Batch as told, and lets the chains start. */
    private fun firstPass(blendEnds: String = "completed"): String {
        val id = s.enable()
        s.tick(at("01:00"))
        s.endRun(s.runs(id).getValue("Blend Batch"), at("01:20"), blendEnds)
        s.tick(at("01:21"))
        return id
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun workflows(row: ScheduleHistoryRow): List<JsonObject> = row.workflows.map { it as JsonObject }

    @Test
    fun `a pass is recorded once, only after every workflow in it has ended, chains included`() {
        val id = firstPass()
        assertEquals(0, passes().size) // Move Material and Clean Equipment are running
        val runs = s.runs(id)
        s.endRun(runs.getValue("Move Material"), at("01:40"))
        assertEquals(0, s.tick(at("01:41")).recorded) // Clean Equipment still running
        s.endRun(runs.getValue("Clean Equipment"), at("01:50"), "aborted")
        assertEquals(1, s.tick(at("01:51")).recorded)
        assertEquals(0, s.tick(at("01:52")).recorded)

        val row = passes().single()
        assertEquals(id, row.runtimeId)
        assertEquals("RS-1", row.label)
        assertEquals("Sched 1", row.scheduleName)
        assertEquals(1, row.occurrenceNumber)
        assertEquals(at("01:00"), row.scheduledAt)
        assertEquals(at("01:00"), row.firedAt) // the first workflow's start (T9-1)
        assertEquals(at("01:50"), row.finishedAt)
        assertEquals("on_time", row.origin)
        val wfs = workflows(row)
        assertEquals(
            listOf(
                listOf("Blend Batch", "finished", "completed"), listOf("Move Material", "finished", "completed"),
                listOf("Clean Equipment", "finished", "aborted"),
            ),
            wfs.map { listOf(it.text("name"), it.text("status"), it.text("finalState")) },
        )
        val (blend, move) = wfs
        assertEquals(blend.text("runId"), move.text("parentRunId"))
        assertEquals(JsonNull, blend["parentRunId"])
        assertEquals("1.0.0", blend.text("version"))
        assertTrue(blend.text("runtimeLabel")!!.startsWith("RW-"))
        val blendBatch = (blend["startingValues"] as JsonObject).text("BatchId")
        assertTrue(!blendBatch.isNullOrEmpty())
        assertEquals(blendBatch, (move["startingValues"] as JsonObject).text("BatchId"))
        assertEquals(isoMillis(at("01:00")), blend.text("startedAt"))
        assertEquals(isoMillis(at("01:20")), blend.text("finishedAt"))

        val summary = s.memory.read { scheduleHistorySummaries(Int.MAX_VALUE) }.single()
        assertEquals(mapOf("ran" to 3, "completed" to 2, "problems" to 1, "notStarted" to 0), summary.counts)
        assertEquals(row, s.memory.read { scheduleHistoryDetail(row.id) })
        assertTrue(wfs.all { it.text("workflowInstanceId") != null })
    }

    @Test
    fun `a parent that does not complete records the chains it did not trigger`() {
        firstPass("aborted")
        val row = passes().single()
        assertEquals(
            listOf(listOf("Blend Batch", "finished"), listOf("Move Material", "not_triggered"), listOf("Clean Equipment", "not_triggered")),
            workflows(row).map { listOf(it.text("name"), it.text("status")) },
        )
        assertEquals(JsonNull, workflows(row)[1]["startingValues"])
        assertEquals(mapOf("ran" to 1, "completed" to 0, "problems" to 1, "notStarted" to 2), s.memory.read { scheduleHistorySummaries(Int.MAX_VALUE) }.single().counts)
    }

    /** R13: a held chain's row is created when it is held; its recorded start is when the engine started it. */
    @Test
    fun aResumedChainRecordsItsRealStartTime() {
        val id = s.enable()
        s.tick(at("01:00"))
        s.pause(id, at("01:10"))
        s.endRun(s.runs(id).getValue("Blend Batch"), at("01:20"))
        s.tick(at("01:21"))
        val held = s.runs(id)
        assertEquals(listOf("held", "held"), listOf(held.getValue("Move Material").status, held.getValue("Clean Equipment").status))
        assertEquals(at("01:21"), held.getValue("Move Material").createdAt)

        // Resumed hours later: the chains start in the tick after Resume, and the engine runs them then.
        s.resume(id, ControlsFixture.SKIP, at("04:30"))
        s.adapter.clock.nowMs = at("04:31")
        s.tick(at("04:31"))
        assertEquals("started", s.statuses(id)["Move Material"])
        s.adapter.pump() // the pass-through workflows end at once, at the engine's 04:31
        s.tick(at("04:32"))

        val wfs = workflows(passes().single())
        assertEquals(listOf("Blend Batch", "Move Material", "Clean Equipment"), wfs.map { it.text("name") })
        assertEquals(listOf("finished", "finished", "finished"), wfs.map { it.text("status") })
        assertEquals(isoMillis(at("04:31")), wfs[1].text("startedAt"))
        assertEquals(isoMillis(at("04:31")), wfs[2].text("startedAt"))
        assertEquals(isoMillis(at("04:31")), wfs[1].text("finishedAt"))
        // Blend Batch's fake ending has no engine start (the engine never ran it): its row's createdAt stands in.
        assertEquals(isoMillis(at("01:00")), wfs[0].text("startedAt"))
        assertEquals(at("01:00"), passes().single().firedAt)
    }

    @Test
    fun `a held chain keeps the pass open until Cancel settles it`() {
        val id = s.enable()
        s.tick(at("01:00"))
        s.pause(id, at("01:10"))
        s.endRun(s.runs(id).getValue("Blend Batch"), at("01:20"))
        s.tick(at("01:21"))
        assertEquals("held", s.statuses(id)["Move Material"])
        assertEquals(0, passes().size)
        s.cancel(id, "Plan changed", at("01:30"))
        s.tick(at("01:31"))
        assertEquals(listOf("finished", "cancelled", "cancelled"), workflows(passes().single()).map { it.text("status") })
    }

    @Test
    fun `a pass outlives Remove, and is not written again`() {
        val id = firstPass("aborted")
        s.cancel(id, "done", at("01:30"))
        s.remove(id, at("01:31"))
        assertEquals(1, passes().size)
        assertEquals(0, s.tick(at("02:30")).recorded)
        assertEquals(1, passes().size)
        assertNotNull(s.occurrences(id).single().historyRecordedAt)
    }

    @Test
    fun `the pass summaries are listed newest finished first, with their counts`() {
        val id = firstPass()
        val runs = s.runs(id)
        s.endRun(runs.getValue("Move Material"), at("01:40"))
        s.endRun(runs.getValue("Clean Equipment"), at("01:50"))
        s.tick(at("01:51"))
        // The second hour: Blend Batch aborts, so its chains are not triggered and the pass closes at once.
        s.tick(at("02:00"))
        s.endRun(s.runs(id, 1).getValue("Blend Batch"), at("02:10"), "aborted")
        s.tick(at("02:11"))

        val all = s.memory.read { scheduleHistorySummaries(Int.MAX_VALUE) }
        assertEquals(listOf(2, 1), all.map { it.occurrenceNumber })
        assertEquals(listOf(at("02:10"), at("01:50")), all.map { it.finishedAt })
        assertEquals(mapOf("ran" to 3, "completed" to 3, "problems" to 0, "notStarted" to 0), all[1].counts)
        assertEquals(mapOf("ran" to 1, "completed" to 0, "problems" to 1, "notStarted" to 2), all[0].counts)
        assertTrue(all.all { it.label == "RS-1" && it.scheduleName == "Sched 1" })
        // The summary carries the pass's start (the row's firedAt, T9-1) for History's duration.
        assertEquals(all.map { s.memory.read { scheduleHistoryDetail(it.id) }!!.firedAt }, all.map { it.startedAt })
        assertNull(s.memory.read { scheduleHistoryDetail("00000000-0000-4000-8000-000000000000") })
    }

    @Test
    fun `a Master deleted later leaves the pass, with its frozen names`() {
        val id = firstPass("aborted")
        val masterId = s.rowOf(id).masterScheduleId!!
        s.cancel(id, "done", at("01:30"))
        s.store.transaction { deleteMasterSchedule(masterId, PERSON, at("01:31")) }
        val row = passes().single()
        assertEquals(id, row.runtimeId)
        assertEquals("RS-1", row.label)
        assertEquals("Sched 1", row.scheduleName)
        assertEquals(1, s.memory.read { scheduleHistorySummaries(Int.MAX_VALUE) }.size)
    }
}
