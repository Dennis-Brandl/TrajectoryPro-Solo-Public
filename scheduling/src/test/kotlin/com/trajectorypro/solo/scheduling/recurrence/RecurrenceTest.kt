package com.trajectorypro.solo.scheduling.recurrence

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Port of mission-control-db/src/scheduling/recurrence.test.ts, test by test. The reference's
 * `describe` blocks are the section comments; names are the reference names (a `:` the JVM does
 * not allow in a method name is written `h`, and [DisplayName] keeps the exact reference text).
 *
 * Adapted: `rejects an unknown zone` - a zone is a [ZoneId] here, so the unknown zone is refused
 * when the [ZoneId] is made (DateTimeException), before any recurrence function sees it.
 * Added (Solo): [manualAndRunOnceAreUnknownTypes] (S10) and the R1 / round-trip cases at the end.
 */
internal class RecurrenceTest {
    private val zone = ZoneId.of("America/Chicago")
    private fun d(iso: String): Instant = Instant.parse(iso)

    private fun rec(input: String): Recurrence = rec(j(input))
    private fun rec(input: JsonElement): Recurrence = when (val p = parseRecurrence(input)) {
        is RecurrenceParse.Ok -> p.value
        is RecurrenceParse.Invalid -> error(p.problems.joinToString("; "))
    }

    /** Repeated nextOccurrence from `after`, up to `count` slots. */
    private fun run(r: Recurrence, after: String, count: Int): List<Slot> {
        val out = mutableListOf<Slot>()
        var cur = d(after)
        for (i in 0 until count) {
            val s = nextOccurrence(r, zone, cur) ?: break
            out += s
            cur = s.at
        }
        return out
    }

    private fun utc(ss: List<Slot>) = ss.map { it.at.toString().replace(":00Z", "Z") }
    private val dayFmt = DateTimeFormatter.ofPattern("uuuu-MM-dd")
    private val dayTimeFmt = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
    private fun local(ss: List<Slot>) = ss.map { it.at.atZone(zone).format(dayFmt) }
    private fun localTime(ss: List<Slot>) = ss.map { it.at.atZone(zone).format(dayTimeFmt) }

    private fun weekly(range: String) = j("""{"type":"weekly","every":2,"days":["mon","thu"],"times":["06:00"],"range":$range}""")
    private val lastFriday = j(
        """{"type":"monthly","every":1,"ordinal":"last","weekday":"fri","times":["18:00"],
           "range":{"startDate":"2026-11-01","endAfter":6}}""",
    )

    private fun invalid(p: RecurrenceParse): RecurrenceParse.Invalid {
        assertTrue(p is RecurrenceParse.Invalid, "expected Invalid, got $p")
        return p as RecurrenceParse.Invalid
    }
    private fun ok(p: RecurrenceParse) = p is RecurrenceParse.Ok

    // ── nextOccurrence ──

    @Test
    @DisplayName("every 4 hours from Nov 9 06:00")
    fun `every 4 hours from Nov 9 06h00`() {
        val r = rec("""{"type":"interval","every":4,"unit":"hours","startAt":"2026-11-09T06:00"}""")
        val s = run(r, "2026-11-08T00:00:00Z", 3)
        assertEquals(listOf("2026-11-09T12:00Z", "2026-11-09T16:00Z", "2026-11-09T20:00Z"), utc(s))
        assertEquals(listOf(1, 2, 3), s.map { it.number })
    }

    @Test
    fun `weekdays at three shift starts`() {
        val r = rec(
            """{"type":"daily","weekdaysOnly":true,"times":["06:00","14:00","22:00"],
               "range":{"startDate":"2026-11-09","noEnd":true}}""",
        )
        assertEquals(
            listOf("2026-11-09T12:00Z", "2026-11-09T20:00Z", "2026-11-10T04:00Z", "2026-11-10T12:00Z"),
            utc(run(r, "2026-11-08T00:00:00Z", 4)),
        )
    }

    @Test
    fun `weekdays skip the weekend`() {
        val r = rec(
            """{"type":"daily","weekdaysOnly":true,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""",
        )
        assertEquals(listOf("2026-11-16", "2026-11-17"), local(run(r, "2026-11-13T18:00:00Z", 2)))
    }

