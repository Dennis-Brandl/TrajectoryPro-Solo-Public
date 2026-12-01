package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.store.HistoryRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Solo addition (Plan 9): a `runtime_history` row is fitted to a byte budget before it is stored. Android reads a row
 * through a 2 MB CursorWindow, so a larger row (a long loop's trace, a huge property) could never be read back and
 * the record would not open.
 *
 * - [HistoryRow.trace] over [TRACE_BYTES]: the first [HEAD_ENTRIES] entries, one WARNING entry saying how many were
 *   left out, then as many of the newest entries as fit, in order. An entry over [ENTRY_BYTES] first has its long
 *   strings cut; still over, it keeps only its step, state, order and timestamp (so one huge newest entry cannot
 *   push every newer-than-head entry out).
 * - [HistoryRow.properties] / [HistoryRow.stepParams] / [HistoryRow.startingParams] over [VALUES_BYTES]: every string
 *   longer than [LONG_TEXT] is cut to its first [LONG_TEXT] characters + `… (cut)`; still over, the column becomes
 *   `{"_left_out": "{n} bytes: too large to keep"}`.
 * - [HistoryRow.outputs] (which copy property values) over [VALUES_BYTES]: long strings cut the same way; still over,
 *   each output keeps its `name` and its `value` becomes `{n} bytes: too large to keep`.
 */
internal object HistoryLimits {
    const val TRACE_BYTES = 512 * 1024
    const val VALUES_BYTES = 256 * 1024
    const val LONG_TEXT = 2048
    const val HEAD_ENTRIES = 200
    const val ENTRY_BYTES = 16 * 1024
    const val ENTRY_TOO_LARGE = "entry too large to keep"
    private const val CUT = "… (cut)"

    private fun bytes(e: JsonElement): Int = e.toString().toByteArray(Charsets.UTF_8).size

    /** [row] within budget: [row] itself when it already is. */
    fun fit(row: HistoryRow): HistoryRow {
        val trace = fitTrace(row.trace)
        val properties = row.properties?.let(::fitValues)
        val stepParams = row.stepParams?.let(::fitValues)
        val startingParams = row.startingParams?.let(::fitValues)
        val outputs = row.outputs?.let(::fitOutputs)
        if (trace === row.trace && properties === row.properties && stepParams === row.stepParams &&
            startingParams === row.startingParams && outputs === row.outputs
        ) return row
        return row.copy(trace = trace, properties = properties, stepParams = stepParams, startingParams = startingParams, outputs = outputs)
    }

    private fun fitTrace(original: JsonArray): JsonArray {
        if (bytes(original) <= TRACE_BYTES) return original
        val trace = JsonArray(original.map(::fitEntry))
        if (bytes(trace) <= TRACE_BYTES) return trace
        val sizes = trace.map { bytes(it) + 1 } // + its comma
        var used = 2 + 200 // brackets, and room for the marker entry
        val head = ArrayList<JsonElement>()
        for ((i, e) in trace.withIndex()) {
            if (i >= HEAD_ENTRIES || used + sizes[i] > TRACE_BYTES / 2) break
            head += e; used += sizes[i]
        }
        val tail = ArrayDeque<JsonElement>()
        var j = trace.size - 1
        while (j >= head.size && used + sizes[j] <= TRACE_BYTES) { tail.addFirst(trace[j]); used += sizes[j]; j-- }
        val left = trace.size - head.size - tail.size
        val firstLeftOut = trace[head.size] as? JsonObject
        val marker = JsonObject(linkedMapOf(
            "step_oid" to JsonPrimitive(""),
            "state" to JsonPrimitive("WARNING"),
            "order" to (firstLeftOut?.get("order") ?: JsonPrimitive(head.size)),
            "timestamp" to (firstLeftOut?.get("timestamp") ?: JsonPrimitive(0)),
            "error" to JsonPrimitive("$left trace entries left out to keep this record readable"),
        ))
        return JsonArray(head + marker + tail)
    }

    private fun fitEntry(e: JsonElement): JsonElement {
        if (bytes(e) <= ENTRY_BYTES) return e
        val cut = cutLong(e)
        if (bytes(cut) <= ENTRY_BYTES) return cut
        val o = e as? JsonObject ?: return JsonPrimitive(ENTRY_TOO_LARGE)
        return JsonObject(LinkedHashMap<String, JsonElement>().apply {
            for (k in listOf("step_oid", "state", "order", "timestamp")) o[k]?.let { put(k, cutLong(it)) }
            put("error", JsonPrimitive(ENTRY_TOO_LARGE))
        })
    }

    /** The first [LONG_TEXT] characters, one fewer when the cut would split a surrogate pair. */
    internal fun cutText(s: String): String {
        var n = LONG_TEXT
        if (Character.isHighSurrogate(s[n - 1]) && Character.isLowSurrogate(s[n])) n--
        return s.substring(0, n) + CUT
    }

    private fun fitValues(o: JsonObject): JsonObject {
        val before = bytes(o)
        if (before <= VALUES_BYTES) return o
        val cut = cutLong(o) as JsonObject
        if (bytes(cut) <= VALUES_BYTES) return cut
        return JsonObject(mapOf("_left_out" to JsonPrimitive("$before bytes: too large to keep")))
    }

    private fun fitOutputs(a: JsonArray): JsonArray {
        if (bytes(a) <= VALUES_BYTES) return a
        val cut = cutLong(a) as JsonArray
        if (bytes(cut) <= VALUES_BYTES) return cut
        return JsonArray(a.map { o ->
            val obj = o as? JsonObject ?: return@map JsonPrimitive("left out")
            JsonObject(linkedMapOf(
                "name" to (obj["name"] ?: JsonPrimitive("")),
                "value" to JsonPrimitive("${bytes(obj["value"] ?: JsonPrimitive(""))} bytes: too large to keep"),
            ))
        })
    }

    private fun cutLong(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { cutLong(it.value) })
        is JsonArray -> JsonArray(e.map(::cutLong))
        is JsonPrimitive -> if (e.isString && e.content.length > LONG_TEXT) JsonPrimitive(cutText(e.content)) else e
    }
}
