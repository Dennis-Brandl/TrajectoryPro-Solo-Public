package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import com.trajectorypro.solo.scheduling.EngineAdapter
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.ALL_ENDINGS
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.HOURLY
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.NOW
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.NO_FALLBACK
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.ONCE
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.SECOND
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.WORKFLOWS
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.at
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.wf
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of mission-control-db/src/scheduling/chain.test.ts, test by test with the reference names
 * (`@DisplayName` where the name has `:` or `.`, which a JVM method name cannot). Endings are set by
 * hand on a real engine ([EndingEngine]), as the reference inserts runtime_history rows (T7-1).
 *
 * Adapted or dropped (SCHEDULING_CONFORMANCE.md, T7-n):
 * - `the Runtime row and the workflows of children about to start are locked ...` is dropped:
 *   single writer, no row locks (T6-3).
 * - The two lost-run tests and `the tick looks for lost runs at most once a minute` use Solo's
 *   two looks on `lostSeenAt` in place of the reference's 60 s `createdAt` age (T7-2).
 * - `a run that throws ...` and `a finish that throws ...` use [FaultyStore] in place of plpgsql
 *   triggers; `a transient error on a child ...` uses [FlakyEngine] (T6-4).
 * - `history with outputs null ...`: the port's ending has a map, so "none recorded" is an empty map.
 * - `deleteRuntimeHistory refuses ...` and `bulk purge skips ...` are dropped: Solo History has no delete.
 * - `runScheduleTick reports the slots fired` (moved here from fire.test.ts) is ported in [TickTest].
 */
internal class ChainTest {
    private val s = TickFixture()

    private fun ok(vararg pairs: Pair<String, String>) = mapOf(*pairs)

    // ------------------------------------------------------------------ endings and children

    @ParameterizedTest(name = "§9.1: Blend Batch ending {0} decides each child, and Release Batch is not yet considered")
    @MethodSource("endingCases")
    fun `section 9-1 Blend Batch ending decides each child, and Release Batch is not yet considered`(ending: String, expected: Map<String, String>) {
        val id = s.enable()
        s.fire()
        val blend = s.runs(id).getValue("Blend Batch")
        val history = s.endRun(blend, ending)

        assertEquals(1, s.process())

        assertEquals(mapOf("Blend Batch" to "finished") + expected, s.statuses(id))
        val after = s.runs(id)
        assertEquals(ending, after.getValue("Blend Batch").finalState)
        assertEquals(history.finishedAt, after.getValue("Blend Batch").finishedAt)
        for (name in expected.keys) assertEquals(blend.id, after.getValue(name).parentRunId)
        val started = expected.values.count { it == "started" }
        assertEquals(1 + started, s.instanceCount())
    }

    @Test
    fun `trigger values reach the children, are stored on the parent, and the run is labelled like a start-list run`() {
        val id = s.enable()
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed", mapOf("Yield" to "98.5"))
        s.process()

        val after = s.runs(id)
        assertEquals(
            Json.parseToJsonElement("""{"inputs":{"BatchId":"B-88123","Size":"2500"},"outputs":{"Yield":"98.5"}}"""),
            after.getValue("Blend Batch").triggerValues,
        )
        val labRun = after.getValue("Lab Test")
        assertEquals(ok("BatchId" to "B-88123", "Yield" to "98.5"), s.paramsOf(labRun))
        assertEquals(ok("BatchId" to "B-88123"), s.paramsOf(after.getValue("Move Material")))
        assertEquals(ok("Reason" to "Post-batch clean"), s.paramsOf(after.getValue("Clean Equipment")))
        val lab = s.instanceOf(labRun)
        assertEquals("queued", lab.status)
        assertEquals("schedule", lab.triggeredBy)
        assertEquals("RS-1 / occurrence 1", lab.scheduleLabel)
        assertEquals(labRun.id, lab.scheduleItemRunId)
        assertEquals(lab.runtimeLabel, labRun.runtimeLabel)
    }

    @Test
    fun `history with outputs null counts as empty, a fallback applies and trigger_values holds an empty map`() {
        val id = s.enable()
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        s.process()

        val after = s.runs(id)
        assertEquals(
            Json.parseToJsonElement("""{"inputs":{"BatchId":"B-88123","Size":"2500"},"outputs":{}}"""),
            after.getValue("Blend Batch").triggerValues,
        )
        assertEquals(ok("BatchId" to "B-88123", "Yield" to "unknown"), s.paramsOf(after.getValue("Lab Test")))
    }

