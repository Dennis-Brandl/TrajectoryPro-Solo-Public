// Port of mission-control-db/src/scheduling/recurrence.ts (Copyright 2026 Dennis L. Brandl,
// Apache License 2.0), function by function.
//
// Recurrence patterns for workflow scheduling (reference design section 4). Pure date math with no
// storage access: the editor preview and the scheduler call the same functions. Wall-clock and zone
// arithmetic uses java.time.
//
// Solo rulings: no `manual` and no `runOnce` (S10); `onceAt` is a `once` frozen at Enable (S2, R1),
// read back only by parseStoredRecurrence. See scheduling/SCHEDULING_CONFORMANCE.md.

package com.trajectorypro.solo.scheduling.recurrence

import com.trajectorypro.solo.scheduling.jsString
import com.trajectorypro.solo.scheduling.num
import com.trajectorypro.solo.scheduling.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

// ------------------------------------------------------------------ types

enum class Weekday {
    MON, TUE, WED, THU, FRI, SAT, SUN;

    val wire: String get() = name.lowercase()

    companion object {
        fun ofWire(s: String): Weekday? = entries.firstOrNull { it.wire == s }
    }
}

sealed interface OrdinalWeekday {
    data class Day(val d: Weekday) : OrdinalWeekday
    data object AnyDay : OrdinalWeekday
    data object WeekDay : OrdinalWeekday
    data object WeekendDay : OrdinalWeekday

    val wire: String
        get() = when (this) {
            is Day -> d.wire
            AnyDay -> "day"
            WeekDay -> "weekday"
            WeekendDay -> "weekendDay"
        }

    companion object {
        fun ofWire(s: String): OrdinalWeekday? = when (s) {
            "day" -> AnyDay
            "weekday" -> WeekDay
            "weekendDay" -> WeekendDay
            else -> Weekday.ofWire(s)?.let { Day(it) }
        }
    }
}

enum class Ordinal {
    FIRST, SECOND, THIRD, FOURTH, LAST;

    val wire: String get() = name.lowercase()

    companion object {
        fun ofWire(s: String): Ordinal? = entries.firstOrNull { it.wire == s }
    }
}

/** How a range ends: exactly one of these. `endBy` is inclusive. */
sealed interface RangeEnd {
    data object NoEnd : RangeEnd
    data class EndAfter(val n: Int) : RangeEnd
    data class EndBy(val date: LocalDate) : RangeEnd
}

data class CalendarRange(val startDate: LocalDate, val end: RangeEnd)

sealed interface DayRule {
    data class DayOfMonth(val day: Int) : DayRule
    data class OrdinalDay(val ordinal: Ordinal, val weekday: OrdinalWeekday) : DayRule
}

enum class IntervalUnit {
    MINUTES, HOURS;

    val wire: String get() = name.lowercase()
}

sealed interface Recurrence {
    /** A `once` frozen to its instant at Enable (S2). Never parsed from a definition (R1). */
    data class OnceAt(val at: Instant) : Recurrence
    data class Once(val at: LocalDateTime) : Recurrence
    data class Interval(
        val every: Int,
        val unit: IntervalUnit,
        val startAt: LocalDateTime,
        val range: RangeEnd = RangeEnd.NoEnd,
    ) : Recurrence
    /** `every` is null exactly when [weekdaysOnly] is true. */
    data class Daily(val every: Int?, val weekdaysOnly: Boolean, val times: List<LocalTime>, val range: CalendarRange) : Recurrence
    data class Weekly(val every: Int, val days: List<Weekday>, val times: List<LocalTime>, val range: CalendarRange) : Recurrence
    data class Monthly(val every: Int, val day: DayRule, val times: List<LocalTime>, val range: CalendarRange) : Recurrence
    data class Yearly(val every: Int, val month: Int, val day: DayRule, val times: List<LocalTime>, val range: CalendarRange) : Recurrence
}

/** `number` is the 1-based position from the range start. */
data class Slot(val at: Instant, val number: Int)

sealed interface RecurrenceParse {
    data class Ok(val value: Recurrence) : RecurrenceParse
    data class Invalid(val problems: List<String>, val unknownFields: List<String>) : RecurrenceParse
}

data class SlotRange(val slots: List<Slot>, val truncated: Boolean)