    @Test
    fun `every 2 weeks, mon+thu`() {
        val r = rec(weekly("""{"startDate":"2026-11-09","noEnd":true}"""))
        assertEquals(
            listOf("2026-11-09", "2026-11-12", "2026-11-23", "2026-11-26", "2026-12-07"),
            local(run(r, "2026-11-08T00:00:00Z", 5)),
        )
    }

    @Test
    fun `weekly with a mid-week startDate skips earlier days of that week`() {
        val r = rec(weekly("""{"startDate":"2026-11-11","noEnd":true}"""))
        assertEquals(listOf("2026-11-12", "2026-11-23"), local(run(r, "2026-11-08T00:00:00Z", 2)))
    }

    @Test
    fun `last Friday of the month, six times, then null`() {
        val r = rec(lastFriday)
        val s = run(r, "2026-10-01T00:00:00Z", 10)
        assertEquals(
            listOf("2026-11-27", "2026-12-25", "2027-01-29", "2027-02-26", "2027-03-26", "2027-04-30"),
            local(s),
        )
        assertNull(nextOccurrence(r, zone, s[5].at))
    }

    @Test
    fun `slot numbers do not depend on where the search starts`() {
        val s = nextOccurrence(rec(lastFriday), zone, d("2026-12-01T00:00:00Z"))
        assertNotNull(s)
        assertEquals(listOf("2026-12-25"), local(listOf(s!!)))
        assertEquals(2, s.number)
    }

    @Test
    fun `day 31 falls on the last day of short months`() {
        val r = rec(
            """{"type":"monthly","every":1,"dayOfMonth":31,"times":["08:00"],"range":{"startDate":"2027-01-01","noEnd":true}}""",
        )
        assertEquals(listOf("2027-01-31", "2027-02-28", "2027-03-31"), local(run(r, "2026-12-31T00:00:00Z", 3)))
    }

    @Test
    fun `yearly first Monday of November`() {
        val r = rec(
            """{"type":"yearly","every":1,"month":11,"ordinal":"first","weekday":"mon","times":["07:00"],
               "range":{"startDate":"2026-11-01","noEnd":true}}""",
        )
        assertEquals(listOf("2027-11-01", "2028-11-06"), local(run(r, "2026-11-08T00:00:00Z", 2)))
    }

    @Test
    fun `yearly Feb 29 falls on Feb 28 in other years`() {
        val r = rec(
            """{"type":"yearly","every":1,"month":2,"dayOfMonth":29,"times":["08:00"],
               "range":{"startDate":"2027-01-01","noEnd":true}}""",
        )
        assertEquals(listOf("2027-02-28", "2028-02-29"), local(run(r, "2027-01-01T00:00:00Z", 2)))
    }

    @Test
    fun `once fires once, then null`() {
        val r = rec("""{"type":"once","at":"2026-11-10T09:30"}""")
        val s = run(r, "2026-11-08T00:00:00Z", 3)
        assertEquals(listOf("2026-11-10T15:30Z"), utc(s))
        assertNull(nextOccurrence(r, zone, d("2026-11-10T15:30:00Z")))
    }

    @Test
    fun `is strictly after`() {
        val r = rec("""{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-09T06:00"}""")
        assertEquals(d("2026-11-09T13:00:00.000Z"), nextOccurrence(r, zone, d("2026-11-09T12:00:00Z"))!!.at)
    }

    @Test
    fun `a daily time in the spring-forward gap fires at the gap end`() {
        val r = rec("""{"type":"daily","every":1,"times":["02:30"],"range":{"startDate":"2027-03-01","noEnd":true}}""")
        val s = nextOccurrence(r, zone, d("2027-03-13T12:00:00Z"))!!
        assertEquals(d("2027-03-14T08:00:00.000Z"), s.at) // 03:00 CDT
        assertEquals(listOf("2027-03-14 03:00"), localTime(listOf(s)))
        // The reference's "first valid moment after the gap" is the gap's end, 03:00, not
        // ZonedDateTime.ofLocal's "shifted by the gap length", 03:30.
        val ofLocal = LocalDateTime.parse("2027-03-14T02:30").atZone(zone).toInstant()
        assertEquals(d("2027-03-14T08:30:00Z"), ofLocal)
    }

