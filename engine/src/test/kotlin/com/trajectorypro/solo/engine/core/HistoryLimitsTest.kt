package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.store.HistoryRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Plan 9: a History row is fitted to a byte budget, so Android's 2 MB CursorWindow can read it back. */
class HistoryLimitsTest {
    private fun bytes(e: JsonElement) = e.toString().toByteArray(Charsets.UTF_8).size

    private fun entry(i: Int) = ReferenceTraceEntry("step-$i", "COMPLETED", i, null, 1_000L + i, "detail of entry $i ".repeat(5)).toJson()

    private fun row(trace: JsonArray = JsonArray(emptyList()), properties: JsonObject? = null, stepParams: JsonObject? = null) =
        HistoryRow(instanceId = "i", finalState = "completed", finishedAt = 1, trace = trace, properties = properties, stepParams = stepParams)

    @Test
    fun aRowWithinBudgetIsKeptAsItIs() {
        val r = row(JsonArray((1..10).map(::entry)), JsonObject(mapOf("a" to JsonPrimitive("1"))))
        assertSame(r, HistoryLimits.fit(r))
    }

    @Test
    fun aLongTraceKeepsItsFirstEntriesAndItsNewestWithAMarkerBetween() {
        val all = (1..20_000).map(::entry)
        assertTrue(bytes(JsonArray(all)) > 2 * 1024 * 1024)
        val t = HistoryLimits.fit(row(JsonArray(all))).trace
        assertTrue(bytes(t) <= HistoryLimits.TRACE_BYTES, "trace is ${bytes(t)} bytes")
        assertEquals(all.take(200), t.take(200))
        val marker = t[200] as JsonObject
        val tail = t.drop(201)
        val dropped = all.size - 200 - tail.size
        assertTrue(dropped > 0)
        assertEquals("$dropped trace entries left out to keep this record readable", marker["error"]!!.jsonPrimitive.content)
        assertEquals("WARNING", marker["state"]!!.jsonPrimitive.content)
        assertEquals(all.takeLast(tail.size), tail, "the newest entries, in order")
    }

    @Test
    fun aVeryLongValueIsCutOthersAreKept() {
        val long = "x".repeat(300_000) // over VALUES_BYTES: only an over-budget column is cut
        val r = HistoryLimits.fit(row(
            properties = JsonObject(mapOf("big" to JsonPrimitive(long), "small" to JsonPrimitive("ok"))),
            stepParams = JsonObject(mapOf("s1" to JsonObject(mapOf("inputParameters" to JsonObject(mapOf("p" to JsonPrimitive(long))))))),
        ))
        val cut = "x".repeat(HistoryLimits.LONG_TEXT) + "… (cut)"
        assertEquals(cut, r.properties!!["big"]!!.jsonPrimitive.content)
        assertEquals("ok", r.properties!!["small"]!!.jsonPrimitive.content)
        val p = ((r.stepParams!!["s1"] as JsonObject)["inputParameters"] as JsonObject)["p"]!!.jsonPrimitive.content
        assertEquals(cut, p)
    }

    @Test
    fun valuesStillTooLargeAfterCuttingAreLeftOut() {
        val many = JsonObject((1..50_000).associate { "key-$it" to JsonPrimitive("value-$it") })
        val before = bytes(many)
        val r = HistoryLimits.fit(row(properties = many))
        assertEquals(JsonObject(mapOf("_left_out" to JsonPrimitive("$before bytes: too large to keep"))), r.properties)
    }

    @Test
    fun outputsAndStartingParamsCopyingAHugeValueAreFittedToo() {
        val big = "y".repeat(900_000)
        val r = HistoryLimits.fit(
            HistoryRow(
                instanceId = "i", finalState = "completed", finishedAt = 1,
                startingParams = JsonObject(mapOf("Seed" to JsonPrimitive(big))),
                outputs = JsonArray(listOf(1, 2).map { JsonObject(mapOf("name" to JsonPrimitive("Data$it"), "value" to JsonPrimitive(big))) }),
            ),
        )
        assertTrue(bytes(r.outputs!!) <= HistoryLimits.VALUES_BYTES, "outputs ${bytes(r.outputs!!)} bytes")
        assertEquals(listOf("Data1", "Data2"), r.outputs!!.map { (it as JsonObject)["name"]!!.jsonPrimitive.content }, "names kept")
        assertTrue(bytes(r.startingParams!!) <= HistoryLimits.VALUES_BYTES)
        val total = listOfNotNull(r.trace, r.outputs, r.startingParams, r.properties, r.stepParams, r.stepNames).sumOf(::bytes)
        assertTrue(total < 2 * 1024 * 1024 - 64 * 1024, "the row's JSON columns stay under the CursorWindow: $total")
    }

    @Test
    fun oneHugeNewestEntryDoesNotDropTheWholeTail() {
        val all = (1..20_000).map(::entry) +
            ReferenceTraceEntry("last", "ERRORED", 20_001, null, 99_999L, "z".repeat(600_000)).toJson()
        val t = HistoryLimits.fit(row(JsonArray(all))).trace
        assertTrue(bytes(t) <= HistoryLimits.TRACE_BYTES, "trace is ${bytes(t)} bytes")
        val last = t.last() as JsonObject
        assertEquals("last", last["step_oid"]!!.jsonPrimitive.content)
        assertEquals("ERRORED", last["state"]!!.jsonPrimitive.content)
        assertTrue(bytes(last) <= HistoryLimits.ENTRY_BYTES)
        assertEquals(all[all.size - 2], t[t.size - 2], "the entries before it are still kept")
        assertTrue(t.size > 1000, "tail kept, size ${t.size}")
    }

    @Test
    fun aCutNeverSplitsASurrogatePair() {
        val s = "a".repeat(HistoryLimits.LONG_TEXT - 1) + "😀" + "b".repeat(10)
        assertEquals("a".repeat(HistoryLimits.LONG_TEXT - 1) + "… (cut)", HistoryLimits.cutText(s))
        val plain = "c".repeat(HistoryLimits.LONG_TEXT + 5)
        assertEquals("c".repeat(HistoryLimits.LONG_TEXT) + "… (cut)", HistoryLimits.cutText(plain))
    }
}