    @Test
    fun `a grandchild starts only after its own parent ends, reading that parent's output`() {
        val id = s.enable()
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        s.process()
        assertNull(s.runs(id)["Release Batch"])

        // A sibling ending does nothing for it.
        s.endRun(s.runs(id).getValue("Move Material"), "completed")
        s.process()
        assertNull(s.runs(id)["Release Batch"])

        val lab = s.runs(id).getValue("Lab Test")
        s.endRun(lab, "completed", mapOf("Result" to "pass"))
        s.process()

        val release = s.runs(id).getValue("Release Batch")
        assertEquals("started", release.status)
        assertEquals(lab.id, release.parentRunId)
        assertEquals(ok("LabResult" to "pass"), s.paramsOf(release))
        assertEquals("finished", s.statuses(id)["Lab Test"])
    }

    @Test
    @DisplayName("§9.2: two overlapping occurrences each read their own parent and their own slot")
    fun `section 9-2 two overlapping occurrences each read their own parent and their own slot`() {
        val id = s.enable(HOURLY, """[{"workflow":${wf("Blend Batch")},"params":{"BatchId":{"from":"occurrence.datetime"}},"chain":[
            {"workflow":${wf("Lab Test")},"triggerOn":["completed"],"params":{
              "BatchId":{"from":"trigger.input","name":"BatchId"},
              "Yield":{"from":"trigger.output","name":"Yield"},
              "Reason":{"template":"slot {occurrence.number} at {occurrence.datetime}"}}}]}]""")
        s.fire(at("08:00"))
        s.fire(at("09:00"))
        // The later one ends first, and the earlier one's values must still be its own.
        s.endRun(s.runs(id, 1).getValue("Blend Batch"), "completed", mapOf("Yield" to "second"))
        s.process()
        assertNull(s.runs(id, 0)["Lab Test"])
        s.endRun(s.runs(id, 0).getValue("Blend Batch"), "completed", mapOf("Yield" to "first"))
        s.process()

        val first = s.runs(id, 0).getValue("Lab Test")
        assertEquals(ok("BatchId" to "2026-11-09T08:00", "Yield" to "first", "Reason" to "slot 1 at 2026-11-09T08:00"), s.paramsOf(first))
        assertEquals("RS-1 / occurrence 1", s.instanceOf(first).scheduleLabel)
        val second = s.runs(id, 1).getValue("Lab Test")
        assertEquals(ok("BatchId" to "2026-11-09T09:00", "Yield" to "second", "Reason" to "slot 2 at 2026-11-09T09:00"), s.paramsOf(second))
        assertEquals("RS-1 / occurrence 2", s.instanceOf(second).scheduleLabel)
    }

    @Test
    fun `paused, children that would start become held, nothing is created, and not_triggered still comes first`() {
        val completed = s.enable()
        val stopped = s.enable()
        s.fire()
        val blend = s.runs(completed).getValue("Blend Batch")
        s.endRun(blend, "completed", mapOf("Yield" to "9"))
        s.endRun(s.runs(stopped).getValue("Blend Batch"), "stopped")
        s.setRuntime(completed) { it.copy(status = "paused") }
        s.setRuntime(stopped) { it.copy(status = "paused") }

        assertEquals(2, s.process())

        assertEquals(
            ok("Blend Batch" to "finished", "Move Material" to "held", "Lab Test" to "held", "Clean Equipment" to "held"),
            s.statuses(completed),
        )
        assertEquals(
            ok("Blend Batch" to "finished", "Move Material" to "not_triggered", "Lab Test" to "not_triggered", "Clean Equipment" to "held"),
            s.statuses(stopped),
        )
        val after = s.runs(completed)
        assertEquals(blend.id, after.getValue("Lab Test").parentRunId)
        assertNull(after.getValue("Lab Test").workflowInstanceId)
        // Held chains do not depend on the history row staying.
        assertEquals(JsonObject(mapOf("Yield" to JsonPrimitive("9"))), after.getValue("Blend Batch").triggerValues!!["outputs"])
        assertEquals(2, s.instanceCount())
    }