    @Test
    fun `a daily time repeated by clocks going back fires only the first time`() {
        val r = rec("""{"type":"daily","every":1,"times":["01:30"],"range":{"startDate":"2027-11-01","noEnd":true}}""")
        val s = run(r, "2027-11-06T12:00:00Z", 2)
        assertEquals(listOf("2027-11-07T06:30Z", "2027-11-08T07:30Z"), utc(s))
    }

    @Test
    fun `every 1 hour keeps 60 minutes across the clock change`() {
        val r = rec("""{"type":"interval","every":1,"unit":"hours","startAt":"2027-03-13T00:00"}""")
        val s = run(r, "2027-03-13T12:00:00Z", 30)
        assertEquals(30, s.size)
        for (i in 1 until s.size) {
            assertEquals(3_600_000L, s[i].at.toEpochMilli() - s[i - 1].at.toEpochMilli())
        }
    }

    @ParameterizedTest(name = "monthly {0} in Nov 2026")
    @MethodSource("monthlyRules")
    fun `monthly rule in Nov 2026`(name: String, rule: String, expected: String) {
        val r = rec(
            j("""{"type":"monthly","every":1,"times":["09:00"],"range":{"startDate":"2026-11-01","noEnd":true}}""") + j(rule),
        )
        assertEquals(listOf(expected), local(run(r, "2026-10-31T00:00:00Z", 1)))
    }

    @Test
    fun `endBy is inclusive`() {
        val r = rec(
            """{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","endBy":"2026-11-10"}}""",
        )
        assertEquals(listOf("2026-11-09", "2026-11-10"), local(run(r, "2026-11-08T00:00:00Z", 5)))
    }

    @Test
    fun `interval honours endAfter`() {
        val r = rec(
            """{"type":"interval","every":30,"unit":"minutes","startAt":"2026-11-09T06:00","range":{"endAfter":2}}""",
        )
        assertEquals(2, run(r, "2026-11-08T00:00:00Z", 5).size)
    }

    // ── parseRecurrence ──

    private val daily = j("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""")

    @Test
    fun `accepts a valid pattern`() {
        assertTrue(ok(parseRecurrence(daily)))
    }

    @ParameterizedTest(name = "rejects {0}")
    @MethodSource("rejected")
    fun `rejects`(name: String, input: JsonElement) {
        val p = invalid(parseRecurrence(input))
        assertTrue(p.problems.isNotEmpty())
    }

    // ── parseRecurrence every caps ──

    private fun cal(type: String, every: Int): JsonObject {
        val range = """{"startDate":"2026-11-09","noEnd":true}"""
        return when (type) {
            "weekly" -> j("""{"type":"$type","every":$every,"days":["mon"],"times":["06:00"],"range":$range}""")
            "yearly" -> j("""{"type":"$type","every":$every,"month":1,"dayOfMonth":1,"times":["06:00"],"range":$range}""")
            "monthly" -> j("""{"type":"$type","every":$every,"dayOfMonth":1,"times":["06:00"],"range":$range}""")
            else -> j("""{"type":"$type","every":$every,"times":["06:00"],"range":$range}""")
        }
    }

    @ParameterizedTest(name = "{0} allows 1000 and rejects 1001")
    @ValueSource(strings = ["daily", "weekly", "monthly", "yearly"])
    fun `allows 1000 and rejects 1001`(type: String) {
        assertTrue(ok(parseRecurrence(cal(type, 1000))))
        assertFalse(ok(parseRecurrence(cal(type, 1001))))
    }

    @Test
    fun `interval allows a year of minutes or hours and rejects more`() {
        fun iv(every: String, unit: String) = j("""{"type":"interval","every":$every,"unit":"$unit","startAt":"2026-11-09T06:00"}""")
        assertTrue(ok(parseRecurrence(iv("525600", "minutes"))))
        assertFalse(ok(parseRecurrence(iv("525601", "minutes"))))
        assertTrue(ok(parseRecurrence(iv("8760", "hours"))))
        assertFalse(ok(parseRecurrence(iv("8761", "hours"))))
        assertFalse(ok(parseRecurrence(iv("1e308", "hours"))))
    }