private val WEEKDAYS = Weekday.entries
private val ORDINALS = Ordinal.entries
private val LOCAL_DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm")
private val LOCAL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val DESCRIBE_INSTANT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
private const val MAX_PERIODS = 100_000

// ---------------------------------------------------------------- parsing

private fun isPosInt(v: JsonElement?): Boolean {
    val n = num(v) ?: return false
    return n == Math.floor(n) && n >= 1
}

/** Largest `every` for calendar patterns, and for intervals (one year of minutes or hours). */
private const val MAX_EVERY = 1000
private fun maxInterval(unit: IntervalUnit) = if (unit == IntervalUnit.MINUTES) 525_600 else 8760
private fun isEvery(v: JsonElement?, max: Int): Boolean = isPosInt(v) && num(v)!! <= max

private val DATE_RE = Regex("""^\d{4}-\d{2}-\d{2}$""")

/** Luxon's "yyyy-MM-dd'T'HH:mm" is anchored and case-insensitive, so a lowercase `t` is accepted. */
private val DATE_TIME_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2})$""")
private val TIME_RE = Regex("""^([01]\d|2[0-3]):[0-5]\d$""")

private fun toDate(v: JsonElement?): LocalDate? {
    val s = str(v) ?: return null
    if (!DATE_RE.matches(s)) return null
    return try {
        LocalDate.parse(s, DateTimeFormatter.ISO_LOCAL_DATE)
    } catch (_: DateTimeException) {
        null
    }
}

private fun toDateTime(v: JsonElement?): LocalDateTime? {
    val m = DATE_TIME_RE.matchEntire(str(v) ?: return null) ?: return null
    val (y, mo, d, h, mi) = m.destructured
    return try {
        // Luxon reads 24:00 as midnight at the end of that day; any other hour 24 is invalid.
        if (h == "24" && mi == "00") {
            LocalDate.of(y.toInt(), mo.toInt(), d.toInt()).plusDays(1).atStartOfDay()
        } else {
            LocalDateTime.of(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt())
        }
    } catch (_: DateTimeException) {
        null
    }
}

private fun isTime(v: JsonElement?): Boolean = str(v)?.let { TIME_RE.matches(it) } == true

private fun parseTimes(v: JsonElement?, problems: MutableList<String>): List<LocalTime> {
    if (v !is JsonArray || v.isEmpty()) {
        problems += "times must be a non-empty list of HH:mm"
        return emptyList()
    }
    val out = mutableListOf<String>()
    for (t in v) {
        if (!isTime(t)) problems += "invalid time: ${jsString(t)}"
        else if (str(t)!! !in out) out += str(t)!!
    }
    return out.sorted().map { LocalTime.parse(it, LOCAL_TIME) }
}

private fun parseEnd(v: JsonObject, problems: MutableList<String>): RangeEnd? {
    val present = listOf("noEnd", "endAfter", "endBy").filter { v.containsKey(it) }
    if (present.size != 1) {
        problems += "range needs exactly one of noEnd, endAfter, endBy"
        return null
    }
    if (v.containsKey("noEnd")) {
        val noEnd = v["noEnd"]
        if (noEnd !is JsonPrimitive || noEnd.isString || noEnd.booleanOrNull != true) {
            problems += "range.noEnd must be true"
            return null
        }
        return RangeEnd.NoEnd
    }
    if (v.containsKey("endAfter")) {
        if (!isPosInt(v["endAfter"])) {
            problems += "range.endAfter must be a whole number of at least 1"
            return null
        }
        // Solo: a slot number is an Int, so endAfter stops at Int.MAX_VALUE (see SCHEDULING_CONFORMANCE.md).
        if (num(v["endAfter"])!! > Int.MAX_VALUE) {
            problems += "range.endAfter must be at most ${Int.MAX_VALUE}"
            return null
        }
        return RangeEnd.EndAfter(num(v["endAfter"])!!.toInt())
    }
    val endBy = toDate(v["endBy"])
    if (endBy == null) {
        problems += "range.endBy must be a date, YYYY-MM-DD"
        return null
    }
    return RangeEnd.EndBy(endBy)
}

private fun parseCalendarRange(v: JsonElement?, problems: MutableList<String>): CalendarRange? {
    if (v !is JsonObject) {
        problems += "range is required"
        return null
    }
    val start = toDate(v["startDate"])
    if (start == null) problems += "range.startDate must be a date, YYYY-MM-DD"
    val end = parseEnd(v, problems)
    if (start == null || end == null) return null
    return CalendarRange(start, end)
}

private fun parseDayRule(v: JsonObject, problems: MutableList<String>): DayRule? {
    if (v.containsKey("dayOfMonth")) {
        if (v.containsKey("ordinal") || v.containsKey("weekday")) {
            problems += "use either dayOfMonth or ordinal with weekday, not both"
            return null
        }
        if (!isPosInt(v["dayOfMonth"]) || num(v["dayOfMonth"])!! > 31) {
            problems += "dayOfMonth must be 1 to 31"
            return null
        }
        return DayRule.DayOfMonth(num(v["dayOfMonth"])!!.toInt())
    }
    val ord = str(v["ordinal"])?.let { Ordinal.ofWire(it) }
    val day = str(v["weekday"])?.let { OrdinalWeekday.ofWire(it) }
    if (ord == null || day == null) {
        problems += "needs dayOfMonth, or a valid ordinal with a valid weekday"
        return null
    }
    return DayRule.OrdinalDay(ord, day)
}

private val RANGE_KEYS = listOf("startDate", "noEnd", "endAfter", "endBy")
private val CALENDAR_KEYS = listOf("type", "every", "times", "range")
private val DAY_RULE_KEYS = listOf("dayOfMonth", "ordinal", "weekday")

/** `range` is listed for once, and startDate for interval's, because each has its own message. */
private val RECURRENCE_KEYS: Map<String, List<String>> = mapOf(
    "once" to listOf("type", "at", "range"),
    "interval" to listOf("type", "every", "unit", "startAt", "range"),
    "daily" to CALENDAR_KEYS + "weekdaysOnly",
    "weekly" to CALENDAR_KEYS + "days",
    "monthly" to CALENDAR_KEYS + DAY_RULE_KEYS,
    "yearly" to CALENDAR_KEYS + DAY_RULE_KEYS + "month",
)

/** The stored form (R1) also knows `onceAt`. */
private val STORED_KEYS: Map<String, List<String>> = RECURRENCE_KEYS + ("onceAt" to listOf("type", "at"))

/** Keys this pattern does not have, as paths within the recurrence. An unknown type is reported on its own. */
private fun unknownRecurrenceFields(input: JsonElement, keys: Map<String, List<String>>): List<String> {
    if (input !is JsonObject) return emptyList()
    val type = str(input["type"]) ?: return emptyList()
    val known = keys[type] ?: return emptyList()
    val top = input.keys.filter { it !in known }
    val rangeObj = input["range"]
    val range = if (type != "once" && type != "onceAt" && rangeObj is JsonObject) {
        rangeObj.keys.filter { it !in RANGE_KEYS }.map { "range.$it" }
    } else {
        emptyList()
    }
    return top + range
}

/**
 * Parses a recurrence from a schedule definition. Refuses a key it does not know, so a misspelled
 * field cannot silently change nothing. `problems` holds every problem as text, the unknown fields
 * first; `unknownFields` gives their paths. `onceAt`, `manual` and `runOnce` are unknown types (R1, S10).
 */
fun parseRecurrence(json: JsonElement): RecurrenceParse = parseWith(json, stored = false)

/**
 * Parses a recurrence stored on a Runtime: every type [parseRecurrence] accepts, plus `onceAt`,
 * the instant a `once` was frozen to at Enable (R1).
 */
fun parseStoredRecurrence(json: JsonElement): RecurrenceParse = parseWith(json, stored = true)

private fun parseWith(json: JsonElement, stored: Boolean): RecurrenceParse {
    val r = parseKnownFields(json, stored)
    val unknownFields = unknownRecurrenceFields(json, if (stored) STORED_KEYS else RECURRENCE_KEYS)
    if (r is RecurrenceParse.Ok && unknownFields.isEmpty()) return r
    val problems = unknownFields.map { "unknown field: $it" } + ((r as? RecurrenceParse.Invalid)?.problems ?: emptyList())
    return RecurrenceParse.Invalid(problems, unknownFields)
}

private fun parseKnownFields(input: JsonElement, stored: Boolean): RecurrenceParse {
    val problems = mutableListOf<String>()
    val fail = { RecurrenceParse.Invalid(problems, emptyList()) }
    if (input !is JsonObject) return RecurrenceParse.Invalid(listOf("recurrence must be an object"), emptyList())
    val type = str(input["type"])

    if (stored && type == "onceAt") {
        val at = str(input["at"])?.let {
            try {
                Instant.parse(it)
            } catch (_: DateTimeException) {
                null
            }
        } ?: return RecurrenceParse.Invalid(listOf("at must be an instant, ISO-8601"), emptyList())
        return RecurrenceParse.Ok(Recurrence.OnceAt(at))
    }

    if (type == "once") {
        if (input.containsKey("range")) problems += "once has no range"
        val at = toDateTime(input["at"])
        if (at == null) problems += "at must be a local date and time, YYYY-MM-DDTHH:mm"
        if (problems.isNotEmpty()) return fail()
        return RecurrenceParse.Ok(Recurrence.Once(at!!))
    }

    if (type == "interval") {
        val unit = when (str(input["unit"])) {
            "minutes" -> IntervalUnit.MINUTES
            "hours" -> IntervalUnit.HOURS
            else -> null
        }
        if (unit == null) problems += "unit must be minutes or hours"
        if (!isPosInt(input["every"])) {
            problems += "every must be a whole number of at least 1 (the minimum interval is 1 minute)"
        } else if (unit != null) {
            if (num(input["every"])!! > maxInterval(unit)) {
                problems += "every must be at most ${maxInterval(unit)} ${unit.wire}"
            }
        }
        val startAt = toDateTime(input["startAt"])
        if (startAt == null) problems += "startAt must be a local date and time, YYYY-MM-DDTHH:mm"
        var range: RangeEnd? = null
        if (input.containsKey("range")) {
            val rv = input["range"]
            if (rv !is JsonObject) {
                problems += "range must be an object"
            } else if (rv.containsKey("startDate")) {
                problems += "interval range has no startDate; it starts at startAt"
            } else {
                range = parseEnd(rv, problems)
            }
        }
        if (problems.isNotEmpty()) return fail()
        return RecurrenceParse.Ok(
            Recurrence.Interval(num(input["every"])!!.toInt(), unit!!, startAt!!, range ?: RangeEnd.NoEnd),
        )
    }

    if (type == "daily" || type == "weekly" || type == "monthly" || type == "yearly") {
        val times = parseTimes(input["times"], problems)
        val range = parseCalendarRange(input["range"], problems)
        if (type == "daily") {
            val wo = input["weekdaysOnly"]
            val weekdaysOnly = wo is JsonPrimitive && !wo.isString && wo.booleanOrNull == true
            if (input.containsKey("weekdaysOnly") && (wo !is JsonPrimitive || wo.isString || wo.booleanOrNull == null)) {
                problems += "weekdaysOnly must be true or false"
            }
            if (!weekdaysOnly && !isEvery(input["every"], MAX_EVERY)) {
                problems += "daily needs every (days, a whole number from 1 to $MAX_EVERY) or weekdaysOnly"
            }
            if (weekdaysOnly && input.containsKey("every")) problems += "use either every or weekdaysOnly, not both"
            if (problems.isNotEmpty() || range == null) return fail()
            val value = if (weekdaysOnly) {
                Recurrence.Daily(null, true, times, range)
            } else {
                Recurrence.Daily(num(input["every"])!!.toInt(), false, times, range)
            }
            return RecurrenceParse.Ok(value)
        }
        if (!isEvery(input["every"], MAX_EVERY)) problems += "every must be a whole number from 1 to $MAX_EVERY"
        if (type == "weekly") {
            val days = input["days"]
            if (days !is JsonArray || days.isEmpty()) {
                problems += "days must be a non-empty list"
            } else if (!days.all { d -> str(d)?.let { Weekday.ofWire(it) } != null }) {
                problems += "days must be mon to sun"
            }
            if (problems.isNotEmpty() || range == null) return fail()
            val given = (days as JsonArray).map { Weekday.ofWire(str(it)!!)!! }
            val sorted = WEEKDAYS.filter { it in given }
            return RecurrenceParse.Ok(Recurrence.Weekly(num(input["every"])!!.toInt(), sorted, times, range))
        }
        if (type == "yearly" && !(isPosInt(input["month"]) && num(input["month"])!! <= 12)) problems += "month must be 1 to 12"
        val rule = parseDayRule(input, problems)
        if (problems.isNotEmpty() || range == null || rule == null) return fail()
        val every = num(input["every"])!!.toInt()
        if (type == "monthly") return RecurrenceParse.Ok(Recurrence.Monthly(every, rule, times, range))
        return RecurrenceParse.Ok(Recurrence.Yearly(every, num(input["month"])!!.toInt(), rule, times, range))
    }

    val types = if (stored) "onceAt, once, interval, daily, weekly, monthly or yearly" else "once, interval, daily, weekly, monthly or yearly"
    return RecurrenceParse.Invalid(listOf("type must be $types"), emptyList())
}

// ------------------------------------------------------------------- wire

private fun kotlinx.serialization.json.JsonObjectBuilder.putEnd(end: RangeEnd) {
    when (end) {
        RangeEnd.NoEnd -> put("noEnd", true)
        is RangeEnd.EndAfter -> put("endAfter", end.n)
        is RangeEnd.EndBy -> put("endBy", end.date.toString())
    }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putTimes(times: List<LocalTime>) {
    putJsonArray("times") { times.forEach { add(JsonPrimitive(it.format(LOCAL_TIME))) } }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putRange(range: CalendarRange) {
    put("range", buildJsonObject {
        put("startDate", range.startDate.toString())
        putEnd(range.end)
    })
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putRule(rule: DayRule) {
    when (rule) {
        is DayRule.DayOfMonth -> put("dayOfMonth", rule.day)
        is DayRule.OrdinalDay -> {
            put("ordinal", rule.ordinal.wire)
            put("weekday", rule.weekday.wire)
        }
    }
}

/**
 * The reference wire shape, in the reference's key order. An interval with no end is written
 * without `range` (the reference's absent range; `{"noEnd":true}` reads back to the same value).
 */
fun Recurrence.toJson(): JsonObject = when (this) {
    is Recurrence.OnceAt -> buildJsonObject {
        put("type", "onceAt")
        put("at", at.toString())
    }
    is Recurrence.Once -> buildJsonObject {
        put("type", "once")
        put("at", at.format(LOCAL_DATE_TIME))
    }
    is Recurrence.Interval -> buildJsonObject {
        put("type", "interval")
        put("every", every)
        put("unit", unit.wire)
        put("startAt", startAt.format(LOCAL_DATE_TIME))
        if (range != RangeEnd.NoEnd) put("range", buildJsonObject { putEnd(range) })
    }
    is Recurrence.Daily -> buildJsonObject {
        put("type", "daily")
        if (weekdaysOnly) put("weekdaysOnly", true) else put("every", every ?: 1)
        putTimes(times)
        putRange(range)
    }
    is Recurrence.Weekly -> buildJsonObject {
        put("type", "weekly")
        put("every", every)
        putJsonArray("days") { days.forEach { add(JsonPrimitive(it.wire)) } }
        putTimes(times)
        putRange(range)
    }
    is Recurrence.Monthly -> buildJsonObject {
        put("type", "monthly")
        put("every", every)
        putTimes(times)
        putRange(range)
        putRule(day)
    }
    is Recurrence.Yearly -> buildJsonObject {
        put("type", "yearly")
        put("every", every)
        put("month", month)
        putTimes(times)
        putRange(range)
        putRule(day)
    }
}

// ------------------------------------------------------------ date helpers

private fun dayMatches(d: LocalDate, w: OrdinalWeekday): Boolean {
    val idx = d.dayOfWeek.value - 1 // 0 = Monday
    return when (w) {
        OrdinalWeekday.AnyDay -> true
        OrdinalWeekday.WeekDay -> idx < 5
        OrdinalWeekday.WeekendDay -> idx >= 5
        is OrdinalWeekday.Day -> WEEKDAYS[idx] == w.d
    }
}

private fun ordinalDay(year: Int, month: Int, ordinal: Ordinal, w: OrdinalWeekday): LocalDate {
    val first = LocalDate.of(year, month, 1)
    val matches = (0 until first.lengthOfMonth()).map { first.plusDays(it.toLong()) }.filter { dayMatches(it, w) }
    return if (ordinal == Ordinal.LAST) matches.last() else matches[ORDINALS.indexOf(ordinal)]
}

private fun ruleDay(year: Int, month: Int, rule: DayRule): LocalDate = when (rule) {
    is DayRule.DayOfMonth -> {
        val first = LocalDate.of(year, month, 1)
        first.withDayOfMonth(minOf(rule.day, first.lengthOfMonth()))
    }
    is DayRule.OrdinalDay -> ordinalDay(year, month, rule.ordinal, rule.weekday)
}

/** The instant a local date and HH:mm fall on, with the spec's clock-change rules, in epoch ms. */
private fun resolveInstant(day: LocalDate, time: LocalTime, zone: ZoneId): Long {
    val ldt = LocalDateTime.of(day, time)
    val transition = zone.rules.getTransition(ldt)
    // The time falls in a spring-forward gap: fire at the first valid moment, the gap's end.
    if (transition != null && transition.isGap) return transition.instant.toEpochMilli()
    // A time that happens twice (clocks going back) fires only the first time: the earlier offset.
    return ZonedDateTime.ofLocal(ldt, zone, null).toInstant().toEpochMilli()
}

private fun localDateOf(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

/** The smallest epoch ms at or after `at`: every slot falls on a whole millisecond. */
private fun ceilMillis(at: Instant): Long {
    val ms = at.epochSecond * 1000 + at.nano / 1_000_000
    return if (at.nano % 1_000_000 != 0) ms + 1 else ms
}

private fun ceilDiv(a: Long, b: Long): Long = -Math.floorDiv(-a, b)

// -------------------------------------------------------------- generation

private val Recurrence.calendarRange: CalendarRange?
    get() = when (this) {
        is Recurrence.Daily -> range
        is Recurrence.Weekly -> range
        is Recurrence.Monthly -> range
        is Recurrence.Yearly -> range
        else -> null
    }

private val Recurrence.times: List<LocalTime>
    get() = when (this) {
        is Recurrence.Daily -> times
        is Recurrence.Weekly -> times
        is Recurrence.Monthly -> times
        is Recurrence.Yearly -> times
        else -> emptyList()
    }

/** Local dates of each period, ascending, from the range start. Infinite. Calendar patterns only. */
private fun periods(r: Recurrence): Sequence<List<LocalDate>> {
    val start = r.calendarRange!!.startDate
    fun keep(ds: List<LocalDate>) = ds.filter { it >= start }
    return when (r) {
        is Recurrence.Daily -> {
            val step = if (r.weekdaysOnly) 1L else (r.every ?: 1).toLong()
            generateSequence(0L) { it + 1 }.map { p ->
                val d = start.plusDays(p * step)
                if (r.weekdaysOnly && d.dayOfWeek.value > 5) emptyList() else listOf(d)
            }
        }
        is Recurrence.Weekly -> {
            // Weeks count from the Monday of the startDate week.
            val monday = start.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            generateSequence(0L) { it + 1 }.map { p ->
                val wk = monday.plusWeeks(p * r.every)
                keep(r.days.map { wk.plusDays(WEEKDAYS.indexOf(it).toLong()) })
            }
        }
        is Recurrence.Monthly -> generateSequence(0L) { it + 1 }.map { p ->
            val mo = start.withDayOfMonth(1).plusMonths(p * r.every)
            keep(listOf(ruleDay(mo.year, mo.monthValue, r.day)))
        }
        is Recurrence.Yearly -> generateSequence(0L) { it + 1 }.map { p ->
            keep(listOf(ruleDay((start.year + p * r.every).toInt(), r.month, r.day)))
        }
        else -> error("not a calendar pattern: $r")
    }
}

/**
 * A local date and time as an instant in `zone`. A time in a spring-forward gap moves forward by
 * the gap's length; a time repeated by clocks going back takes the earlier offset.
 */
fun localToInstant(at: LocalDateTime, zone: ZoneId): Instant = ZonedDateTime.ofLocal(at, zone, null).toInstant()

/** An instant as a person reads it in `zone`, for messages. */
fun describeInstant(at: Instant, zone: ZoneId): String = at.atZone(zone).format(DESCRIBE_INSTANT)

private fun endOf(r: Recurrence): RangeEnd = when (r) {
    is Recurrence.Interval -> r.range
    else -> r.calendarRange?.end ?: RangeEnd.NoEnd
}

private fun stepMs(r: Recurrence.Interval): Long = (if (r.unit == IntervalUnit.HOURS) 3_600_000L else 60_000L) * r.every

/** Every slot at or after `fromMs`, in order, until the range ends. */
private fun slotsFrom(r: Recurrence, zone: ZoneId, fromMs: Long): Sequence<Slot> = sequence {
    when (r) {
        is Recurrence.OnceAt -> {
            if (r.at.toEpochMilli() >= fromMs) yield(Slot(r.at, 1))
            return@sequence
        }
        is Recurrence.Once -> {
            val at = localToInstant(r.at, zone).toEpochMilli()
            if (at >= fromMs) yield(Slot(Instant.ofEpochMilli(at), 1))
            return@sequence
        }
        else -> Unit
    }
    val end = endOf(r)
    if (r is Recurrence.Interval) {
        // Elapsed-time arithmetic from startAt: O(1) to jump to `fromMs`.
        val step = stepMs(r)
        val t0 = localToInstant(r.startAt, zone).toEpochMilli()
        var k = if (fromMs <= t0) 0L else ceilDiv(fromMs - t0, step)
        while (true) {
            val ms = t0 + k * step
            if (end is RangeEnd.EndAfter && k + 1 > end.n) return@sequence
            if (end is RangeEnd.EndBy && localDateOf(ms, zone) > end.date) return@sequence
            yield(Slot(Instant.ofEpochMilli(ms), (k + 1).toInt()))
            k++
        }
    }
    // Calendar patterns: dates more than a day before `fromMs` are only counted,
    // never resolved to instants, so the slot number stays cheap and stable.
    val skipBefore = localDateOf(fromMs, zone).minusDays(1)
    val times = r.times
    var number = 0
    var n = 0
    for (dates in periods(r)) {
        if (++n > MAX_PERIODS) return@sequence
        for (day in dates) {
            if (end is RangeEnd.EndBy && day > end.date) return@sequence
            for (time in times) {
                number++
                if (end is RangeEnd.EndAfter && number > end.n) return@sequence
                if (day < skipBefore) continue
                val ms = resolveInstant(day, time, zone)
                if (ms >= fromMs) yield(Slot(Instant.ofEpochMilli(ms), number))
            }
        }
    }
}

/** The first slot strictly after `after`, or null when the pattern has ended. */
fun nextOccurrence(r: Recurrence, zone: ZoneId, after: Instant): Slot? =
    slotsFrom(r, zone, ceilMillis(after.plusNanos(1))).firstOrNull()

/**
 * The last slot strictly before `before`, or null when there is none. Intervals are arithmetic.
 * Calendar patterns scan forward from the range start, as a slot's number needs that count anyway,
 * resolving only the dates near `before` to instants.
 */
fun previousOccurrence(r: Recurrence, zone: ZoneId, before: Instant): Slot? {
    // A whole-ms slot is before `before` exactly when it is before ceil(before).
    val beforeMs = ceilMillis(before)
    when (r) {
        is Recurrence.OnceAt -> return if (r.at.toEpochMilli() < beforeMs) Slot(r.at, 1) else null
        is Recurrence.Once -> {
            val at = localToInstant(r.at, zone).toEpochMilli()
            return if (at < beforeMs) Slot(Instant.ofEpochMilli(at), 1) else null
        }
        else -> Unit
    }
    val end = endOf(r)
    if (r is Recurrence.Interval) {
        val step = stepMs(r)
        val t0 = localToInstant(r.startAt, zone).toEpochMilli()
        var k = ceilDiv(beforeMs - t0, step) - 1
        if (end is RangeEnd.EndAfter) k = minOf(k, end.n - 1L)
        if (end is RangeEnd.EndBy) {
            val lastMs = end.date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
            k = minOf(k, Math.floorDiv(lastMs - t0, step))
        }
        return if (k < 0) null else Slot(Instant.ofEpochMilli(t0 + k * step), (k + 1).toInt())
    }
    val beforeDay = localDateOf(beforeMs, zone)
    val nearFrom = beforeDay.minusDays(1)
    val nearTo = beforeDay.plusDays(1)
    val times = r.times
    var last: Triple<LocalDate, LocalTime, Int>? = null
    var number = 0
    var n = 0
    scan@ for (dates in periods(r)) {
        if (++n > MAX_PERIODS) break
        for (day in dates) {
            if (day > nearTo || (end is RangeEnd.EndBy && day > end.date)) break@scan
            for (time in times) {
                number++
                if (end is RangeEnd.EndAfter && number > end.n) break@scan
                if (day >= nearFrom && resolveInstant(day, time, zone) >= beforeMs) break@scan
                last = Triple(day, time, number)
            }
        }
    }
    return last?.let { (day, time, num) -> Slot(Instant.ofEpochMilli(resolveInstant(day, time, zone)), num) }
}

/** Slots with from <= at <= to. `truncated` is true when more than `limit` exist. */
fun slotsBetween(r: Recurrence, zone: ZoneId, from: Instant, to: Instant, limit: Int): SlotRange {
    val slots = mutableListOf<Slot>()
    for (s in slotsFrom(r, zone, ceilMillis(from))) {
        if (s.at > to) break
        if (slots.size >= limit) return SlotRange(slots, truncated = true)
        slots += s
    }
    return SlotRange(slots, truncated = false)
}

// ------------------------------------------------------------ description

private fun dayName(w: OrdinalWeekday): String = when (w) {
    OrdinalWeekday.AnyDay -> "day"
    OrdinalWeekday.WeekDay -> "weekday"
    OrdinalWeekday.WeekendDay -> "weekend day"
    is OrdinalWeekday.Day -> when (w.d) {
        Weekday.MON -> "Monday"
        Weekday.TUE -> "Tuesday"
        Weekday.WED -> "Wednesday"
        Weekday.THU -> "Thursday"
        Weekday.FRI -> "Friday"
        Weekday.SAT -> "Saturday"
        Weekday.SUN -> "Sunday"
    }
}

private val MONTH_NAME = listOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)

private fun every(n: Int, one: String, many: String): String = if (n == 1) "Every $one" else "Every $n $many"

/**
 * The reference wording ("Weekdays at 06:00, 14:00, 22:00"). An [Recurrence.OnceAt] (no reference
 * case: the reference's `runOnce` read "Run Once", S10) reads as the `once` it was frozen from, in [zone].
 */
fun describeRecurrence(r: Recurrence, zone: ZoneId = ZoneId.systemDefault()): String {
    when (r) {
        is Recurrence.OnceAt -> return "Once on ${describeInstant(r.at, zone).replace(" ", " at ")}"
        is Recurrence.Once -> return "Once on ${r.at.format(LOCAL_DATE_TIME).replace("T", " at ")}"
        is Recurrence.Interval -> return every(r.every, if (r.unit == IntervalUnit.HOURS) "hour" else "minute", r.unit.wire)
        else -> Unit
    }
    val at = " at ${r.times.joinToString(", ") { it.format(LOCAL_TIME) }}"
    fun cadence(n: Int, one: String, many: String) = every(n, one, many).lowercase()
    return when (r) {
        is Recurrence.Daily -> (if (r.weekdaysOnly) "Weekdays" else every(r.every ?: 1, "day", "days")) + at
        is Recurrence.Weekly -> {
            val days = r.days.joinToString(", ") { dayName(OrdinalWeekday.Day(it)).take(3) }
            "${every(r.every, "week", "weeks")} on $days$at"
        }
        is Recurrence.Monthly -> {
            val which = when (val d = r.day) {
                is DayRule.DayOfMonth -> "Day ${d.day}"
                is DayRule.OrdinalDay -> "The ${d.ordinal.wire} ${dayName(d.weekday)}"
            }
            "$which of ${cadence(r.every, "month", "months")}$at"
        }
        is Recurrence.Yearly -> {
            val month = MONTH_NAME[r.month - 1]
            val whenText = when (val d = r.day) {
                is DayRule.DayOfMonth -> "$month ${d.day}"
                is DayRule.OrdinalDay -> "The ${d.ordinal.wire} ${dayName(d.weekday)} of $month"
            }
            "$whenText, ${cadence(r.every, "year", "years")}$at"
        }
    }
}