    @Test
    @DisplayName("§9.4 cancelled: children record cancelled, nothing is created")
    fun `section 9-4 cancelled, children record cancelled, nothing is created`() {
        val id = s.enable()
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        s.setRuntime(id) { it.copy(status = "cancelled") }

        s.process()

        assertEquals(
            ok("Blend Batch" to "finished", "Move Material" to "cancelled", "Lab Test" to "cancelled", "Clean Equipment" to "cancelled"),
            s.statuses(id),
        )
        assertEquals(s.runs(id).getValue("Blend Batch").id, s.runs(id).getValue("Move Material").parentRunId)
        assertEquals(1, s.instanceCount())
    }

    @Test
    @DisplayName("§9.5 disabled: skipped_disabled, siblings start, and nothing is created below it")
    fun `section 9-5 disabled, skipped_disabled, siblings start, and nothing is created below it`() {
        val id = s.enable()
        s.fire()
        s.setDisabled(id, "Lab Test")
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")

        s.process()
        assertEquals(0, s.process())

        assertEquals(
            ok("Blend Batch" to "finished", "Move Material" to "started", "Lab Test" to "skipped_disabled", "Clean Equipment" to "started"),
            s.statuses(id),
        )
        assertNull(s.runs(id).getValue("Lab Test").workflowInstanceId)
    }

    @Test
    fun `the checks run in the table's order, not triggered, then disabled, then cancelled or paused`() {
        val cancelled = s.enable()
        val paused = s.enable()
        s.fire()
        for (id in listOf(cancelled, paused)) {
            s.setDisabled(id, "Clean Equipment")
            s.setDisabled(id, "Move Material")
            s.endRun(s.runs(id).getValue("Blend Batch"), "stopped")
        }
        s.setRuntime(cancelled) { it.copy(status = "cancelled") }
        s.setRuntime(paused) { it.copy(status = "paused") }
        s.process()
        for (id in listOf(cancelled, paused)) {
            assertEquals(
                ok("Blend Batch" to "finished", "Move Material" to "not_triggered", "Lab Test" to "not_triggered", "Clean Equipment" to "skipped_disabled"),
                s.statuses(id),
            )
        }
    }

    @ParameterizedTest(name = "{0} with no fallback: failed_to_start naming the parent run, its sibling still starts, nothing below")
    @ValueSource(strings = ["no outputs at all", "an output recorded as empty"])
    fun `outputs with no fallback, failed_to_start naming the parent run, its sibling still starts, nothing below`(case: String) {
        val id = s.enable(ONCE, NO_FALLBACK)
        s.fire()
        val blend = s.runs(id).getValue("Blend Batch")
        s.endRun(blend, "completed", if (case == "no outputs at all") emptyMap() else mapOf("Yield" to ""))

        s.process()
        assertEquals(0, s.process())

        val lab = s.runs(id).getValue("Lab Test")
        assertEquals("failed_to_start", lab.status)
        assertEquals(blend.id, lab.parentRunId)
        assertNull(lab.workflowInstanceId)
        assertEquals("Yield has no value from ${blend.runtimeLabel}", lab.detail)
        assertEquals(ok("Blend Batch" to "finished", "Lab Test" to "failed_to_start", "Move Material" to "started"), s.statuses(id))
        assertEquals(2, s.instanceCount())
    }

    @Test
    fun `a resolved value over 10,000 characters, that child records failed_to_start, siblings start`() {
        val id = s.enable(ONCE, NO_FALLBACK)
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed", mapOf("Yield" to "x".repeat(10_001)))

        s.process()

        val after = s.runs(id)
        assertEquals("failed_to_start", after.getValue("Lab Test").status)
        assertNull(after.getValue("Lab Test").workflowInstanceId)
        assertTrue(after.getValue("Lab Test").detail!!.contains("Yield exceeds length cap"), after.getValue("Lab Test").detail)
        assertEquals("started", s.statuses(id)["Move Material"])
        assertEquals("queued", s.instanceOf(after.getValue("Move Material")).status)
    }

