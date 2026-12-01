package com.trajectorypro.solo.scheduling.controls

import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.ALL
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.BLEND_ONLY
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.EVERY_MINUTE
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.HOURLY
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.LATEST
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.MINUTE
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.NONE
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.NO_SUCH_ID
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.SKIP
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.at
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.choice
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.hourlyEndAfter
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.instant
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.iso
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.refused
import com.trajectorypro.solo.scheduling.controls.ControlsFixture.Companion.wf
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.tick.isoMillis
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of mission-control-db/src/scheduling/controls.test.ts, test by test with the reference names
 * (`@DisplayName` where the name has a character a JVM method name cannot: `:`, `.`, `;`, `§`).
 * Every control runs in its own store transaction ([ControlsFixture]).
 *
 * Adapted (SCHEDULING_CONFORMANCE.md, T8-n):
 * - The held-chain choice is `startHeld` / `skipHeld` sets (T8-2): the reference's `heldChains: 'skip'`
 *   names every held row in `skipHeld`, and the event's `heldChains` is always `{start, skip}`.
 * - `needsAttention` (Task 9's read model) is read from the rows here: a missed window is
 *   `missedFrom != null`, failed / lost are the unacknowledged `failed_to_start` / `lost` rows.
 * - No user ids (S3): `disabledBy` / `acknowledgedBy` / `actorId` are not kept; the actor is the event's name.
 * - The three race tests (`two Resumes at once`, `Cancel winning the race`, `Resume winning the race`)
 *   run their calls one after the other: the controls and the tick are single writer (T8-6).
 * - `Cancel: ... a running run is untouched` checks the run's engine status is what it was (the
 *   reference also checks no runtime_control_event was written; Solo's Cancel has no engine call).
 */
internal class ControlsTest {
    private val s = ControlsFixture()

    private data class Held(val id: String, val move: ItemRunRow, val clean: ItemRunRow)

    /** Blend Batch fired at 01:00, Pause, then it ended: its two chains are held, and 02:00 and 03:00 are missed. */
    private fun pausedWithHeld(): Held {
        val id = s.enable()
        s.tick(at("01:00"))
        s.pause(id, at("01:30"))
        s.endRun(s.runs(id).getValue("Blend Batch"), at("02:30"))
        s.tick(at("02:30"))
        val runs = s.runs(id)
        val move = runs.getValue("Move Material")
        val clean = runs.getValue("Clean Equipment")
        assertEquals("held", move.status)
        assertEquals("held", clean.status)
        return Held(id, move, clean)
    }

    private fun assertDetail(expected: String, event: ScheduleEventRow) {
        val want = Json.parseToJsonElement(expected) as JsonObject
        val detail = checkNotNull(event.detail) { "${event.action} has no detail" }
        for ((k, v) in want) assertEquals(v, detail[k], "detail.$k of ${event.action}")
    }

    private fun result(startedSlots: Int, startedChains: Int, skippedSlots: Int, skippedChains: Int, missedMore: Boolean) =
        ResumeResult(startedSlots, startedChains, skippedSlots, skippedChains, missedMore)

    @Test
    fun `Remove waits for a cancelled schedule's running run to end`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.tick(at("01:00"))
        val run = s.runs(id).getValue("Blend Batch")
        assertEquals("started", run.status)
        s.cancel(id, "Plan changed", at("01:10"))
        val refused = refused { s.remove(id, at("01:20")) }
        assertEquals("RUNTIME_SCHEDULE_STATE", refused.code)
        assertTrue(refused.message!!.contains("still has runs going"), refused.message)
        assertNull(s.rowOf(id).removedAt)

        s.endRun(run, at("01:30"))
        s.tick(at("01:30"))
        s.remove(id, at("01:40"))
        assertEquals(at("01:40"), s.rowOf(id).removedAt)
    }

    // ------------------------------------------------------------------------ the §9.3 timeline

    @Test
    @DisplayName("§9.3: held chains start first, then the 02:00 slot, then 03:00, then the newly due one")
    fun `section 9-3 held chains start first, then the 02h00 slot, then 03h00, then the newly due one`() {
        val id = s.enable()
        assertEquals(1, s.tick(at("01:00")).fired)

        s.pause(id, at("02:00"))
        s.rowOf(id).let {
            assertEquals("paused", it.status); assertEquals(at("02:00"), it.pausedAt); assertEquals(at("02:00"), it.nextFireAt)
        }
        assertEquals(0, s.tick(at("02:00")).fired)

        s.endRun(s.runs(id).getValue("Blend Batch"), at("03:00"))
        s.tick(at("03:00")).let { assertEquals(1, it.chains); assertEquals(0, it.fired) }
        assertEquals(mapOf("Blend Batch" to "finished", "Move Material" to "held", "Clean Equipment" to "held"), s.statuses(id))

        val preview = s.preview(id, at("03:59"))
        assertEquals(2, preview.missedCount)
        assertEquals(false, preview.missedMore)
        assertEquals(at("02:00"), preview.missedFirst)
        assertEquals(at("03:00"), preview.missedLast)
        assertTrue(preview.startAllAllowed)
        val blendLabel = s.runs(id).getValue("Blend Batch").runtimeLabel
        assertEquals(listOf("Clean Equipment", "Move Material"), preview.held.map { it.name }.sorted())
        preview.held[0].let {
            assertEquals(blendLabel, it.fromRunLabel); assertEquals("completed", it.fromFinalState)
            assertEquals(at("03:00"), it.fromFinishedAt); assertEquals(false, it.disabled)
        }

        assertEquals(result(2, 2, 0, 0, false), s.resume(id, ALL, at("03:59")))
        s.rowOf(id).let {
            assertEquals("active", it.status); assertNull(it.pausedAt); assertNull(it.missedFrom); assertNull(it.missedTo)
            assertEquals(at("04:00"), it.nextFireAt)
            assertEquals("all", it.catchupMode); assertEquals(at("02:00"), it.catchupCursor); assertEquals(at("03:59"), it.catchupTo)
        }
        // The control only wrote down the decision: the tick creates the runs.
        assertEquals(1, s.queue().size)
        assertEquals("start_requested", s.statuses(id)["Move Material"])
        assertEquals("start_requested", s.statuses(id)["Clean Equipment"])

        s.tick(at("04:00")).let { assertEquals(4, it.catchup); assertEquals(1, it.fired) }

        assertEquals(
            listOf("Blend Batch", "Move Material", "Clean Equipment", "Blend Batch", "Blend Batch", "Blend Batch"),
            s.queue().map { it.name },
        )
        assertEquals(
            listOf("2026-11-09T01:00", "2026-11-09T01:00", "2026-11-09T01:00", "2026-11-09T02:00", "2026-11-09T03:00", "2026-11-09T04:00"),
            s.batchIds(),
        )
        assertEquals(listOf(1 to "on_time", 2 to "resume", 3 to "resume", 4 to "on_time"), s.occurrences(id).map { it.number to it.origin })
        s.rowOf(id).let {
            assertNull(it.catchupMode); assertNull(it.catchupCursor); assertNull(it.catchupTo); assertEquals(at("05:00"), it.nextFireAt)
        }
    }

    // ------------------------------------------------------------------------ the three choices

    @Test
    fun `latest starts only the last missed slot, with that slot's own time`() {
        val (id) = pausedWithHeld()
        assertEquals(result(1, 2, 2, 0, false), s.resume(id, LATEST, at("04:30")))
        s.rowOf(id).let { assertEquals("latest", it.catchupMode); assertEquals(at("04:00"), it.catchupCursor); assertEquals(at("04:00"), it.catchupTo) }
        s.tick(at("04:30"))
        assertEquals(listOf(iso("01:00"), iso("04:00")), s.slotTimes(id))
        val latest = s.occurrences(id)[1]
        assertEquals(4, latest.number)
        assertEquals("resume", latest.origin)
        assertEquals(mapOf("BatchId" to "2026-11-09T04:00"), s.queue().last().params)
        assertNull(s.rowOf(id).catchupMode)
    }

    @Test
    fun `skip starts none and writes one event with the count and the window`() {
        val (id, move, clean) = pausedWithHeld()
        assertEquals(result(0, 0, 3, 2, false), s.resume(id, choice(MissedChoice.SKIP, skip = setOf(move.id, clean.id)), at("04:30")))
        s.rowOf(id).let {
            assertEquals("active", it.status); assertNull(it.catchupMode); assertNull(it.catchupCursor); assertEquals(at("05:00"), it.nextFireAt)
        }
        s.tick(at("04:30"))
        assertEquals(listOf(iso("01:00")), s.slotTimes(id))

        val events = s.events(id, "resumed")
        assertEquals(1, events.size)
        assertEquals("user", events[0].actorKind)
        assertEquals("ERP", events[0].actorName)
        assertDetail(
            """{"missed":"skip","heldChains":{"start":[],"skip":["${move.id}","${clean.id}"]},"missedCount":3,
               "window":{"from":"${iso("02:00")}","to":"${iso("04:30")}"},
               "startedSlots":0,"skippedSlots":3,"startedChains":0,"skippedChains":2}""",
            events[0],
        )
    }

    @Test
    fun `skip does not extend endAfter, the Runtime finishes when its numbered slots have passed`() {
        val id = s.enable(hourlyEndAfter(3), BLEND_ONLY)
        s.tick(at("01:00"))
        s.pause(id, at("01:30"))
        s.endRun(s.runs(id).getValue("Blend Batch"), at("01:40"))
        assertEquals(2, s.preview(id, at("05:00")).missedCount)

        s.resume(id, SKIP, at("05:00"))

        assertNull(s.rowOf(id).nextFireAt)
        s.tick(at("05:01")).let { assertEquals(0, it.fired); assertEquals(1, it.finished) }
        assertEquals("finished", s.rowOf(id).status)
        assertEquals(1, s.occurrences(id).size)
    }

    @Test
    fun `no next slot, but a window waiting, Resume still resolves it and then the Runtime finishes`() {
        val id = s.enable(hourlyEndAfter(2), BLEND_ONLY)
        s.tick(at("03:30")) // 01:00 is over the tolerance, so the whole window waits
        s.rowOf(id).let { assertEquals(at("01:00"), it.missedFrom); assertNull(it.nextFireAt); assertEquals("active", it.status) }
        s.tick(at("03:31"))
        assertEquals("active", s.rowOf(id).status)

        s.resume(id, ALL, at("03:40"))
        assertEquals("all", s.rowOf(id).catchupMode)
        s.tick(at("03:41"))
        assertEquals(listOf("resume", "resume"), s.occurrences(id).map { it.origin })
        assertEquals("active", s.rowOf(id).status) // the two runs are still going

        s.endRun(s.runs(id, 0).getValue("Blend Batch"), at("03:50"))
        s.endRun(s.runs(id, 1).getValue("Blend Batch"), at("03:50"))
        s.tick(at("03:51"))
        assertEquals("finished", s.rowOf(id).status)
    }

    @Test
    fun `nothing missed and nothing held, Resume needs no choice and writes no catch-up`() {
        val id = s.enable()
        s.tick(at("01:00"))
        s.pause(id, at("01:10"))
        assertEquals(
            ResumePreview(0, false, null, null, true, emptyList(), pausedAt = at("01:10"), pausedBy = "ERP"),
            s.preview(id, at("01:20")),
        )
        assertEquals(result(0, 0, 0, 0, false), s.resume(id, NONE, at("01:20")))
        s.rowOf(id).let { assertEquals("active", it.status); assertNull(it.catchupMode); assertEquals(at("02:00"), it.nextFireAt) }
    }

    @Test
    fun `missed left out when any were missed is RESUME_CHOICE_REQUIRED, and nothing changes`() {
        val (id) = pausedWithHeld()
        assertEquals("RESUME_CHOICE_REQUIRED", refused { s.resume(id, NONE, at("03:30")) }.code)
        assertEquals("paused", s.rowOf(id).status)
        assertEquals(0, s.events(id, "resumed").size)
        assertEquals("held", s.statuses(id)["Move Material"])
    }

    @Test
    fun `expectedMissedCount, a count that differs refuses before changing anything, a matching one resumes`() {
        val (id) = pausedWithHeld()
        // The dialog showed 2 (02:00, 03:00); by confirm time 04:00 has been missed too.
        val err = refused { s.resume(id, choice(MissedChoice.ALL, expected = 2), at("04:30")) }
        assertEquals("RESUME_CHOICE_REQUIRED", err.code)
        assertEquals("The number of missed starts changed: 3 now.", err.message)
        s.rowOf(id).let { assertEquals("paused", it.status); assertNull(it.catchupMode) }
        assertEquals(0, s.events(id, "resumed").size)
        assertEquals("held", s.statuses(id)["Move Material"])
        assertEquals(3, s.resume(id, choice(MissedChoice.ALL, expected = 3), at("04:30")).startedSlots)
    }

    @Test
    fun `the preview says when it was paused and by whom`() {
        val (id) = pausedWithHeld()
        s.preview(id, at("03:30")).let { assertEquals(at("01:30"), it.pausedAt); assertEquals("ERP", it.pausedBy) }
        s.resume(id, SKIP, at("03:30"))
        s.preview(id, at("03:31")).let { assertNull(it.pausedAt); assertNull(it.pausedBy) }
    }

    // ------------------------------------------------------------------------ per-chain choices

    @Test
    fun `per chain, an unticked chain becomes skipped_on_resume and a ticked one starts`() {
        val (id, move, clean) = pausedWithHeld()
        val result = s.resume(id, choice(MissedChoice.SKIP, start = setOf(move.id), skip = setOf(clean.id)), at("03:30"))
        assertEquals(1, result.startedChains)
        assertEquals(1, result.skippedChains)
        assertEquals("start_requested", s.statuses(id)["Move Material"])
        assertEquals("skipped_on_resume", s.statuses(id)["Clean Equipment"])

        s.tick(at("03:31"))

        assertEquals("started", s.statuses(id)["Move Material"])
        assertEquals("skipped_on_resume", s.statuses(id)["Clean Equipment"])
        val after = s.runs(id)
        assertEquals(move.id, after.getValue("Move Material").id)
        assertEquals(JsonPrimitive("2026-11-09T01:00"), s.instanceOf(after.getValue("Move Material")).startingParams!!["BatchId"])
        assertDetail("""{"heldChains":{"start":["${move.id}"],"skip":["${clean.id}"]}}""", s.events(id, "resumed")[0])
    }

    @Test
    fun `a held row named nowhere defaults to start`() {
        val (id, _, clean) = pausedWithHeld()
        s.resume(id, choice(MissedChoice.SKIP, skip = setOf(clean.id)), at("03:30"))
        assertEquals("start_requested", s.statuses(id)["Move Material"])
        assertEquals("skipped_on_resume", s.statuses(id)["Clean Equipment"])
    }

    @ParameterizedTest(name = "a held id that is {0} is RUNTIME_SCHEDULE_STATE and nothing changes")
    @ValueSource(strings = ["unknown", "named twice"])
    fun `a held id that is unknown or named twice is RUNTIME_SCHEDULE_STATE and nothing changes`(case: String) {
        val (id, move) = pausedWithHeld()
        val held = if (case == "unknown") choice(MissedChoice.SKIP, start = setOf(NO_SUCH_ID))
        else choice(MissedChoice.SKIP, start = setOf(move.id), skip = setOf(move.id))
        assertEquals("RUNTIME_SCHEDULE_STATE", refused { s.resume(id, held, at("03:30")) }.code)
        assertEquals("paused", s.rowOf(id).status)
        assertEquals("held", s.statuses(id)["Move Material"])
    }

    @ParameterizedTest(name = "a held chain disabled before Resume becomes skipped_disabled when {0}")
    @ValueSource(strings = ["named to start", "named to skip"])
    fun `a held chain disabled before Resume becomes skipped_disabled when named`(case: String) {
        val (id, _, clean) = pausedWithHeld()
        s.setDisabled(id, clean.itemId, true, at("02:45"))
        assertEquals(true, s.preview(id, at("03:30")).held.single { it.id == clean.id }.disabled)

        val held = if (case == "named to start") choice(MissedChoice.SKIP, start = setOf(clean.id)) else choice(MissedChoice.SKIP, skip = setOf(clean.id))
        val result = s.resume(id, held, at("03:30"))

        assertEquals(1, result.skippedChains)
        assertEquals("skipped_disabled", s.statuses(id)["Clean Equipment"])
        s.tick(at("03:31"))
        assertEquals("skipped_disabled", s.statuses(id)["Clean Equipment"])
        assertNull(s.runs(id).getValue("Clean Equipment").workflowInstanceId)
    }

    // ------------------------------------------------------------------------ outage windows

    /** Fired at 01:00; an outage swallowed 02:00 and 03:00; 04:00 fired on time. */
    private fun outage(): String {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.tick(at("01:00"))
        s.tick(at("03:30"))
        s.rowOf(id).let { assertEquals("active", it.status); assertEquals(at("02:00"), it.missedFrom); assertEquals(at("04:00"), it.nextFireAt) }
        s.tick(at("04:00"))
        assertEquals(listOf(iso("01:00"), iso("04:00")), s.slotTimes(id))
        return id
    }

    @Test
    fun `a slot that fired inside an outage window is not counted and not fired again`() {
        val id = outage()
        s.preview(id, at("04:30")).let {
            assertEquals(2, it.missedCount); assertEquals(at("02:00"), it.missedFirst); assertEquals(at("03:00"), it.missedLast)
        }
        assertEquals(2, s.resume(id, ALL, at("04:30")).startedSlots)
        s.rowOf(id).let {
            assertEquals("active", it.status); assertNull(it.missedFrom); assertNull(it.missedTo); assertEquals(at("05:00"), it.nextFireAt)
        }

        assertEquals(2, s.tick(at("04:31")).catchup)

        assertEquals(listOf(iso("01:00"), iso("02:00"), iso("03:00"), iso("04:00")), s.slotTimes(id))
        assertEquals(listOf("on_time", "resume", "resume", "on_time"), s.occurrences(id).map { it.origin })
        assertNull(s.rowOf(id).catchupMode)
    }

    @Test
    fun `latest in an outage window picks the last slot with no occurrence, not the one that fired`() {
        val id = outage()
        s.resume(id, LATEST, at("04:30"))
        s.tick(at("04:31"))
        assertEquals(listOf(iso("01:00"), iso("03:00"), iso("04:00")), s.slotTimes(id))
    }

    @Test
    fun `an outage window can also be skipped, and clears Needs attention`() {
        val id = outage()
        assertNotNull(s.rowOf(id).missedFrom) // needsAttention.missedWindow (Task 9's view reads this column)
        assertEquals(2, s.resume(id, SKIP, at("04:30")).skippedSlots)
        assertNull(s.rowOf(id).missedFrom)
        assertEquals(2, s.occurrences(id).size)
    }

    @Test
    fun `a window whose slots mostly fired still counts only what is undecided, however far back it began`() {
        val id = s.enable(EVERY_MINUTE, BLEND_ONLY)
        // 01:00 and 01:01 undecided; the next 600 minutes all fired.
        val start = at("01:00")
        for (k in 0 until 600) s.insertOccurrence(id, k + 3, start + (k + 2) * MINUTE)
        val now = start + 601 * MINUTE
        s.setRuntime(id) { it.copy(missedFrom = at("01:00"), missedTo = at("01:01"), nextFireAt = now + MINUTE) }

        s.preview(id, now).let {
            assertEquals(2, it.missedCount); assertEquals(false, it.missedMore)
            assertEquals(at("01:00"), it.missedFirst); assertEquals(at("01:01"), it.missedLast); assertTrue(it.startAllAllowed)
        }
    }

    @Test
    fun `Resume on active with no window waiting is RUNTIME_SCHEDULE_STATE`() {
        val id = s.enable()
        s.tick(at("01:00"))
        assertEquals("RUNTIME_SCHEDULE_STATE", refused { s.resume(id, NONE, at("01:30")) }.code)
        assertEquals(0, s.preview(id, at("01:30")).missedCount)
    }

    @Test
    fun `Pause during an outage window merges with it, Resume's window starts at missed_from`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.tick(at("01:00"))
        s.tick(at("03:30"))

        s.pause(id, at("03:40"))
        s.rowOf(id).let { assertEquals("paused", it.status); assertEquals(at("02:00"), it.missedFrom); assertEquals(at("04:00"), it.nextFireAt) }

        s.preview(id, at("04:40")).let {
            assertEquals(3, it.missedCount); assertEquals(at("02:00"), it.missedFirst); assertEquals(at("04:00"), it.missedLast)
        }
        s.resume(id, ALL, at("04:40"))
        s.tick(at("04:41"))
        assertEquals(listOf(iso("01:00"), iso("02:00"), iso("03:00"), iso("04:00")), s.slotTimes(id))
    }

    @Test
    fun `a window waiting during a running catch-up, all merges into one range`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.setRuntime(id) {
            it.copy(catchupMode = "all", catchupCursor = at("02:00"), catchupTo = at("03:30"), missedFrom = at("05:00"), missedTo = at("06:00"), nextFireAt = at("07:00"))
        }
        s.resume(id, ALL, at("06:30"))
        s.rowOf(id).let {
            assertEquals("all", it.catchupMode); assertEquals(at("02:00"), it.catchupCursor); assertEquals(at("06:30"), it.catchupTo); assertNull(it.missedFrom)
        }
    }

    // Declining slots leaves no rows, so a later range or Pause over them would start them after all.
    @ParameterizedTest(name = "a window waiting during a running catch-up: {0} is refused and nothing changes")
    @ValueSource(strings = ["SKIP", "LATEST"])
    fun `a window waiting during a running catch-up, skip or latest is refused and nothing changes`(missed: MissedChoice) {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.setRuntime(id) {
            it.copy(catchupMode = "all", catchupCursor = at("02:00"), catchupTo = at("03:30"), missedFrom = at("05:00"), missedTo = at("06:00"), nextFireAt = at("07:00"))
        }
        assertEquals("RUNTIME_SCHEDULE_STATE", refused { s.resume(id, choice(missed), at("06:30")) }.code)
        s.rowOf(id).let {
            assertEquals("all", it.catchupMode); assertEquals(at("02:00"), it.catchupCursor); assertEquals(at("03:30"), it.catchupTo)
            assertEquals(at("05:00"), it.missedFrom); assertEquals(at("07:00"), it.nextFireAt)
        }
        assertEquals(0, s.events(id, "resumed").size)
    }

    @Test
    fun `catch-up, outage, all, Pause, Resume, no slot starts twice and no declined slot starts`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.tick(at("01:00"))
        // 02:00 and 03:00 are declined.
        s.pause(id, at("01:10"))
        s.resume(id, SKIP, at("03:30"))
        assertEquals(at("04:00"), s.rowOf(id).nextFireAt)

        // A day's pause, all chosen, and the first 20 of its 24 slots started.
        s.pause(id, at("03:40"))
        s.resume(id, ALL, at("03:30", "10"))
        assertEquals(20, s.catchup(at("03:30", "10")))
        assertEquals(at("00:00", "10"), s.rowOf(id).catchupCursor)

        // An outage while that is going: 04:00 and 05:00 wait for a decision.
        s.fireDue(at("05:30", "10"))
        assertEquals(at("04:00", "10"), s.rowOf(id).missedFrom)

        s.resume(id, ALL, at("05:40", "10"))
        s.pause(id, at("05:40", "10"))
        assertEquals(at("00:00", "10"), s.rowOf(id).missedFrom)
        s.resume(id, ALL, at("05:40", "10"))
        assertEquals(6, s.catchup(at("05:40", "10")))

        fun hours(from: Int, to: Int, day: String) = (from..to).map { iso("%02d:00".format(it), day) }
        val expected = listOf(iso("01:00")) + hours(4, 23, "09") + hours(0, 5, "10")
        assertEquals(expected, s.slotTimes(id))
        assertEquals(expected.size, s.queue().size)
        assertNull(s.rowOf(id).catchupMode)
    }

    // ------------------------------------------------------------------------ pause during catch-up

    @Test
    fun `Pause during catch-up, the tick stops, missed_from becomes the cursor, the preview shows the remainder`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.tick(at("01:00"))
        s.pause(id, at("01:10"))
        val resumeAt = at("01:30", "10") // 24 slots missed, 02:00 today to 01:00 tomorrow
        s.resume(id, ALL, resumeAt)
        assertEquals(20, s.catchup(resumeAt))
        val cursor = at("22:00")
        assertEquals(cursor, s.rowOf(id).catchupCursor)

        s.pause(id, resumeAt)

        s.rowOf(id).let {
            assertEquals("paused", it.status); assertEquals(cursor, it.missedFrom)
            assertNull(it.catchupMode); assertNull(it.catchupCursor); assertNull(it.catchupTo)
        }
        assertEquals(0, s.catchup(resumeAt))
        assertEquals(21, s.occurrences(id).size)
        s.preview(id, resumeAt).let {
            assertEquals(4, it.missedCount); assertEquals(cursor, it.missedFirst); assertEquals(at("01:00", "10"), it.missedLast)
        }
        assertDetail("""{"catchupReturnedFrom":"${isoMillis(cursor)}"}""", s.events(id, "paused").last())

        s.resume(id, ALL, resumeAt)
        assertEquals(4, s.catchup(resumeAt))
        assertEquals(25, s.occurrences(id).size)
        assertNull(s.rowOf(id).catchupMode)
    }

    @Test
    fun `Pause turns start_requested back into held, and the next Resume asks about them again`() {
        val (id, move) = pausedWithHeld()
        s.resume(id, SKIP, at("03:30"))
        s.pause(id, at("03:31"))
        assertEquals("held", s.statuses(id)["Move Material"])
        assertEquals("held", s.statuses(id)["Clean Equipment"])
        assertEquals(0, s.catchup(at("03:32")))
        assertTrue(move.id in s.preview(id, at("03:32")).held.map { it.id })
    }

    // ------------------------------------------------------------------------ start all and its limit

    @Test
    fun `a 1-minute interval paused for a year, the preview is fast and reports more than 500`() {
        val id = s.enable(EVERY_MINUTE, BLEND_ONLY)
        s.tick(at("01:00"))
        s.pause(id, at("01:00"))
        val now = instant("2027-11-09T01:00:30Z")

        val started = System.nanoTime()
        val preview = s.preview(id, now)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertEquals(500, preview.missedCount)
        assertEquals(true, preview.missedMore)
        assertEquals(false, preview.startAllAllowed)
        assertEquals(at("01:01"), preview.missedFirst)
        assertEquals(instant("2027-11-09T01:00:00Z"), preview.missedLast)
        assertTrue(elapsedMs < 500, "preview took $elapsedMs ms")

        val err = refused { s.resume(id, ALL, now) }
        assertEquals("RESUME_CHOICE_REQUIRED", err.code)
        assertTrue(err.message!!.contains("500"), err.message)
        assertEquals("paused", s.rowOf(id).status)

        val result = s.resume(id, LATEST, now)
        // The skipped count stops at the limit, and says so.
        assertEquals(1, result.startedSlots)
        assertEquals(499, result.skippedSlots)
        assertEquals(true, result.missedMore)
        s.catchup(now)
        assertEquals(listOf(iso("01:00"), "2027-11-09T01:00:00.000Z"), s.slotTimes(id))
        assertEquals("resume", s.occurrences(id)[1].origin)
    }

    @Test
    fun `latest on a window over the limit walks back past a last slot that already has an occurrence`() {
        val id = s.enable(EVERY_MINUTE, BLEND_ONLY)
        s.tick(at("01:00"))
        s.pause(id, at("01:00"))
        val now = instant("2027-11-09T01:00:30Z")
        s.insertOccurrence(id, 999_999, instant("2027-11-09T01:00:00Z"))
        assertEquals(instant("2027-11-09T00:59:00Z"), s.preview(id, now).missedLast)
    }

    @Test
    fun `exactly 500 can all start, 501 cannot`() {
        val id = s.enable(EVERY_MINUTE, BLEND_ONLY)
        s.tick(at("01:00"))
        s.pause(id, at("01:00"))
        fun after(n: Int) = at("01:00") + n * MINUTE

        s.preview(id, after(500)).let {
            assertEquals(500, it.missedCount); assertEquals(false, it.missedMore); assertTrue(it.startAllAllowed); assertEquals(after(500), it.missedLast)
        }
        s.preview(id, after(501)).let {
            assertEquals(500, it.missedCount); assertEquals(true, it.missedMore); assertEquals(false, it.startAllAllowed); assertEquals(after(501), it.missedLast)
        }
        assertEquals(500, s.resume(id, ALL, after(500)).startedSlots)
    }

    // ------------------------------------------------------------------------ cancel

    @Test
    fun `Cancel, held become cancelled, ended_at set, specs dropped, and a running run is untouched`() {
        val id = s.enable()
        s.tick(at("01:00"))
        s.tick(at("02:00"))
        val running = s.runs(id, 1).getValue("Blend Batch")
        val runningStatus = s.instanceOf(running).status
        s.pause(id, at("02:10"))
        s.endRun(s.runs(id, 0).getValue("Blend Batch"), at("02:20"))
        s.tick(at("02:20"))
        assertEquals("held", s.statuses(id, 0)["Move Material"])

        s.cancel(id, "Line down for the week", at("02:30"))

        s.rowOf(id).let {
            assertEquals("cancelled", it.status); assertEquals(at("02:30"), it.endedAt); assertNull(it.nextFireAt)
            assertNull(it.missedFrom); assertNull(it.missedTo); assertNull(it.catchupMode)
        }
        assertEquals("cancelled", s.statuses(id, 0)["Move Material"])
        assertEquals("cancelled", s.statuses(id, 0)["Clean Equipment"])
        for (i in s.itemsOf(id)) assertNull(i.specJson)

        assertEquals(runningStatus, s.instanceOf(running).status)
        assertEquals("started", s.statuses(id, 1)["Blend Batch"])

        val event = s.events(id, "cancelled").single()
        assertEquals("user", event.actorKind)
        assertEquals("ERP", event.actorName)
        assertDetail("""{"reason":"Line down for the week","cancelledChains":2}""", event)

        s.tick(at("09:00"))
        assertEquals(2, s.occurrences(id).size)
    }

    @Test
    @DisplayName("§9.4: a run ending after Cancel records its chains as cancelled, and nothing else happens")
    fun `section 9-4 a run ending after Cancel records its chains as cancelled, and nothing else happens`() {
        val id = s.enable()
        s.tick(at("01:00"))
        s.cancel(id, "Not needed", at("02:00"))
        s.endRun(s.runs(id).getValue("Blend Batch"), at("03:00"))
        s.tick(at("03:00"))
        assertEquals(mapOf("Blend Batch" to "finished", "Move Material" to "cancelled", "Clean Equipment" to "cancelled"), s.statuses(id))
        assertEquals(1, s.queue().size)
    }

    @Test
    fun `Cancel during catch-up clears it and cancels what was waiting to start`() {
        val (id) = pausedWithHeld()
        s.resume(id, ALL, at("03:30"))
        s.cancel(id, "Stop", at("03:31"))

        s.rowOf(id).let {
            assertEquals("cancelled", it.status); assertNull(it.catchupMode); assertNull(it.catchupCursor); assertNull(it.catchupTo)
        }
        assertEquals("cancelled", s.statuses(id)["Move Material"])
        assertEquals("cancelled", s.statuses(id)["Clean Equipment"])
        assertEquals(0, s.catchup(at("03:32")))
        assertEquals(1, s.queue().size)
    }

    @ParameterizedTest(name = "Cancel with the reason \"{0}\" is refused and nothing changes")
    @ValueSource(strings = ["", "   "])
    fun `Cancel with a blank reason is refused and nothing changes`(reason: String) {
        val id = s.enable()
        assertEquals("CONFIRMATION_REQUIRED", refused { s.cancel(id, reason, at("01:00")) }.code)
        assertEquals("active", s.rowOf(id).status)
    }

    // ------------------------------------------------------------------------ disable, re-enable

    @Test
    @DisplayName("§9.5: Disable leaves a running run alone, the item records skipped_disabled, and re-enabling back-fills nothing")
    fun `section 9-5 Disable leaves a running run alone, the item records skipped_disabled, and re-enabling back-fills nothing`() {
        val actor = ScheduleActor.User("jsmith")
        val id = s.enable()
        s.tick(at("01:00"))
        val blend = s.itemNamed(id, "Blend Batch")
        val clean = s.itemNamed(id, "Clean Equipment")

        s.setDisabled(id, blend.id, true, at("01:10"), actor)
        assertEquals("queued", s.instanceOf(s.runs(id).getValue("Blend Batch")).status)
        assertEquals("started", s.statuses(id)["Blend Batch"])
        s.itemNamed(id, "Blend Batch").let { assertEquals(true, it.disabled); assertEquals(at("01:10"), it.disabledAt) }
        s.setDisabled(id, blend.id, false, at("01:11"), actor)
        s.itemNamed(id, "Blend Batch").let { assertEquals(false, it.disabled); assertNull(it.disabledAt) }

        s.setDisabled(id, clean.id, true, at("01:20"), actor)
        s.endRun(s.runs(id).getValue("Blend Batch"), at("01:30"))
        s.tick(at("01:30"))
        assertEquals(mapOf("Blend Batch" to "finished", "Move Material" to "started", "Clean Equipment" to "skipped_disabled"), s.statuses(id))

        s.setDisabled(id, clean.id, false, at("01:40"), actor)
        s.tick(at("01:41"))
        assertEquals("skipped_disabled", s.statuses(id)["Clean Equipment"])

        val off = s.events(id, "item_disabled").last()
        assertEquals("user", off.actorKind)
        assertEquals("jsmith", off.actorName)
        assertDetail("""{"itemId":"${clean.id}","name":"Clean Equipment"}""", off)
        assertEquals(2, s.events(id, "item_enabled").size)
    }

    @Test
    fun `a Disable that changes nothing writes no event, a missing item or ended Runtime is refused`() {
        val id = s.enable()
        val clean = s.itemNamed(id, "Clean Equipment")
        s.setDisabled(id, clean.id, false, at("01:00"))
        assertEquals(0, s.events(id, "item_enabled").size)

        assertEquals("RUNTIME_SCHEDULE_NOT_FOUND", refused { s.setDisabled(id, NO_SUCH_ID, true, at("01:00")) }.code)

        s.cancel(id, "Done", at("01:00"))
        assertEquals("RUNTIME_SCHEDULE_STATE", refused { s.setDisabled(id, clean.id, true, at("01:00")) }.code)
        assertEquals(false, s.itemNamed(id, "Clean Equipment").disabled)
    }

    // ------------------------------------------------------------------------ acknowledge

    /** Task 9's `needsAttention.failed` / `.lost`: the rows not yet dismissed. */
    private fun attention(id: String): Pair<Int, Int> {
        val rows = s.memory.read { itemRunsOfRuntime(id, null) }.filter { it.acknowledgedAt == null }
        return rows.count { it.status == ItemRunStatus.FAILED_TO_START } to rows.count { it.status == ItemRunStatus.LOST }
    }

    @Test
    fun `acknowledge clears needsAttention, only for failed and lost rows of this Runtime, and logs the actor`() {
        val actor = ScheduleActor.User("jsmith")
        val id = s.enable(HOURLY, """[{"workflow":${wf("Blend Batch")}},{"workflow":${wf("Move Material")}},{"workflow":${wf("Clean Equipment")}}]""")
        val other = s.enable(HOURLY, BLEND_ONLY)
        s.tick(at("01:00"))
        val runs = s.runs(id)
        val failed = runs.getValue("Blend Batch")
        val lost = runs.getValue("Move Material")
        val going = runs.getValue("Clean Equipment")
        val otherRun = s.runs(other).getValue("Blend Batch")
        s.setItemRun(failed.copy(status = "failed_to_start"))
        s.setItemRun(lost.copy(status = "lost"))
        s.setItemRun(otherRun.copy(status = "failed_to_start"))
        assertEquals(1 to 1, attention(id))

        // A started row and another Runtime's row are not dismissed, however they are named.
        assertEquals(0, s.acknowledge(id, listOf(going.id, otherRun.id, NO_SUCH_ID), at("02:00"), actor))
        assertEquals(0, s.events(id, "items_acknowledged").size)

        assertEquals(1, s.acknowledge(id, listOf(failed.id), at("02:00"), actor))
        assertEquals(0 to 1, attention(id))
        assertEquals(at("02:00"), s.runs(id).getValue("Blend Batch").acknowledgedAt)

        assertEquals(1, s.acknowledge(id, null, at("02:05"), actor))
        assertEquals(0 to 0, attention(id))
        assertEquals(0, s.acknowledge(id, null, at("02:06"), actor))
        assertEquals(0, s.acknowledge(id, emptyList(), at("02:06"), actor))

        val events = s.events(id, "items_acknowledged")
        assertEquals(2, events.size)
        assertEquals("user", events[0].actorKind)
        assertEquals("jsmith", events[0].actorName)
        assertDetail("""{"count":1,"runIds":["${failed.id}"]}""", events[0])
        assertNull(s.runs(id).getValue("Clean Equipment").acknowledgedAt)
        assertEquals(1, attention(other).first)
    }

    @Test
    fun `acknowledge works on a Runtime that has ended, and a missing one is refused`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.tick(at("01:00"))
        s.setItemRun(s.runs(id).getValue("Blend Batch").copy(status = "lost"))
        s.cancel(id, "Done", at("01:30"))
        assertEquals(1, s.acknowledge(id, null, at("02:00")))
        assertEquals("RUNTIME_SCHEDULE_NOT_FOUND", refused { s.acknowledge(NO_SUCH_ID, null, at("02:00")) }.code)
    }

    // ------------------------------------------------------------------------ state and races

    @Test
    fun `every control refuses a Runtime in the wrong state, and a missing one is RUNTIME_SCHEDULE_NOT_FOUND`() {
        val paused = s.enable()
        s.pause(paused, at("01:00"))
        assertEquals("RUNTIME_SCHEDULE_STATE", refused { s.pause(paused, at("01:00")) }.code)

        for (status in listOf("cancelled", "finished")) {
            val id = s.enable()
            s.setRuntime(id) { it.copy(status = status) }
            for (call in listOf<() -> Unit>(
                { s.pause(id, at("01:00")) },
                { s.resume(id, NONE, at("01:00")) },
                { s.cancel(id, "x", at("01:00")) },
                { s.preview(id, at("01:00")) },
            )) {
                assertEquals("RUNTIME_SCHEDULE_STATE", refused(call).code, status)
            }
        }

        for (call in listOf<() -> Unit>(
            { s.pause(NO_SUCH_ID, at("01:00")) },
            { s.resume(NO_SUCH_ID, NONE, at("01:00")) },
            { s.cancel(NO_SUCH_ID, "x", at("01:00")) },
            { s.preview(NO_SUCH_ID, at("01:00")) },
        )) {
            assertEquals("RUNTIME_SCHEDULE_NOT_FOUND", refused(call).code)
        }
    }

    @Test
    fun `two Resumes at once, one fulfils, the other is RUNTIME_SCHEDULE_STATE, and each slot starts once`() {
        val (id) = pausedWithHeld()
        // Single writer (T8-6): the second Resume runs after the first has committed.
        s.resume(id, ALL, at("03:30"))
        assertEquals("RUNTIME_SCHEDULE_STATE", refused { s.resume(id, ALL, at("03:30")) }.code)

        s.tick(at("03:31"))
        s.tick(at("03:31"))
        assertEquals(listOf(iso("01:00"), iso("02:00"), iso("03:00")), s.slotTimes(id))
        assertEquals(5, s.queue().size)
        assertEquals(1, s.events(id, "resumed").size)
    }

    @Test
    fun `Cancel winning the race, Resume is RUNTIME_SCHEDULE_STATE and nothing starts`() {
        val (id) = pausedWithHeld()
        s.cancel(id, "Stop", at("03:30"))
        assertEquals("RUNTIME_SCHEDULE_STATE", refused { s.resume(id, ALL, at("03:30")) }.code)

        s.tick(at("03:31"))
        assertEquals(listOf(iso("01:00")), s.slotTimes(id))
        assertEquals(1, s.queue().size)
    }

    @Test
    fun `Resume winning the race, Cancel of the now active Runtime is still valid, and nothing starts`() {
        val (id) = pausedWithHeld()
        s.resume(id, ALL, at("03:30"))
        s.cancel(id, "Stop", at("03:30"))

        s.tick(at("03:31"))
        assertEquals("cancelled", s.rowOf(id).status)
        assertEquals(listOf(iso("01:00")), s.slotTimes(id))
        assertEquals(1, s.queue().size)
    }

    // ------------------------------------------------------------------------ Solo: reference design §12 windows

    @Test
    fun `twoOutagesBeforeADecision - the window extends, and a slot fired in between is not counted`() {
        val id = s.enable(HOURLY, BLEND_ONLY)
        s.tick(at("01:00"))
        s.tick(at("03:30")) // first outage: 02:00, 03:00
        s.rowOf(id).let { assertEquals(at("02:00"), it.missedFrom); assertEquals(at("03:30"), it.missedTo) }
        s.tick(at("04:00")) // 04:00 fires on time
        s.tick(at("06:30")) // second outage: 05:00, 06:00
        s.rowOf(id).let { assertEquals(at("02:00"), it.missedFrom); assertEquals(at("06:30"), it.missedTo); assertEquals(at("07:00"), it.nextFireAt) }
        s.tick(at("06:31")) // a second opening records nothing more
        assertEquals(listOf(JsonPrimitive(iso("02:00")), JsonPrimitive(iso("05:00"))), s.events(id, "slots_missed").map { it.detail!!["from"] })

        s.preview(id, at("06:40")).let {
            assertEquals(4, it.missedCount); assertEquals(at("02:00"), it.missedFirst); assertEquals(at("06:00"), it.missedLast)
        }
        assertEquals(4, s.resume(id, ALL, at("06:40")).startedSlots)
        assertEquals(4, s.tick(at("06:41")).catchup)
        assertEquals(listOf("01:00", "02:00", "03:00", "04:00", "05:00", "06:00").map { iso(it) }, s.slotTimes(id))
        assertEquals(listOf("on_time", "resume", "resume", "on_time", "resume", "resume"), s.occurrences(id).map { it.origin })
    }
}