    // ── slotsBetween ──

    @Test
    fun `returns 501 slots of a 1-minute interval over a year, truncated, quickly`() {
        val r = rec("""{"type":"interval","every":1,"unit":"minutes","startAt":"2026-01-01T00:00"}""")
        val t0 = System.nanoTime()
        val res = slotsBetween(r, zone, d("2026-01-01T00:00:00Z"), d("2027-01-01T00:00:00Z"), 501)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 500)
        assertEquals(501, res.slots.size)
        assertTrue(res.truncated)
    }

    @Test
    fun `includes both ends and is not truncated when everything fits`() {
        val r = rec("""{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-09T06:00"}""")
        val res = slotsBetween(r, zone, d("2026-11-09T12:00:00Z"), d("2026-11-09T14:00:00Z"), 10)
        assertEquals(listOf("2026-11-09T12:00Z", "2026-11-09T13:00Z", "2026-11-09T14:00Z"), utc(res.slots))
        assertFalse(res.truncated)
    }

    @Test
    fun `reports no truncation when the count equals the limit exactly`() {
        val r = rec("""{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-09T06:00"}""")
        val res = slotsBetween(r, zone, d("2026-11-09T12:00:00Z"), d("2026-11-09T14:00:00Z"), 3)
        assertEquals(3, res.slots.size)
        assertFalse(res.truncated)
    }

    // ── previousOccurrence ──
    // Each pattern crosses both of the zone's clock changes.

    @ParameterizedTest(name = "{0}: walking back gives the forward slots in reverse, with their numbers")
    @MethodSource("previousPatterns")
    fun `walking back gives the forward slots in reverse, with their numbers`(name: String, input: JsonElement) {
        val r = rec(input)
        val (slots, truncated) = slotsBetween(r, zone, d(FROM), d(TO), 5000)
        assertFalse(truncated)
        assertTrue(slots.isNotEmpty())

        var cur = previousOccurrence(r, zone, d(TO).plusMillis(1))
        val back = mutableListOf<Slot>()
        while (cur != null) {
            back += cur
            cur = previousOccurrence(r, zone, cur.at)
        }
        assertEquals(slots, back.reversed())
    }

    @Test
    @DisplayName("is strictly before: a slot exactly at `before` is not returned")
    fun `is strictly before - a slot exactly at before is not returned`() {
        val r = rec(INTERVAL)
        val first = nextOccurrence(r, zone, d(FROM))!!
        val second = nextOccurrence(r, zone, first.at)!!
        assertEquals(first, previousOccurrence(r, zone, second.at))
        assertEquals(second, previousOccurrence(r, zone, second.at.plusMillis(1)))
        assertNull(previousOccurrence(r, zone, first.at))
    }

    @Test
    fun `a 1-minute interval jumps back across a year at once`() {
        val r = rec("""{"type":"interval","every":1,"unit":"minutes","startAt":"2026-11-09T01:00"}""")
        val started = System.nanoTime()
        val slot = previousOccurrence(r, ZoneId.of("UTC"), d("2027-11-09T01:00:30Z"))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 500)
        assertEquals(Slot(d("2027-11-09T01:00:00Z"), 525_601), slot)
    }

    @Test
    fun `rejects an unknown zone, as the forward functions do`() {
        // Adapted: the zone is a ZoneId, so an unknown one is refused where it is made.
        assertThrows<DateTimeException> { previousOccurrence(rec(INTERVAL), ZoneId.of("Mars/Olympus"), d(TO)) }
    }

    // ── describeRecurrence ──

    @Test
    fun `describes shift patterns and intervals`() {
        assertEquals(
            "Weekdays at 06:00, 14:00, 22:00",
            describeRecurrence(
                rec(
                    """{"type":"daily","weekdaysOnly":true,"times":["06:00","14:00","22:00"],
                       "range":{"startDate":"2026-11-09","noEnd":true}}""",
                ),
            ),
        )
        assertEquals(
            "Every 4 hours",
            describeRecurrence(rec("""{"type":"interval","every":4,"unit":"hours","startAt":"2026-11-09T06:00"}""")),
        )
    }

    // ── parseRecurrence refuses unknown fields ──

    @ParameterizedTest(name = "{0}: valid alone, refused with an extra field")
    @MethodSource("validByType")
    fun `valid alone, refused with an extra field`(type: String, input: JsonObject) {
        assertTrue(ok(parseRecurrence(input)))
        val r = invalid(parseRecurrence(input + ("extra" to JsonPrimitive(1))))
        assertEquals(listOf("extra"), r.unknownFields)
        assertEquals(listOf("unknown field: extra"), r.problems)
    }

    @Test
    fun `a key of another pattern is unknown here`() {
        val r = invalid(parseRecurrence(VALID.getValue("daily") + j("""{"days":["mon"],"month":1}""")))
        assertEquals(listOf("days", "month"), r.unknownFields)
    }

    @Test
    fun `inside range, for calendar patterns and interval`() {
        val cal = invalid(parseRecurrence(VALID.getValue("weekly") + j("""{"range":{"startDate":"2026-11-01","noEnd":true,"rangee":1}}""")))
        assertEquals(listOf("range.rangee"), cal.unknownFields)
        val every = invalid(parseRecurrence(VALID.getValue("interval") + j("""{"range":{"noEnd":true,"ends":3}}""")))
        assertEquals(listOf("range.ends"), every.unknownFields)
    }

    @Test
    fun `a misspelled range is named, and the missing one is still reported`() {
        val r = invalid(
            parseRecurrence(j("""{"type":"daily","every":1,"times":["06:00"],"rangee":{"startDate":"2026-11-01","noEnd":true}}""")),
        )
        assertEquals(listOf("rangee"), r.unknownFields)
        assertTrue("range is required" in r.problems)
    }

    @Test
    fun `keeps its specific messages for the keys it knows`() {
        val once = invalid(parseRecurrence(VALID.getValue("once") + j("""{"range":{"noEnd":true}}""")))
        assertEquals(listOf("once has no range"), once.problems)
        val startDate = invalid(parseRecurrence(VALID.getValue("interval") + j("""{"range":{"startDate":"2026-11-01","noEnd":true}}""")))
        assertEquals(listOf("interval range has no startDate; it starts at startAt"), startDate.problems)
    }

    // ── Solo ──

    /** S10: no Run Once, no Manual pattern. */
    @Test
    fun manualAndRunOnceAreUnknownTypes() {
        val unknown = listOf("type must be once, interval, daily, weekly, monthly or yearly")
        for (input in listOf("""{"type":"manual"}""", """{"type":"runOnce","at":"2026-11-10T15:30:00Z"}""")) {
            val p = invalid(parseRecurrence(j(input)))
            assertEquals(unknown, p.problems)
            assertEquals(emptyList<String>(), p.unknownFields)
            val stored = invalid(parseStoredRecurrence(j(input)))
            assertEquals(listOf("type must be onceAt, once, interval, daily, weekly, monthly or yearly"), stored.problems)
        }
    }

    /** R1: `onceAt` is never parsed from a definition; it round-trips through the stored parse and behaves like the reference `runOnce`. */
    @Test
    fun onceAtIsStoredOnlyAndBehavesLikeTheReferenceRunOnce() {
        val r = Recurrence.OnceAt(d("2026-11-10T15:30:00Z"))
        val json = r.toJson()
        assertEquals(j("""{"type":"onceAt","at":"2026-11-10T15:30:00Z"}"""), json)
        assertEquals(listOf("type must be once, interval, daily, weekly, monthly or yearly"), invalid(parseRecurrence(json)).problems)
        assertEquals(RecurrenceParse.Ok(r), parseStoredRecurrence(json))
        assertEquals(listOf("extra"), invalid(parseStoredRecurrence(json + ("extra" to JsonPrimitive(1)))).unknownFields)
        assertEquals(listOf("at must be an instant, ISO-8601"), invalid(parseStoredRecurrence(j("""{"type":"onceAt","at":"2026-11-10T09:30"}"""))).problems)

        assertEquals(Slot(r.at, 1), nextOccurrence(r, zone, d("2026-11-10T15:29:59Z")))
        assertNull(nextOccurrence(r, zone, r.at))
        assertEquals(Slot(r.at, 1), previousOccurrence(r, zone, r.at.plusMillis(1)))
        assertNull(previousOccurrence(r, zone, r.at))
        assertEquals(listOf(Slot(r.at, 1)), slotsBetween(r, zone, r.at, r.at, 10).slots)
        // Zone-free: the same instant in any zone.
        assertEquals(Slot(r.at, 1), nextOccurrence(r, ZoneId.of("Asia/Tokyo"), d("2026-11-01T00:00:00Z")))
    }

    /** toJson gives the reference wire shape, and both parsers read it back to the same value. */
    @Test
    fun toJsonRoundTripsEveryPattern() {
        val inputs = VALID.values + listOf(
            daily,
            j("""{"type":"daily","weekdaysOnly":true,"times":["06:00","14:00"],"range":{"startDate":"2026-11-09","endAfter":3}}"""),
            weekly("""{"startDate":"2026-11-09","endBy":"2027-01-01"}"""),
            lastFriday,
            j("""{"type":"yearly","every":2,"month":11,"ordinal":"first","weekday":"weekendDay","times":["07:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""),
            j("""{"type":"interval","every":30,"unit":"minutes","startAt":"2026-11-09T06:00","range":{"endBy":"2026-11-10"}}"""),
        )
        for (input in inputs) {
            val r = rec(input)
            assertEquals(input, r.toJson(), "wire shape of $input")
            assertEquals(RecurrenceParse.Ok(r), parseRecurrence(r.toJson()))
            assertEquals(RecurrenceParse.Ok(r), parseStoredRecurrence(r.toJson()))
        }
        // Times are sorted and de-duplicated, days put in week order, as the reference does.
        val messy = rec("""{"type":"weekly","every":1,"days":["thu","mon","thu"],"times":["14:00","06:00","14:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""")
        assertEquals(
            j("""{"type":"weekly","every":1,"days":["mon","thu"],"times":["06:00","14:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""),
            messy.toJson(),
        )
    }

    /** localToInstant (once, interval start): a gap moves forward by its length; an overlap takes the earlier offset. */
    @Test
    fun localToInstantGapAndOverlap() {
        assertEquals(d("2027-03-14T08:30:00Z"), localToInstant(LocalDateTime.parse("2027-03-14T02:30"), zone))
        assertEquals(d("2027-11-07T06:30:00Z"), localToInstant(LocalDateTime.parse("2027-11-07T01:30"), zone))
        assertEquals("2027-11-07 01:30", describeInstant(d("2027-11-07T07:30:00Z"), zone))
    }

    /** As luxon reads it, a local 24:00 is midnight at the end of that day; 24:30 is refused. */
    @Test
    fun aLocalTimeOf24h00IsMidnightAtTheEndOfThatDay() {
        assertEquals(
            Recurrence.Once(LocalDateTime.parse("2027-01-01T00:00")),
            rec("""{"type":"once","at":"2026-12-31T24:00"}"""),
        )
        assertEquals(
            listOf("at must be a local date and time, YYYY-MM-DDTHH:mm"),
            invalid(parseRecurrence(j("""{"type":"once","at":"2026-12-31T24:30"}"""))).problems,
        )
    }

    companion object {
        private const val FROM = "2026-01-01T00:00:00Z"
        private const val TO = "2028-06-01T00:00:00Z"
        private const val INTERVAL = """{"type":"interval","every":7,"unit":"hours","startAt":"2026-03-01T01:30"}"""

        private fun j(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

        /** The reference's object spread: later keys replace earlier ones, new keys go last. */
        private operator fun JsonObject.plus(other: JsonObject): JsonObject = JsonObject(LinkedHashMap(this).apply { putAll(other) })
        private operator fun JsonObject.plus(pair: Pair<String, JsonElement>): JsonObject = this + JsonObject(mapOf(pair))
        private operator fun JsonObject.minus(key: String): JsonObject = JsonObject(LinkedHashMap(this).apply { remove(key) })

        private val VALID: Map<String, JsonObject> = linkedMapOf(
            "once" to j("""{"type":"once","at":"2026-11-10T06:00"}"""),
            "interval" to j("""{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-10T06:00"}"""),
            "daily" to j("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""),
            "weekly" to j("""{"type":"weekly","every":1,"days":["mon"],"times":["06:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""),
            "monthly" to j("""{"type":"monthly","every":1,"dayOfMonth":1,"times":["06:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""),
            "yearly" to j("""{"type":"yearly","every":1,"month":1,"dayOfMonth":1,"times":["06:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""),
        )

        @JvmStatic
        fun validByType() = VALID.map { (k, v) -> Arguments.of(k, v) }

        @JvmStatic
        fun monthlyRules() = listOf(
            Arguments.of("last weekday", """{"ordinal":"last","weekday":"weekday"}""", "2026-11-30"),
            Arguments.of("first weekendDay", """{"ordinal":"first","weekday":"weekendDay"}""", "2026-11-01"),
            Arguments.of("second day", """{"ordinal":"second","weekday":"day"}""", "2026-11-02"),
        )

        @JvmStatic
        fun rejected(): List<Arguments> {
            val daily = j("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""")
            val weekly = j("""{"type":"weekly","every":2,"days":["mon","thu"],"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""")
            return listOf(
                Arguments.of("interval under 1 minute", j("""{"type":"interval","every":0,"unit":"minutes","startAt":"2026-11-09T06:00"}""")),
                Arguments.of("fractional interval", j("""{"type":"interval","every":0.5,"unit":"minutes","startAt":"2026-11-09T06:00"}""")),
                Arguments.of(
                    "interval with startDate",
                    j("""{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-09T06:00","range":{"startDate":"2026-11-09","noEnd":true}}"""),
                ),
                Arguments.of("once with range", j("""{"type":"once","at":"2026-11-10T09:30","range":{"noEnd":true}}""")),
                Arguments.of("daily missing range", j("""{"type":"daily","every":1,"times":["06:00"]}""")),
                Arguments.of("empty days", weekly + ("days" to JsonArray(emptyList()))),
                Arguments.of("empty times", daily + ("times" to JsonArray(emptyList()))),
                Arguments.of("25:00", daily + ("times" to JsonArray(listOf(JsonPrimitive("25:00"))))),
                Arguments.of("two range ends", daily + j("""{"range":{"startDate":"2026-11-09","noEnd":true,"endAfter":3}}""")),
                // The reference's `every: undefined` drops the key from the object.
                Arguments.of("daily with neither every nor weekdaysOnly", daily - "every"),
                Arguments.of("unknown type", j("""{"type":"hourly"}""")),
            )
        }

        @JvmStatic
        fun previousPatterns(): List<Arguments> {
            val interval = j(INTERVAL)
            val calendar = j("""{"startDate":"2026-02-20"}""")
            fun weekly(range: JsonObject) = j("""{"type":"weekly","every":2,"days":["mon","thu"],"times":["06:00"]}""") + ("range" to range)
            val lastFriday = j("""{"type":"monthly","every":1,"ordinal":"last","weekday":"fri","times":["18:00"]}""")
            return listOf(
                Arguments.of("once", j("""{"type":"once","at":"2026-05-05T08:00"}""")),
                Arguments.of("interval, no end", interval),
                Arguments.of("interval, endAfter", interval + j("""{"range":{"endAfter":40}}""")),
                Arguments.of("interval, endBy", interval + j("""{"range":{"endBy":"2026-04-02"}}""")),
                Arguments.of(
                    "daily, two times, in the clock-change hours",
                    j("""{"type":"daily","every":3,"times":["01:30","02:30"]}""") + ("range" to calendar + j("""{"endBy":"2026-12-01"}""")),
                ),
                Arguments.of(
                    "weekdays",
                    j("""{"type":"daily","weekdaysOnly":true,"times":["06:00"]}""") + ("range" to calendar + j("""{"endAfter":90}""")),
                ),
                Arguments.of("every second week", weekly(calendar + j("""{"endBy":"2027-03-01"}"""))),
                Arguments.of("last Friday of the month", lastFriday + j("""{"range":{"startDate":"2026-02-01","endAfter":20}}""")),
                Arguments.of(
                    "yearly",
                    j("""{"type":"yearly","every":1,"month":2,"dayOfMonth":29,"times":["12:00"],"range":{"startDate":"2026-01-01","endAfter":2}}"""),
                ),
            )
        }
    }
}