    @Test
    fun `a value of exactly 10,000 characters starts`() {
        val id = s.enable(ONCE, NO_FALLBACK)
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed", mapOf("Yield" to "x".repeat(10_000)))
        s.process()
        assertEquals("started", s.statuses(id)["Lab Test"])
    }

    @Test
    fun `running processEndedRuns twice creates no second run`() {
        val id = s.enable()
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        assertEquals(1, s.process())
        val count = s.instanceCount()
        assertEquals(0, s.process())
        assertEquals(count, s.instanceCount())
    }

    @Test
    fun `a run still going is left alone`() {
        val id = s.enable()
        s.fire()
        assertEquals(0, s.process())
        assertEquals(ok("Blend Batch" to "started"), s.statuses(id))
    }

    @Test
    fun `a run that throws does not stop the others, stays started, and goes through once the fault clears`() {
        val bad = s.enable()
        val good = s.enable()
        s.fire()
        val badRun = s.runs(bad).getValue("Blend Batch")
        s.endRun(badRun, "completed")
        s.endRun(s.runs(good).getValue("Blend Batch"), "completed")
        s.store.failItemRunUpdate = { it.id == badRun.id }

        assertEquals(1, s.process())
        assertEquals(ok("Blend Batch" to "started"), s.statuses(bad))
        assertEquals("finished", s.statuses(good)["Blend Batch"])

        assertEquals(0, s.process())
        assertEquals(1, s.logs.size)

        s.store.failItemRunUpdate = null
        assertEquals(1, s.process())
        assertEquals("finished", s.statuses(bad)["Blend Batch"])
    }

    @Test
    fun `a transient error on a child rolls the whole ending back, and a later tick carries it out once`() {
        val id = s.enable()
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        s.engine.failWith = "raised on purpose"

        assertEquals(0, s.process())
        assertEquals(ok("Blend Batch" to "started"), s.statuses(id))
        assertEquals(1, s.instanceCount())

        s.engine.failWith = null
        assertEquals(1, s.process())
        assertEquals("started", s.statuses(id)["Move Material"])
        assertEquals(4, s.instanceCount())
    }

    @Test
    fun `processEndedRuns takes at most 50 endings per call, oldest first`() {
        val id = s.enable(HOURLY, """[{"workflow":${wf("Blend Batch")}}]""")
        s.fire()
        val item = s.itemsOf(id).single()
        val runtimeLabel = s.runs(id).getValue("Blend Batch").runtimeLabel
        s.memory.transaction {
            for (k in 1..51) {
                val occId = UUID.randomUUID().toString()
                insertOccurrence(OccurrenceRow(occId, id, 1000 + k, at("12:00", "20") + k * 60_000L, null, "on_time", null))
                val instanceId = UUID.randomUUID().toString()
                insertItemRun(ItemRunRow(
                    UUID.randomUUID().toString(), occId, item.id, null, instanceId, runtimeLabel, "started",
                    null, null, null, null, NOW, null, null,
                ))
                s.endings.end(instanceId, "completed", finishedAt = NOW - k * 60_000L)
            }
        }
        assertEquals(52, s.occurrences(id).size)

        assertEquals(50, s.process())
        // The newest ending, k = 1, waits for the next call.
        val left = s.memory.read { itemRunsWithStatus(setOf("started"), 100) }.map { r -> s.memory.read { occurrence(r.occurrenceId)!!.number } }
        assertTrue(1001 in left, "left: $left")
        assertEquals(1, s.process())
    }

    // ------------------------------------------------------------------ startChainItem, for held rows

    private data class HeldLab(
        val id: String, val parent: ItemRunRow, val held: ItemRunRow,
        val runtime: com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow, val occurrence: OccurrenceRow,
        val item: com.trajectorypro.solo.scheduling.store.RuntimeItemRow,
    )

    /** A paused Blend Batch's Lab Test row, held; returns what catch-up would have in hand. */
    private fun heldLab(outputs: Map<String, String>): HeldLab {
        val id = s.enable()
        s.fire()
        s.setRuntime(id) { it.copy(status = "paused") }
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed", outputs)
        s.process()
        s.setRuntime(id) { it.copy(status = "active") }
        val after = s.runs(id)
        return HeldLab(id, after.getValue("Blend Batch"), after.getValue("Lab Test"), s.rowOf(id), s.occurrences(id).first(), s.itemNamed(id, "Lab Test"))
    }

