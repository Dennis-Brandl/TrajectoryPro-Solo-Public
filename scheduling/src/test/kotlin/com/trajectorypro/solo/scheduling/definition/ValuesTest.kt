package com.trajectorypro.solo.scheduling.definition

import com.trajectorypro.solo.scheduling.recurrence.Slot
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

/**
 * Port of mission-control-db/src/scheduling/values.test.ts, test by test (12 tests), with the
 * reference names. Added (Solo): parseValueSource messages and the toJson round trip.
 */
internal class ValuesTest {
    private fun ctx(trigger: TriggerValues? = null) = ResolveContext(
        slot = Slot(Instant.parse("2026-11-09T12:00:00Z"), 7),
        zone = ZoneId.of("America/Chicago"),
        trigger = trigger,
    )

    private fun trig(inputs: Map<String, String>, outputs: Map<String, String>) = TriggerValues(inputs, outputs)
    private fun ok(vararg v: Pair<String, String>) = Resolved.Ok(linkedMapOf(*v))
    private fun missing(name: String) = Resolved.Missing("$name has no value from the triggering run")

    @Test
    fun `passes a fixed value through`() {
        assertEquals(ok("A" to "QC-7"), resolveParams(mapOf("A" to ValueSource.Fixed("QC-7")), ctx()))
    }

    @Test
    fun `reads a trigger input`() {
        val r = resolveParams(
            mapOf("A" to ValueSource.Trigger(output = false, name = "BatchId", fallback = null)),
            ctx(trig(mapOf("BatchId" to "B1"), emptyMap())),
        )
        assertEquals(ok("A" to "B1"), r)
    }

    @Test
    fun `reads a trigger output`() {
        val r = resolveParams(
            mapOf("A" to ValueSource.Trigger(output = true, name = "Yield", fallback = null)),
            ctx(trig(emptyMap(), mapOf("Yield" to "97"))),
        )
        assertEquals(ok("A" to "97"), r)
    }

    @Test
    fun `uses the fallback for an empty output`() {
        val r = resolveParams(
            mapOf("A" to ValueSource.Trigger(output = true, name = "Yield", fallback = "unknown")),
            ctx(trig(emptyMap(), mapOf("Yield" to ""))),
        )
        assertEquals(ok("A" to "unknown"), r)
    }

    @Test
    fun `uses the fallback for a missing output`() {
        val r = resolveParams(
            mapOf("A" to ValueSource.Trigger(output = true, name = "Yield", fallback = "unknown")),
            ctx(trig(emptyMap(), emptyMap())),
        )
        assertEquals(ok("A" to "unknown"), r)
    }

    @Test
    fun `fails with no fallback on an empty value`() {
        val r = resolveParams(
            mapOf("A" to ValueSource.Trigger(output = false, name = "BatchId", fallback = null)),
            ctx(trig(mapOf("BatchId" to ""), emptyMap())),
        )
        assertEquals(missing("BatchId"), r)
    }

    @Test
    fun `fails when there is no triggering run`() {
        val r = resolveParams(mapOf("A" to ValueSource.Trigger(output = false, name = "BatchId", fallback = null)), ctx(null))
        assertEquals(missing("BatchId"), r)
    }

    @Test
    fun `formats the occurrence date, datetime and number in the schedule zone`() {
        val r = resolveParams(
            linkedMapOf(
                "D" to ValueSource.Occurrence(OccurrenceKind.DATE, null),
                "T" to ValueSource.Occurrence(OccurrenceKind.DATETIME, null),
                "N" to ValueSource.Occurrence(OccurrenceKind.NUMBER, null),
            ),
            ctx(),
        )
        assertEquals(ok("D" to "2026-11-09", "T" to "2026-11-09T06:00", "N" to "7"), r)
    }

    @Test
    fun `builds a template from occurrence placeholders`() {
        val r = resolveParams(mapOf("A" to ValueSource.Template("B-{occurrence.date}-{occurrence.number}", null)), ctx())
        assertEquals(ok("A" to "B-2026-11-09-7"), r)
    }

    @Test
    fun `builds a template with trigger placeholders`() {
        val r = resolveParams(
            mapOf("A" to ValueSource.Template("{trigger.input.BatchId}:{trigger.output.Yield}", null)),
            ctx(trig(mapOf("BatchId" to "B1"), mapOf("Yield" to "97"))),
        )
        assertEquals(ok("A" to "B1:97"), r)
    }

    @Test
    fun `a template with an empty part uses the fallback, else fails`() {
        val t = ctx(trig(emptyMap(), mapOf("Yield" to "")))
        assertEquals(
            ok("A" to "none"),
            resolveParams(mapOf("A" to ValueSource.Template("Y={trigger.output.Yield}", "none")), t),
        )
        assertEquals(
            missing("Yield"),
            resolveParams(mapOf("A" to ValueSource.Template("Y={trigger.output.Yield}", null)), t),
        )
    }

    @Test
    fun `reports the first failing parameter`() {
        val r = resolveParams(
            linkedMapOf(
                "A" to ValueSource.Fixed("x"),
                "B" to ValueSource.Trigger(output = true, name = "Q", fallback = null),
            ),
            ctx(trig(emptyMap(), emptyMap())),
        )
        assertTrue(r is Resolved.Missing)
    }

    // ---- Solo additions: parseValueSource and toJson (values.ts's parse half is covered through
    // definition.test.ts in the reference; these pin its messages and the round trip).

    private fun parse(text: String, allowTrigger: Boolean = true) = parseValueSource(Json.parseToJsonElement(text), allowTrigger)
    private fun messageOf(text: String, allowTrigger: Boolean = true) = parse(text, allowTrigger).exceptionOrNull()?.message

    @Test
    fun `parseValueSource gives the reference messages`() {
        assertEquals("a value source must be an object", messageOf("[]"))
        assertEquals("needs exactly one of value, from, template", messageOf("{}"))
        assertEquals("needs exactly one of value, from, template", messageOf("""{"value":"a","template":"b"}"""))
        assertEquals("unknown key: extra", messageOf("""{"value":"x","extra":1}"""))
        assertEquals("fallback must be text", messageOf("""{"template":"x","fallback":1}"""))
        assertEquals("value must be text", messageOf("""{"value":1}"""))
        assertEquals("template must be text", messageOf("""{"template":1}"""))
        assertEquals("unknown placeholder {occurrence.bogus}", messageOf("""{"template":"x{occurrence.bogus}"}"""))
        assertEquals(
            "{trigger.output.Y} needs a triggering run, which a start-list item does not have",
            messageOf("""{"template":"{trigger.output.Y}"}""", allowTrigger = false),
        )
        assertEquals(
            "trigger.input needs a triggering run, which a start-list item does not have",
            messageOf("""{"from":"trigger.input","name":"X"}""", allowTrigger = false),
        )
        assertEquals("trigger.input needs a name", messageOf("""{"from":"trigger.input"}"""))
        assertEquals("unknown source: occurrence.nope", messageOf("""{"from":"occurrence.nope"}"""))
    }

    @Test
    fun `every value source form round trips through toJson`() {
        val texts = listOf(
            """{"value":"QC-7"}""",
            """{"from":"trigger.input","name":"BatchId","fallback":"x"}""",
            """{"from":"trigger.output","name":"Yield"}""",
            """{"from":"occurrence.date"}""",
            """{"from":"occurrence.datetime","fallback":"f"}""",
            """{"from":"occurrence.number"}""",
            """{"template":"B-{occurrence.date}","fallback":"z"}""",
        )
        for (t in texts) assertEquals(t, parse(t).getOrThrow().toJson().toString())
    }
}
