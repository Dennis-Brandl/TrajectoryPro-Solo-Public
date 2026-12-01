package com.trajectorypro.solo.scheduling.definition

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Port of mission-control-db/src/scheduling/definition.test.ts, test by test (23 tests), with the
 * reference names (a `.` the JVM does not allow in a method name is dropped; [DisplayName] keeps the
 * exact text). Adapted for S1: a workflow is `{oid, name, version?}`, so the reference's `wf(name)`
 * gives `{oid: "oid-<name>", name}`. Added (Solo): the three tests at the end.
 */
internal class DefinitionTest {
    private fun toJson(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is List<*> -> JsonArray(v.map { toJson(it) })
        is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k as String to toJson(x) })
        else -> error("unsupported $v")
    }

    private fun obj(vararg p: Pair<String, Any?>): JsonObject = toJson(linkedMapOf(*p)) as JsonObject

    private val recurrence = obj("type" to "once", "at" to "2026-11-10T06:00")
    private fun def(items: Any?, vararg extra: Pair<String, Any?>): JsonObject =
        obj("name" to "S", "recurrence" to recurrence, "items" to items, *extra)

    private fun wf(name: String = "W") = obj("workflow" to obj("oid" to "oid-$name", "name" to name))
    private fun with(base: JsonObject, vararg extra: Pair<String, Any?>) = JsonObject(base + obj(*extra))
    private fun chained(name: String, vararg extra: Pair<String, Any?>) =
        with(with(wf(name), "triggerOn" to listOf("completed")), *extra)

    private fun problemsOf(input: JsonElement): List<DefinitionProblem> = when (val r = parseScheduleDefinition(input)) {
        is DefinitionParse.Ok -> emptyList()
        is DefinitionParse.Invalid -> r.problems
    }

    private fun isOk(input: JsonElement) = parseScheduleDefinition(input) is DefinitionParse.Ok

    /** One start-list item with a single chained child per level below it. */
    private fun deep(levels: Int): JsonObject {
        var node = if (levels == 1) wf("L1") else chained("L$levels")
        for (i in levels - 1 downTo 1) {
            node = with(if (i == 1) wf("L1") else chained("L$i"), "chain" to listOf(node))
        }
        return node
    }

    private fun has(p: List<DefinitionProblem>, path: String, code: String) =
        assertTrue(p.any { it.path == path && it.code == code }, "no $code at $path in $p")

    @Test
    fun `accepts the spec example shape`() {
        val r = parseScheduleDefinition(
            def(
                listOf(
                    with(
                        wf("Blend Batch"),
                        "params" to obj("BatchId" to obj("value" to "B-1"), "N" to obj("template" to "B-{occurrence.date}")),
                        "chain" to listOf(
                            obj(
                                "workflow" to obj("oid" to "o2", "name" to "Lab Test", "version" to "2.0"),
                                "triggerOn" to listOf("completed", "errored"),
                                "params" to obj("BatchId" to obj("from" to "trigger.input", "name" to "BatchId", "fallback" to "x")),
                            ),
                        ),
                    ),
                ),
                "description" to "d",
            ),
        )
        assertTrue(r is DefinitionParse.Ok)
        r as DefinitionParse.Ok
        assertEquals("S", r.value.name)
        assertEquals("2.0", r.value.items[0].chain[0].workflow.version)
    }

    @Test
    fun `accepts 100 items and 8 levels`() {
        val items = (0 until 100).map { wf("W$it") }
        assertTrue(isOk(def(items)))
        assertTrue(isOk(def(listOf(deep(8)))))
    }

    @Test
    fun `rejects 101 items, counting chained ones`() {
        val items = (0 until 101).map { wf("W$it") }
        assertTrue(problemsOf(def(items)).any { it.code == "TOO_MANY_ITEMS" })
        val nested = listOf(with(wf("A"), "chain" to (0 until 100).map { chained("C$it") }))
        assertTrue(problemsOf(def(nested)).any { it.code == "TOO_MANY_ITEMS" })
    }

    @Test
    fun `rejects 9 levels`() {
        assertTrue(problemsOf(def(listOf(deep(9)))).any { it.code == "TOO_DEEP" })
    }

    @Test
    fun `rejects a chained item with no triggerOn, or an empty one`() {
        has(problemsOf(def(listOf(with(wf(), "chain" to listOf(wf("B")))))), "items[0].chain[0].triggerOn", "TRIGGER_ON_REQUIRED")
        has(
            problemsOf(def(listOf(with(wf(), "chain" to listOf(chained("B", "triggerOn" to emptyList<String>())))))),
            "items[0].chain[0].triggerOn",
            "TRIGGER_ON_REQUIRED",
        )
    }

    @Test
    fun `rejects an unknown ending`() {
        val p = problemsOf(def(listOf(with(wf(), "chain" to listOf(chained("B", "triggerOn" to listOf("completed", "exploded")))))))
        has(p, "items[0].chain[0].triggerOn[1]", "TRIGGER_ON_INVALID")
    }

    @Test
    fun `rejects triggerOn on a start-list item`() {
        val p = problemsOf(def(listOf(with(wf(), "triggerOn" to listOf("completed")))))
        assertTrue(p.any { it.path == "items[0].triggerOn" })
    }

    @Test
    @DisplayName("rejects trigger.* sources and placeholders on a start-list item")
    fun `rejects trigger sources and placeholders on a start-list item`() {
        val p = problemsOf(
            def(
                listOf(
                    with(
                        wf(),
                        "params" to obj(
                            "A" to obj("from" to "trigger.input", "name" to "X"),
                            "B" to obj("template" to "{trigger.output.Y}"),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(listOf("items[0].params.A", "items[0].params.B"), p.map { it.path })
    }

    @Test
    fun `rejects unknown value-source keys and unknown placeholders`() {
        val p = problemsOf(
            def(
                listOf(
                    with(
                        wf(),
                        "params" to obj(
                            "A" to obj("value" to "x", "extra" to 1),
                            "B" to obj("template" to "x{occurrence.bogus}"),
                            "C" to obj("from" to "occurrence.nope"),
                            "D" to obj("from" to "trigger.input"),
                            "E" to obj(),
                            "F" to obj("value" to 1),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(listOf("A", "B", "C", "D", "E", "F").map { "items[0].params.$it" }, p.map { it.path })
    }

    @Test
    fun `returns every problem together with full paths`() {
        val p = problemsOf(
            obj(
                "name" to "",
                "recurrence" to obj("type" to "nope"),
                "items" to listOf(
                    obj(
                        "workflow" to obj("oid" to "o", "name" to "A"),
                        "chain" to listOf(
                            chained("B"),
                            chained("C", "params" to obj("BatchId" to obj("from" to "bogus", "name" to "x"))),
                        ),
                    ),
                ),
            ),
        )
        val paths = p.map { it.path }
        assertTrue("name" in paths)
        assertTrue("recurrence" in paths)
        assertTrue("items[0].chain[1].params.BatchId" in paths)
    }

    @Test
    fun `applies the every caps through the recurrence`() {
        val r = obj("type" to "interval", "every" to 525_601, "unit" to "minutes", "startAt" to "2026-11-10T06:00")
        assertEquals(listOf("recurrence"), problemsOf(with(def(listOf(wf())), "recurrence" to r)).map { it.path })
    }

    @Test
    fun `rejects non-object input and missing items`() {
        assertFalse(isOk(JsonNull))
        assertTrue(problemsOf(def(emptyList<Any>())).isNotEmpty())
        assertTrue(problemsOf(obj("name" to "x", "recurrence" to recurrence)).isNotEmpty())
    }

    // ---- parseScheduleDefinition refuses unknown fields

    private fun rows(input: JsonElement) = problemsOf(input).filter { it.code == "UNKNOWN_FIELD" }.map { it.path }

    @Test
    fun `at the top, on items at any depth, on workflow, one row per field`() {
        assertEquals(listOf("nmae", "itemz"), rows(def(listOf(wf()), "nmae" to "x", "itemz" to emptyList<Any>())))
        assertEquals(
            listOf("items[0].parms", "items[0].chains"),
            rows(def(listOf(with(wf(), "parms" to obj(), "chains" to emptyList<Any>())))),
        )
        assertEquals(
            listOf("items[0].workflow.versoin"),
            rows(def(listOf(obj("workflow" to obj("oid" to "o", "name" to "W", "versoin" to "1"))))),
        )
        assertEquals(
            listOf("items[0].chain[0].parms"),
            rows(def(listOf(with(wf(), "chain" to listOf(chained("C", "parms" to obj())))))),
        )
    }

    @Test
    fun `in the recurrence and its range, with the recurrence path`() {
        val daily = obj(
            "type" to "daily", "every" to 1, "weekdayOnly" to true, "times" to listOf("06:00"),
            "range" to obj("startDate" to "2026-11-01", "noEnd" to true, "rangee" to 1),
        )
        assertEquals(listOf("recurrence.weekdayOnly", "recurrence.range.rangee"), rows(with(def(listOf(wf())), "recurrence" to daily)))
    }

    @Test
    fun `keeps the other problems alongside them`() {
        val codes = problemsOf(
            obj("name" to "", "recurrence" to obj("type" to "once", "at" to "bad", "extra" to 1), "items" to listOf(wf())),
        ).map { it.code }
        assertTrue(codes.containsAll(listOf("NAME_REQUIRED", "UNKNOWN_FIELD", "RECURRENCE_INVALID")), "$codes")
        assertEquals(
            emptyList<DefinitionProblem>(),
            problemsOf(
                obj("name" to "S", "recurrence" to obj("type" to "once", "at" to "2026-11-10T06:00", "extra" to 1), "items" to listOf(wf())),
            ).filter { it.code == "RECURRENCE_INVALID" },
        )
    }

    // ---- parseScheduleDefinition refuses NUL characters

    @Test
    fun `names the place of each, in values and in keys`() {
        val body = def(
            listOf(obj("workflow" to obj("oid" to "o", "name" to "W"), "params" to obj("P\u0000" to obj("value" to "x"), "Q" to obj("value" to "a\u0000")))),
            "description" to "b\u0000",
        )
        val paths = problemsOf(body).filter { it.code == "TEXT_INVALID" }.map { it.path }
        assertTrue(paths.containsAll(listOf("description", "items[0].params.Q.value")), "$paths")
        assertEquals(3, paths.size)
    }

    @Test
    fun `leaves a backslash followed by u0000 alone`() {
        assertTrue(isOk(with(def(listOf(wf())), "description" to "C:\\u0000")))
    }

    // ---- parseScheduleDefinition refuses lone surrogates

    @Test
    fun `names the place of each, in values and in keys, with TEXT_INVALID`() {
        val body = with(
            def(
                listOf(obj("workflow" to obj("oid" to "o", "name" to "W\ud800"), "params" to obj("P\udc00" to obj("value" to "x"), "Q" to obj("value" to "a\ud800b")))),
            ),
            "name" to "\udc00S",
        )
        val paths = problemsOf(body).filter { it.code == "TEXT_INVALID" }.map { it.path }
        assertTrue(paths.containsAll(listOf("name", "items[0].workflow.name", "items[0].params.Q.value")), "$paths")
        assertEquals(4, paths.size)
    }

    @Test
    fun `keeps a real surrogate pair`() {
        assertTrue(isOk(with(def(listOf(wf("Mix \ud83d\ude00"))), "description" to "\ud83d\ude00")))
    }

    // ---- parseScheduleDefinition stops on a hostile body

    private fun nestedArrays(n: Int): JsonElement {
        var e: JsonElement = JsonArray(emptyList())
        repeat(n - 1) { e = JsonArray(listOf(e)) }
        return e
    }

    private fun nestedObjects(n: Int): JsonElement {
        var e: JsonElement = JsonPrimitive(1)
        repeat(n) { e = JsonObject(mapOf("a" to e)) }
        return e
    }

    private fun refusedAsTooDeep(input: JsonElement) {
        val r = parseScheduleDefinition(input)
        assertTrue(r is DefinitionParse.Invalid)
        assertTrue((r as DefinitionParse.Invalid).problems.any { it.code == "NESTED_TOO_DEEP" })
    }

    @Test
    fun `refuses 10,000 levels of nesting wherever they sit, without a stack overflow`() {
        for (deep in listOf(nestedArrays(10_000), nestedObjects(10_000))) {
            refusedAsTooDeep(with(def(listOf(wf())), "description" to deep))
            refusedAsTooDeep(with(def(listOf(wf())), "bogus" to deep))
            refusedAsTooDeep(def(listOf(with(wf(), "params" to obj("P" to deep)))))
            refusedAsTooDeep(def(listOf(with(wf(), "chain" to listOf(chained("C", "triggerOn" to listOf(deep)))))))
            refusedAsTooDeep(
                with(
                    def(listOf(wf())),
                    "recurrence" to obj(
                        "type" to "daily", "every" to 1, "times" to listOf(deep),
                        "range" to obj("startDate" to "2026-11-01", "noEnd" to true),
                    ),
                ),
            )
        }
    }

    @Test
    fun `allows 64 levels and refuses the 65th as nesting`() {
        // The body is level 1 and `bogus` adds a level, so an array of depth n reaches level n + 1.
        fun codes(n: Int) = problemsOf(with(def(listOf(wf())), "bogus" to nestedArrays(n))).map { it.code }
        assertFalse("NESTED_TOO_DEEP" in codes(63))
        assertTrue("NESTED_TOO_DEEP" in codes(64))
    }

    @Test
    fun `stops after 20 problems, whatever kind they are`() {
        val many = (0 until 5000).map { "bad$it" to "x" }.toTypedArray()
        assertEquals(20, problemsOf(def(listOf(wf()), *many)).size)
        val nuls = (0 until 5000).map { "a\u0000" }
        assertEquals(20, problemsOf(with(def(listOf(wf())), "description" to nuls)).size)
        val items = (0 until 5000).map { obj() }
        assertEquals(20, problemsOf(def(items)).size)
    }

    @Test
    fun `20 problems found first do not let a deep value through to the rest of the checks`() {
        val nuls = (0 until 20).map { "a\u0000" }
        val trigger = chained("C", "triggerOn" to listOf(nestedArrays(10_000)))
        // description comes first, so the walk stops on its problems before it reaches items.
        val body = JsonObject(obj("description" to nuls) + def(listOf(with(wf(), "chain" to listOf(trigger)))))
        assertEquals(List(20) { "TEXT_INVALID" }, problemsOf(body).map { it.code })
    }

    // ---- Solo additions (S1, S10)

    private fun parseText(text: String) = parseScheduleDefinition(Json.parseToJsonElement(text))

    @Test
    fun `a workflow needs an oid`() {
        val body = obj("name" to "S", "recurrence" to recurrence, "items" to listOf(obj("workflow" to obj("name" to "A"))))
        has(problemsOf(body), "items[0].workflow.oid", "DEFINITION_INVALID")
    }

    @Test
    fun `the frozen name and an optional version are kept`() {
        val text = """{"name":"S","description":"d","recurrence":{"type":"once","at":"2026-11-10T06:00"},""" +
            """"items":[{"workflow":{"oid":"o1","name":"Blend","version":"1.2.0"},"params":{"A":{"value":"x"}},""" +
            """"chain":[{"workflow":{"oid":"o2","name":"Lab"},"triggerOn":["completed","errored"],""" +
            """"params":{"B":{"from":"trigger.input","name":"A","fallback":"f"}}}]}]}"""
        val r = parseText(text)
        assertTrue(r is DefinitionParse.Ok, "$r")
        r as DefinitionParse.Ok
        assertEquals(WorkflowRef("o1", "Blend", "1.2.0"), r.value.items[0].workflow)
        assertEquals(WorkflowRef("o2", "Lab", null), r.value.items[0].chain[0].workflow)
        assertEquals(text, r.value.toJson().toString())
    }

    @Test
    fun `manual and runOnce are not schedule patterns`() {
        for (rec in listOf(obj("type" to "manual"), obj("type" to "runOnce", "at" to "2026-11-10T06:00"))) {
            val p = problemsOf(with(def(listOf(wf())), "recurrence" to rec))
            assertEquals(listOf("recurrence"), p.map { it.path })
            assertEquals("RECURRENCE_INVALID", p[0].code)
        }
    }
}