    @Test
    fun `startChainItem starts a held row in place, keeping its id and parent, from the stored trigger values`() {
        val h = heldLab(mapOf("Yield" to "77"))
        // The history row may be gone by the time of Resume.
        s.endings.dropHistory(h.parent.workflowInstanceId!!)

        val status = s.store.transaction {
            startChainItem(s.engine, h.parent, h.item, chainContext(h.parent, h.runtime, h.occurrence), NOW)
        }

        assertEquals("started", status)
        val row = s.runs(h.id).getValue("Lab Test")
        assertEquals(h.held.id, row.id)
        assertEquals("started", row.status)
        assertEquals(h.parent.id, row.parentRunId)
        val instance = s.instanceOf(row)
        assertEquals(instance.runtimeLabel, row.runtimeLabel)
        assertEquals(h.held.id, instance.scheduleItemRunId)
        assertEquals("RS-1 / occurrence 1", instance.scheduleLabel)
        assertEquals(ok("BatchId" to "B-88123", "Yield" to "77"), s.paramsOf(row))
    }

    @Test
    fun `startChainItem records failed_to_start on a held row, with the parent run's label`() {
        val h = heldLab(emptyMap())
        val failing = h.item.copy(params = Json.parseToJsonElement("""{"Yield":{"from":"trigger.output","name":"Yield"}}""").jsonObject)

        val status = s.store.transaction {
            startChainItem(s.engine, h.parent, failing, chainContext(h.parent, h.runtime, h.occurrence), NOW)
        }

        assertEquals("failed_to_start", status)
        val row = s.runs(h.id).getValue("Lab Test")
        assertEquals(h.held.id, row.id)
        assertEquals("failed_to_start", row.status)
        assertNull(row.workflowInstanceId)
        assertEquals("Yield has no value from ${h.parent.runtimeLabel}", row.detail)
    }

    @Test
    fun `startChainItem does not start a row that has moved on`() {
        val h = heldLab(emptyMap())
        s.setItemRun(h.held.copy(status = "skipped_on_resume"))
        val before = s.instanceCount()

        val status = s.store.transaction {
            startChainItem(s.engine, h.parent, h.item, chainContext(h.parent, h.runtime, h.occurrence), NOW)
        }

        assertEquals("skipped_on_resume", status)
        assertEquals(before, s.instanceCount())
        assertEquals("skipped_on_resume", s.statuses(h.id)["Lab Test"])
    }

    // ------------------------------------------------------------------ lost runs

    @Test
    fun `lost, a started row with no instance and no history is marked on the second look, not the first`() {
        val id = s.enable()
        s.fire()
        val blend = s.runs(id).getValue("Blend Batch")
        s.endings.forget(blend.workflowInstanceId!!)

        assertEquals(0, s.ctx.markLostRuns(blend.createdAt + 30 * SECOND))
        assertEquals("started", s.runs(id).getValue("Blend Batch").status)
        assertEquals(blend.createdAt + 30 * SECOND, s.runs(id).getValue("Blend Batch").lostSeenAt)

        assertEquals(1, s.ctx.markLostRuns(blend.createdAt + 61 * SECOND))
        val after = s.runs(id).getValue("Blend Batch")
        assertEquals("lost", after.status)
        assertNotNull(after.detail)
        assertEquals(blend.createdAt + 61 * SECOND, after.finishedAt)

        // Its chain does not fire, and it is not marked twice.
        assertEquals(0, s.process())
        assertEquals(setOf("Blend Batch"), s.runs(id).keys)
        assertEquals(0, s.ctx.markLostRuns(blend.createdAt + 200 * SECOND))
    }

    @Test
    fun `lost, a live instance, or a history row with its instance gone, is not lost`() {
        val id = s.enable(ONCE, """[{"workflow":${wf("Blend Batch")}},{"workflow":${wf("Move Material")}}]""")
        s.fire()
        val blend = s.runs(id).getValue("Blend Batch")
        val move = s.runs(id).getValue("Move Material")
        s.endRun(blend, "completed")
        s.endings.forget(blend.workflowInstanceId!!)

        // Two looks, so either would have been marked.
        assertEquals(0, s.ctx.markLostRuns(move.createdAt + 120 * SECOND))
        assertEquals(0, s.ctx.markLostRuns(move.createdAt + 240 * SECOND))
        assertEquals(ok("Blend Batch" to "started", "Move Material" to "started"), s.statuses(id))
        assertNull(s.runs(id).getValue("Blend Batch").lostSeenAt)

        // Swept instance or not, the ending is still processed.
        assertEquals(1, s.process())
        assertEquals("finished", s.statuses(id)["Blend Batch"])
    }

