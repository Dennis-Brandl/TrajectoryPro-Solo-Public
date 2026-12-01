package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.RunEnding
import com.trajectorypro.solo.engine.store.HistoryRow
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Plan 6 (Scheduling) hooks in `:engine` (S5, S9): a scheduled run carries its soft link to the
 * schedule item run and its schedule label; [com.trajectorypro.solo.engine.core.MissionEngine.runEnding]
 * reads how a run ended from runtime_history; runs created in one transaction start in creation order.
 */
internal class ScheduleHooksTest : ControlTestBase() {

    /** One starting parameter `p` and one output `Out` (= `Result.Out`, "x"). */
    private fun paramSpec(oid: String) = spec(oid,
        listOf(step("start", "START"), step("end", "END")),
        chain("start", "end"),
        """"starting_parameter_specifications":[{"id":"p","default_value":"","value_type":"literal"}],""" +
            """"value_property_specifications":[{"name":"Result","entries":[{"name":"Out","value":"x"}]}],""" +
            """"output_parameter_specifications":[{"id":"Out","target":"Result.Out"}]""")

    private fun waitSpec(oid: String) = spec(oid,
        listOf(step("start", "START"), step("ask", "USER_INTERACTION"), step("end", "END")),
        chain("start", "ask", "end"))

    @Test
    fun aScheduledRunCarriesItsLinkAndLabelIntoHistory() {
        val id = engine.createInstance(
            paramSpec("wf-sched-hook"), mapOf("p" to "v"),
            triggeredBy = "schedule", scheduleItemRunId = "ir-1", scheduleLabel = "RS-1 / occurrence 2",
        )
        pump()
        val row = inst(id)
        assertEquals("completed", row.status)
        assertEquals("schedule", row.triggeredBy)
        assertEquals("ir-1", row.scheduleItemRunId)
        assertEquals("RS-1 / occurrence 2", row.scheduleLabel)
        assertEquals("RS-1 / occurrence 2", engine.historyOfInstance(id)!!.scheduleLabel)
        assertEquals(
            RunEnding("completed", mapOf("p" to "v"), mapOf("Out" to "x"), clock.nowMs, row.runtimeLabel, clock.nowMs),
            engine.runEnding(id),
        )
        val history = engine.historyOfInstance(id)!!
        assertEquals(history.startedAt, engine.runEnding(id)!!.startedAt)
        assertEquals(row.startedAt, history.startedAt)
        assertTrue(engine.instanceExists(id))
    }

    @Test
    fun aManualRunHasNoScheduleLinkAndItsEndingHasEmptyMapsWhenNothingWasDeclared() {
        val id = start(spec("wf-plain", listOf(step("start", "START"), step("end", "END")), chain("start", "end")))
        assertNull(inst(id).scheduleItemRunId)
        assertNull(inst(id).scheduleLabel)
        assertEquals("manual", inst(id).triggeredBy)
        val ending = engine.runEnding(id)!!
        assertEquals("completed", ending.finalState)
        assertEquals(emptyMap<String, String>(), ending.startingParams)
        assertEquals(emptyMap<String, String>(), ending.outputs)
    }

    /** R18: a JSON-null output or starting value is "" for a chain trigger (the reference's asValues null -> ""), not "null". */
    @Test
    fun aJsonNullOutputOrStartingValueEndsAsTheEmptyString() {
        val h = HistoryRow(
            instanceId = "i-1", finalState = "completed",
            startingParams = buildJsonObject {
                put("p", JsonNull)
                put("q", JsonPrimitive(2))
            },
            outputs = buildJsonArray {
                add(buildJsonObject { put("name", JsonPrimitive("Out")); put("value", JsonNull) })
                add(buildJsonObject { put("name", JsonPrimitive("Two")); put("value", JsonPrimitive("null")) })
            },
            finishedAt = 5L,
        )
        val ending = RunEnding.of(h)
        assertEquals(mapOf("p" to "", "q" to "2"), ending.startingParams)
        assertEquals(mapOf("Out" to "", "Two" to "null"), ending.outputs)
    }

    @Test
    fun runEndingIsNullWhileTheRunIsLive() {
        val id = start(waitSpec("wf-live"))
        assertEquals("running", status(id))
        assertNull(engine.runEnding(id))
        assertTrue(engine.instanceExists(id))
    }

    @Test
    fun instanceExistsIsFalseForAnUnknownId() {
        assertFalse(engine.instanceExists("00000000-0000-0000-0000-000000000000"))
        assertNull(engine.runEnding("00000000-0000-0000-0000-000000000000"))
    }

    /** S5: runs created in one unit share `queuedAt`; `runtimeNumber` keeps creation order, so they start A, B, C. */
    @Test
    fun listOrderIsStartOrderWithinOneTransaction() {
        val ids = store.transaction {
            listOf("wf-a", "wf-b", "wf-c").map { engine.createInstance(waitSpec(it), emptyMap(), triggeredBy = "schedule") }
        }
        val (a, b, c) = ids
        assertEquals(1, ids.map { inst(it).queuedAt }.toSet().size)
        assertTrue(inst(a).runtimeNumber < inst(b).runtimeNumber && inst(b).runtimeNumber < inst(c).runtimeNumber)

        // One cycle per run, with the clock moving between them, so startedAt records the claim order.
        repeat(3) {
            advance(1)
            assertTrue(engine.runOnce())
        }
        val claimOrder = ids.sortedBy { inst(it).startedAt!! }
        assertEquals(listOf(a, b, c), claimOrder)
        assertEquals(3, ids.map { inst(it).startedAt }.toSet().size)

        val listed = engine.liveRuns()
            .sortedWith(compareBy({ it.startedAt }, { inst(it.instanceId).runtimeNumber }))
            .map { it.instanceId }
        assertEquals(listOf(a, b, c), listed)
    }
}