    @Test
    fun `the tick looks for lost runs at most once a minute`() {
        val id = s.enable(ONCE, """[{"workflow":${wf("Blend Batch")}}]""")
        s.fire()
        val blend = s.runs(id).getValue("Blend Batch")
        val tick = ScheduleTick(s.ctx)
        val t = at("10:00", "25")

        assertEquals(0, tick.run(t).lost)
        s.endings.forget(blend.workflowInstanceId!!)

        assertEquals(0, tick.run(t + 59 * SECOND).lost)
        assertEquals("started", s.statuses(id)["Blend Batch"])
        assertNull(s.runs(id).getValue("Blend Batch").lostSeenAt)

        // The first look after a minute; the second a minute after it.
        assertEquals(0, tick.run(t + 60 * SECOND).lost)
        assertEquals(t + 60 * SECOND, s.runs(id).getValue("Blend Batch").lostSeenAt)
        assertEquals(0, tick.run(t + 119 * SECOND).lost)
        assertEquals("started", s.statuses(id)["Blend Batch"])

        assertEquals(1, tick.run(t + 120 * SECOND).lost)
        assertEquals("lost", s.statuses(id)["Blend Batch"])
    }

    // ------------------------------------------------------------------ finishing

    @Test
    fun `a once schedule stays active until the whole tree has ended, then finishes and drops its specs`() {
        val id = s.enable()
        s.fire()
        fun finish() = s.ctx.finishCompletedSchedules(NOW)

        assertNull(s.rowOf(id).nextFireAt)
        assertEquals(0, finish())

        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        s.process()
        assertEquals(0, finish())

        val r1 = s.runs(id)
        s.endRun(r1.getValue("Move Material"), "completed")
        s.endRun(r1.getValue("Clean Equipment"), "completed")
        s.process()
        assertEquals(0, finish())

        s.endRun(r1.getValue("Lab Test"), "completed", mapOf("Result" to "pass"))
        // Ended, but the ending is not processed yet: still open.
        assertEquals(0, finish())
        s.process()
        assertEquals(0, finish())
        assertEquals("active", s.rowOf(id).status)
        for (i in s.itemsOf(id)) assertNotNull(i.specJson)

        s.endRun(s.runs(id).getValue("Release Batch"), "errored")
        s.process()
        assertEquals(1, finish())

        assertEquals("finished", s.rowOf(id).status)
        assertEquals(NOW, s.rowOf(id).endedAt)
        for (i in s.itemsOf(id)) assertNull(i.specJson)
        val events = s.events(id).filter { it.action == "finished" }
        assertEquals(1, events.size)
        assertEquals("system", events[0].actorKind)
        assertNull(events[0].actorName)

        assertEquals(0, finish())
        // Frozen names stay for display.
        assertEquals(WORKFLOWS.sorted(), s.itemsOf(id).map { it.masterName }.sorted())
    }

    /** A once schedule whose only run has ended and been processed. */
    private fun endedOnce(): String {
        val id = s.enable(ONCE, """[{"workflow":${wf("Blend Batch")}}]""")
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        s.process()
        return id
    }

    @ParameterizedTest(name = "{0} keeps a schedule open")
    @ValueSource(strings = ["a pending missed window", "a catch-up being carried out", "a slot still to come"])
    fun `open state keeps a schedule open`(case: String) {
        val id = endedOnce()
        s.setRuntime(id) {
            when (case) {
                "a pending missed window" -> it.copy(missedFrom = at("07:00"), missedTo = at("08:00"))
                "a catch-up being carried out" -> it.copy(catchupMode = "all")
                else -> it.copy(nextFireAt = at("08:00", "20"))
            }
        }
        assertEquals(0, s.ctx.finishCompletedSchedules(NOW))
        assertEquals("active", s.rowOf(id).status)
        s.setRuntime(id) { it.copy(missedFrom = null, missedTo = null, catchupMode = null, nextFireAt = null) }
        assertEquals(1, s.ctx.finishCompletedSchedules(NOW))
        assertEquals("finished", s.rowOf(id).status)
    }

    @ParameterizedTest(name = "a {0} row keeps a schedule open")
    @ValueSource(strings = ["held", "start_requested"])
    fun `a held or start_requested row keeps a schedule open`(status: String) {
        val id = s.enable(ONCE, """[{"workflow":${wf("Blend Batch")}, "chain":[{"workflow":${wf("Move Material")},"triggerOn":["completed"]}]}]""")
        s.fire()
        s.setRuntime(id) { it.copy(status = "paused") }
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        s.process()
        val held = s.runs(id).getValue("Move Material")
        assertEquals("held", held.status)

        // Paused cannot go straight to finished (§6.5's table), held row or not.
        assertEquals(0, s.ctx.finishCompletedSchedules(NOW))
        s.setItemRun(held.copy(status = "skipped_on_resume"))
        assertEquals(0, s.ctx.finishCompletedSchedules(NOW))
        assertEquals("paused", s.rowOf(id).status)

        s.setItemRun(held.copy(status = status))
        s.setRuntime(id) { it.copy(status = "active") }
        assertEquals(0, s.ctx.finishCompletedSchedules(NOW))

        s.setItemRun(held.copy(status = "skipped_on_resume"))
        assertEquals(1, s.ctx.finishCompletedSchedules(NOW))
    }

    @Test
    fun `disabled and failed rows do not hold a schedule open, and a cancelled one is left alone`() {
        val id = s.enable(ONCE, NO_FALLBACK)
        val cancelled = endedOnce()
        s.setRuntime(cancelled) { it.copy(status = "cancelled") }
        s.setDisabled(id, "Move Material")
        s.fire()
        s.endRun(s.runs(id).getValue("Blend Batch"), "completed")
        s.process()
        assertEquals(ok("Blend Batch" to "finished", "Lab Test" to "failed_to_start", "Move Material" to "skipped_disabled"), s.statuses(id))

        assertEquals(1, s.ctx.finishCompletedSchedules(NOW))
        assertEquals("finished", s.rowOf(id).status)
        assertEquals("cancelled", s.rowOf(cancelled).status)
        assertNull(s.rowOf(cancelled).endedAt)
    }

    @Test
    fun `a finish that throws is logged and does not stop the others`() {
        val bad = endedOnce()
        val good = s.enable(ONCE, """[{"workflow":${wf("Move Material")}}]""")
        s.fire()
        s.endRun(s.runs(good).getValue("Move Material"), "completed")
        s.process()
        s.store.failRuntimeUpdate = { it.id == bad }

        assertEquals(1, s.ctx.finishCompletedSchedules(NOW))

        assertEquals("finished", s.rowOf(good).status)
        assertEquals("active", s.rowOf(bad).status)
        assertEquals(1, s.logs.size)
    }

    @Test
    fun `the tick processes endings before firing and finishes after, reporting each`() {
        val once = s.enable(ONCE, """[{"workflow":${wf("Blend Batch")}}]""")
        s.fire()
        val hourly = s.enable(HOURLY, """[{"workflow":${wf("Lab Test")}}]""")
        s.endRun(s.runs(once).getValue("Blend Batch"), "completed")
        val t = at("08:00")

        val r = ScheduleTick(s.ctx).run(t)
        assertEquals(1, r.chains)
        assertEquals(0, r.catchup)
        assertEquals(1, r.fired)
        assertEquals(1, r.finished)

        assertEquals("finished", s.rowOf(once).status)
        assertEquals("active", s.rowOf(hourly).status)
    }

    // ------------------------------------------------------------------ Solo

    /**
     * Review focus 4: four real engine endings (an answered step, Stop, Abort, a script that throws)
     * against all 15 non-empty `triggerOn` subsets, one chained child each.
     */
    @ParameterizedTest(name = "everyEndingAgainstEveryTriggerCombination: {0}")
    @ValueSource(strings = ["completed", "stopped", "aborted", "errored"])
    fun everyEndingAgainstEveryTriggerCombination(ending: String) {
        val f = TickFixture(EngineAdapter(scripts = GraalScriptRunner()))
        f.addWorkflow(10, "Parent Wait", EngineAdapter.waitSpec("Parent-Wait"))
        f.addWorkflow(11, "Parent Script", EngineAdapter.scriptSpec("Parent-Script", "throw new Error('boom');"))
        val endings = listOf("completed", "stopped", "aborted", "errored")
        val subsets = (1 until 16).map { mask -> endings.filterIndexed { i, _ -> mask and (1 shl i) != 0 } }
        val parent = if (ending == "errored") "Parent Script" else "Parent Wait"
        val children = subsets.joinToString(",") { sub ->
            """{"workflow":${wf("Move Material")},"triggerOn":[${sub.joinToString(",") { "\"$it\"" }}]}"""
        }
        val id = f.enable(ONCE, """[{"workflow":${wf(parent)},"chain":[$children]}]""")
        f.fire()
        val run = f.runs(id).getValue(parent)
        val instanceId = run.workflowInstanceId!!
        val engine = f.adapter.engine

        f.adapter.pump()
        when (ending) {
            "completed" -> f.adapter.submitWaiting(instanceId)
            "stopped" -> { assertEquals(SubmitOutcome.Accepted, engine.stop(instanceId)); f.adapter.pump() }
            "aborted" -> { assertEquals(SubmitOutcome.Accepted, engine.abort(instanceId)); f.adapter.pump() }
            "errored" -> Unit
        }
        assertEquals(ending, f.adapter.ending(instanceId)?.finalState)

        assertEquals(1, f.process())

        val items = f.itemsOf(id).filter { it.parentItemId != null }
        assertEquals(15, items.size)
        val byItem = f.memory.read { itemRunsOfOccurrence(run.occurrenceId) }.associateBy { it.itemId }
        for (item in items) {
            val expected = if (ending in item.triggerOn!!) "started" else "not_triggered"
            assertEquals(expected, byItem.getValue(item.id).status, "triggerOn ${item.triggerOn}")
            assertEquals(run.id, byItem.getValue(item.id).parentRunId)
        }
        assertEquals(8, items.count { byItem.getValue(it.id).status == "started" })
        assertEquals(ending, f.memory.read { itemRun(run.id)!! }.finalState)
    }

    @Test
    fun anEmptySourceWithoutFallbackFailsToStart() {
        s.addWorkflow(20, "Lot Source", EngineAdapter.passThroughSpec("Lot-Source", outputs = mapOf("BatchId" to "Lot")), outputs = listOf("BatchId"))
        val id = s.enable(ONCE, """[{"workflow":${wf("Lot Source")},"chain":[
            {"workflow":${wf("Lab Test")},"triggerOn":["completed"],"params":{"BatchId":{"from":"trigger.output","name":"BatchId"}},
             "chain":[{"workflow":${wf("Release Batch")},"triggerOn":$ALL_ENDINGS}]}]}]""")
        s.fire()
        val blend = s.runs(id).getValue("Lot Source")
        s.endRun(blend, "completed")

        assertEquals(1, s.process())

        val lab = s.runs(id).getValue("Lab Test")
        assertEquals("failed_to_start", lab.status)
        assertTrue(blend.runtimeLabel!!.startsWith("RW-"), blend.runtimeLabel)
        assertEquals("BatchId has no value from ${blend.runtimeLabel}", lab.detail)
        // Its own chain does not fire.
        assertEquals(0, s.process())
        assertNull(s.runs(id)["Release Batch"])
    }

    companion object {
        @JvmStatic
        fun endingCases(): List<Arguments> = listOf(
            Arguments.of("completed", mapOf("Move Material" to "started", "Lab Test" to "started", "Clean Equipment" to "started")),
            Arguments.of("stopped", mapOf("Move Material" to "not_triggered", "Lab Test" to "not_triggered", "Clean Equipment" to "started")),
            Arguments.of("aborted", mapOf("Move Material" to "not_triggered", "Lab Test" to "not_triggered", "Clean Equipment" to "started")),
            Arguments.of("errored", mapOf("Move Material" to "not_triggered", "Lab Test" to "not_triggered", "Clean Equipment" to "started")),
        )
    }
}
