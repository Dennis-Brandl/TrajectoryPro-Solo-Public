// Port of MissionCommander src/components/schedules/RecurrenceForm.tsx (Copyright 2026 Dennis L. Brandl, Apache
// License 2.0), function by function, reflowed for the phone: pattern chips, that pattern's fields, the times, the
// range, and a live preview of the next starts.
//
// Solo rulings: no Manual pattern (S10); the preview is :scheduling's `nextOccurrence` in the phone's zone (S2),
// computed here instead of asked of a server; a date-and-time is a date field and a time field. Plan 8: each date
// and time field also opens a Material picker (PickerFields.kt).

package com.trajectorypro.solo.schedule.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.scheduling.recurrence.RecurrenceParse
import com.trajectorypro.solo.scheduling.recurrence.nextOccurrence
import com.trajectorypro.solo.scheduling.recurrence.parseRecurrence
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** How many starts the preview lists. */
const val PREVIEW_STARTS = 5

private val TYPED_TIME = Regex("""^(\d{1,2}):?(\d{2})$""")

/** A typed time as HH:mm (R16): `14:00`, `6:00`, `1400` and `630` all read; null when it is not a time of day. */
fun normaliseTime(typed: String): String? {
    val m = TYPED_TIME.matchEntire(typed.trim()) ?: return null
    val h = m.groupValues[1].toInt()
    val min = m.groupValues[2].toInt()
    if (h > 23 || min > 59) return null
    return String.format(java.util.Locale.ROOT, "%02d:%02d", h, min)
}

// ------------------------------------------------------------------ wire helpers

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
private fun JsonObject.texts(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty()
private val JsonObject.type: String get() = text("type").orEmpty()

private fun strings(list: List<String>) = JsonArray(list.map(::JsonPrimitive))

/** The reference's `patch`: a key patched to null is removed, so the saved JSON carries only what the pattern uses. */
fun JsonObject.patch(vararg p: Pair<String, JsonElement?>): JsonObject {
    val next = LinkedHashMap<String, JsonElement>(this)
    for ((k, v) in p) if (v == null) next.remove(k) else next[k] = v
    return JsonObject(next)
}

fun switchType(v: JsonObject, type: String, today: LocalDate): JsonObject {
    if (v.type == type) return v
    val times = (v["times"] as? JsonArray) ?: strings(listOf("06:00"))
    val range = (v["range"] as? JsonObject)?.takeIf { "startDate" in it }
        ?: buildJsonObject { put("startDate", today.toString()); put("noEnd", true) }
    return buildJsonObject {
        put("type", type)
        when (type) {
            "once" -> put("at", if (v.type == "interval") v.text("startAt").orEmpty() else "")
            "interval" -> { put("every", 1); put("unit", "hours"); put("startAt", if (v.type == "once") v.text("at").orEmpty() else "") }
            "daily" -> { put("every", 1); put("times", times); put("range", range) }
            "weekly" -> { put("every", 1); put("days", JsonArray(emptyList())); put("times", times); put("range", range) }
            "monthly" -> { put("every", 1); put("dayOfMonth", 1); put("times", times); put("range", range) }
            "yearly" -> { put("every", 1); put("month", 1); put("dayOfMonth", 1); put("times", times); put("range", range) }
        }
    }
}

private enum class EndKind { NONE, AFTER, BY }

private fun endKind(r: JsonObject?): EndKind = when {
    r != null && "endAfter" in r -> EndKind.AFTER
    r != null && "endBy" in r -> EndKind.BY
    else -> EndKind.NONE
}

/** "2026-11-10T09:30" as its date and time parts; a part not typed yet is "". */
private fun splitAt(at: String): Pair<String, String> {
    val i = at.indexOf('T')
    return if (i < 0) at to "" else at.substring(0, i) to at.substring(i + 1)
}

private fun joinAt(date: String, time: String): String = if (date == "" && time == "") "" else "${date}T$time"

// ------------------------------------------------------------------ the form

/**
 * The recurrence section. [value] is wire JSON that may not parse yet; [onChange] gets the edited JSON. [zone],
 * [now] and [today] are the phone's (S2): the preview and a new range start use them.
 */
@Composable
fun RecurrenceForm(value: JsonObject, onChange: (JsonObject) -> Unit, zone: ZoneId, now: Long, today: LocalDate) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PatternChips(value.type) { onChange(switchType(value, it, today)) }
        Text(
            ScheduleCopy.clockNote(zone.id, formatInZone(now, zone)), Modifier.testTag("recurrence-zone"),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PatternFields(value, today) { onChange(value.patch(*it)) }
        if ("times" in value) TimesField(value.texts("times")) { onChange(value.patch("times" to strings(it))) }
        if (value.type == "interval" || "times" in value) RangeFields(value, today, onChange)
        Preview(value, zone, now)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PatternChips(type: String, onPick: (String) -> Unit) {
    FlowRow(
        Modifier.semantics { contentDescription = ScheduleCopy.PATTERN },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for ((t, label) in ScheduleCopy.PATTERNS) {
            FilterChip(
                selected = type == t, onClick = { onPick(t) }, label = { Text(label) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("pattern:$t"),
            )
        }
    }
}

@Composable
private fun DateTimeFields(label: String, at: String, tag: String, today: LocalDate, onChange: (String) -> Unit) {
    val (date, time) = splitAt(at)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(
                date, { onChange(joinAt(it.trim(), time)) }, ScheduleCopy.DATE, "$tag-date",
                Modifier.weight(1f), placeholder = ScheduleCopy.DATE_HINT,
                trailing = { DatePickButton(date, today, { onChange(joinAt(it, time)) }, "$tag-date-pick") },
            )
            TextInput(
                time, { onChange(joinAt(date, it.trim())) }, ScheduleCopy.TIME, "$tag-time",
                Modifier.weight(1f), placeholder = ScheduleCopy.TIME_HINT,
                trailing = { TimePickButton(time, { onChange(joinAt(date, it)) }, "$tag-time-pick") },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PatternFields(value: JsonObject, today: LocalDate, patch: (Array<out Pair<String, JsonElement?>>) -> Unit) {
    fun set(vararg p: Pair<String, JsonElement?>) = patch(p)
    when (value.type) {
        "once" -> DateTimeFields(ScheduleCopy.DATE_AND_TIME, value.text("at").orEmpty(), "once", today) { set("at" to JsonPrimitive(it)) }
        "interval" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            NumField(value.int("every") ?: 1, { set("every" to JsonPrimitive(it)) }, ScheduleCopy.EVERY, "interval-every")
            Text(ScheduleCopy.UNIT, style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((u, label) in listOf("minutes" to ScheduleCopy.MINUTES, "hours" to ScheduleCopy.HOURS)) {
                    FilterChip(
                        selected = value.text("unit") == u, onClick = { set("unit" to JsonPrimitive(u)) }, label = { Text(label) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("interval-unit:$u"),
                    )
                }
            }
            DateTimeFields(ScheduleCopy.START_AT, value.text("startAt").orEmpty(), "interval-start", today) { set("startAt" to JsonPrimitive(it)) }
        }
        "daily" -> {
            val weekdays = (value["weekdaysOnly"] as? JsonPrimitive)?.content == "true"
            Column {
                RadioRow(
                    ScheduleCopy.EVERY_N_DAYS, !weekdays,
                    onSelect = { set("every" to JsonPrimitive(value.int("every") ?: 1), "weekdaysOnly" to null) }, tag = "daily-every",
                ) {
                    NumField(value.int("every") ?: 1, { set("every" to JsonPrimitive(it), "weekdaysOnly" to null) }, ScheduleCopy.NUMBER_OF_DAYS, "daily-days")
                }
                RadioRow(
                    ScheduleCopy.EVERY_WEEKDAY, weekdays,
                    onSelect = { set("weekdaysOnly" to JsonPrimitive(true), "every" to null) }, tag = "daily-weekdays",
                )
            }
        }
        "weekly" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(ScheduleCopy.RECUR_EVERY)
                NumField(value.int("every") ?: 1, { set("every" to JsonPrimitive(it)) }, ScheduleCopy.WEEKS_BETWEEN, "weekly-every")
                Text(ScheduleCopy.WEEKS_ON)
            }
            val days = value.texts("days")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((d, label) in ScheduleCopy.WEEKDAYS) {
                    FilterChip(
                        selected = d in days,
                        onClick = {
                            val on = d !in days
                            set("days" to strings(ScheduleCopy.WEEKDAYS.map { it.first }.filter { x -> if (x == d) on else x in days }))
                        },
                        label = { Text(label) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("weekday:$d"),
                    )
                }
            }
        }
        "monthly", "yearly" -> DayRuleFields(value) { patch(it) }
    }
}

@Composable
private fun DayRuleFields(value: JsonObject, patch: (Array<out Pair<String, JsonElement?>>) -> Unit) {
    fun set(vararg p: Pair<String, JsonElement?>) = patch(p)
    val byDay = "dayOfMonth" in value
    val yearly = value.type == "yearly"
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(ScheduleCopy.RECUR_EVERY)
            NumField(
                value.int("every") ?: 1, { set("every" to JsonPrimitive(it)) },
                if (yearly) ScheduleCopy.YEARS_BETWEEN else ScheduleCopy.MONTHS_BETWEEN, "rule-every",
            )
            Text(if (yearly) ScheduleCopy.YEAR_UNIT else ScheduleCopy.MONTH_UNIT)
        }
        if (yearly) {
            ChoiceField(
                ScheduleCopy.MONTH, (value.int("month") ?: 1).toString(),
                ScheduleCopy.MONTHS.mapIndexed { i, m -> Choice((i + 1).toString(), m) },
                onPick = { set("month" to JsonPrimitive(it.toInt())) }, tag = "rule-month",
            )
        }
        RadioRow(
            ScheduleCopy.ON_DAY, byDay, onSelect = { set("dayOfMonth" to JsonPrimitive(1), "ordinal" to null, "weekday" to null) }, tag = "rule-onDay",
        ) {
            NumField(
                value.int("dayOfMonth") ?: 1, { set("dayOfMonth" to JsonPrimitive(it)) }, ScheduleCopy.DAY_OF_MONTH, "rule-dayOfMonth",
                max = 31, enabled = byDay,
            )
        }
        RadioRow(
            ScheduleCopy.ON_THE, !byDay,
            onSelect = { set("ordinal" to JsonPrimitive("first"), "weekday" to JsonPrimitive("mon"), "dayOfMonth" to null) }, tag = "rule-onThe",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceField(
                    ScheduleCopy.ORDINAL, value.text("ordinal") ?: "first", ScheduleCopy.ORDINALS.map { (v, l) -> Choice(v, l) },
                    onPick = { set("ordinal" to JsonPrimitive(it)) }, tag = "rule-ordinal", enabled = !byDay,
                )
                ChoiceField(
                    ScheduleCopy.WEEKDAY, value.text("weekday") ?: "mon", ScheduleCopy.DAY_NAMES.map { (v, l) -> Choice(v, l) },
                    onPick = { set("weekday" to JsonPrimitive(it)) }, tag = "rule-weekday", enabled = !byDay,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimesField(times: List<String>, onChange: (List<String>) -> Unit) {
    var draft by rememberSaveable { mutableStateOf("") }
    var bad by rememberSaveable { mutableStateOf(false) }
    fun addTime(t: String) {
        bad = false
        draft = ""
        if (t !in times) onChange((times + t).sorted())
    }
    fun add() {
        val t = normaliseTime(draft)
        if (t == null) { bad = true; return } // the draft stays, with the format beside it
        addTime(t)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(ScheduleCopy.TIMES, style = MaterialTheme.typography.bodyMedium)
        FlowRow(Modifier.semantics { contentDescription = ScheduleCopy.TIMES }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            times.forEachIndexed { i, t ->
                // Only the × removes a time: the time itself is not a button, so a stray tap on it does nothing.
                Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.testTag("time-chip:$i")) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(t, Modifier.padding(start = 12.dp, end = 4.dp).testTag("time:$i"))
                        IconButton(
                            onClick = { onChange(times.filter { it != t }) },
                            modifier = Modifier.semantics { contentDescription = ScheduleCopy.removeTime(t) }.testTag("time-remove:$i"),
                        ) { Text("×") }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(
                draft, { draft = it; bad = false }, ScheduleCopy.NEW_TIME, "times-new", Modifier.weight(1f),
                placeholder = ScheduleCopy.TIME_HINT, keyboard = KeyboardType.Ascii,
                // The picker adds its time at once, as Add time does with a typed one.
                trailing = { TimePickButton(draft, ::addTime, "times-new-pick") },
            )
            OutlinedButton(onClick = ::add, modifier = Modifier.heightIn(min = 48.dp).testTag("times-add")) { Text(ScheduleCopy.ADD_TIME) }
        }
        if (bad) {
            Text(ScheduleCopy.TIME_FORMAT, Modifier.testTag("times-error"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RangeFields(value: JsonObject, today: LocalDate, onChange: (JsonObject) -> Unit) {
    val calendar = value.type != "interval"
    val range = value["range"] as? JsonObject
    val kind = endKind(range)
    val startDate = if (calendar) range?.text("startDate").orEmpty() else ""
    // Writes the range: calendar patterns always carry one; a Fixed delay's is optional.
    fun setEnd(end: Pair<String, JsonElement>?) {
        if (!calendar) {
            onChange(value.patch("range" to end?.let { JsonObject(mapOf(it)) }))
        } else {
            val e = end ?: ("noEnd" to JsonPrimitive(true))
            onChange(value.patch("range" to JsonObject(linkedMapOf("startDate" to JsonPrimitive(startDate), e))))
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(ScheduleCopy.RANGE, style = MaterialTheme.typography.bodyMedium)
        if (calendar) {
            val setStart = { d: String -> onChange(value.patch("range" to (range ?: JsonObject(emptyMap())).patch("startDate" to JsonPrimitive(d)))) }
            TextInput(
                startDate, { setStart(it.trim()) },
                ScheduleCopy.START_DATE, "range-start", placeholder = ScheduleCopy.DATE_HINT,
                trailing = { DatePickButton(startDate, today, setStart, "range-start-pick") },
            )
        }
        RadioRow(ScheduleCopy.NO_END, kind == EndKind.NONE, onSelect = { setEnd(if (calendar) "noEnd" to JsonPrimitive(true) else null) }, tag = "range-noEnd")
        RadioRow(ScheduleCopy.END_AFTER, kind == EndKind.AFTER, onSelect = { setEnd("endAfter" to JsonPrimitive(1)) }, tag = "range-endAfter") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField(
                    range?.int("endAfter") ?: 1, { setEnd("endAfter" to JsonPrimitive(it)) }, ScheduleCopy.NUMBER_OF_OCCURRENCES, "range-count",
                    enabled = kind == EndKind.AFTER,
                )
                Text(ScheduleCopy.OCCURRENCES_UNIT)
            }
        }
        RadioRow(ScheduleCopy.END_BY, kind == EndKind.BY, onSelect = { setEnd("endBy" to JsonPrimitive("")) }, tag = "range-endBy") {
            val endBy = range?.text("endBy").orEmpty()
            TextInput(
                endBy, { setEnd("endBy" to JsonPrimitive(it.trim())) }, ScheduleCopy.END_DATE, "range-endDate",
                placeholder = ScheduleCopy.DATE_HINT, enabled = kind == EndKind.BY,
                trailing = {
                    DatePickButton(
                        endBy, parseTypedDate(startDate) ?: today, { setEnd("endBy" to JsonPrimitive(it)) }, "range-endDate-pick",
                        enabled = kind == EndKind.BY,
                    )
                },
            )
        }
    }
}

/** What the preview shows: the next starts, or why there are none. */
sealed interface PreviewState {
    data class Starts(val at: List<Instant>) : PreviewState
    data class NoPreview(val why: String) : PreviewState
}

/** The next [PREVIEW_STARTS] starts after [now] in [zone], or the first reason the pattern does not parse yet. */
fun previewStarts(value: JsonObject, zone: ZoneId, now: Long): PreviewState {
    return when (val r = parseRecurrence(value)) {
        is RecurrenceParse.Invalid -> PreviewState.NoPreview(r.problems.firstOrNull() ?: ScheduleCopy.NO_PREVIEW)
        is RecurrenceParse.Ok -> {
            val out = ArrayList<Instant>(PREVIEW_STARTS)
            var after = Instant.ofEpochMilli(now)
            while (out.size < PREVIEW_STARTS) {
                val slot = nextOccurrence(r.value, zone, after) ?: break
                out += slot.at
                after = slot.at
            }
            PreviewState.Starts(out)
        }
    }
}

@Composable
private fun Preview(value: JsonObject, zone: ZoneId, now: Long) {
    val state = remember(value, zone, now) { runCatching { previewStarts(value, zone, now) }.getOrElse { PreviewState.NoPreview(ScheduleCopy.NO_PREVIEW) } }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.testTag("preview"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(ScheduleCopy.NEXT_STARTS, Modifier.testTag("preview-heading"), fontWeight = FontWeight.Medium)
        when (state) {
            is PreviewState.NoPreview -> Text(state.why, Modifier.testTag("preview-none"), color = muted)
            is PreviewState.Starts -> {
                if (state.at.isEmpty()) {
                    Text(ScheduleCopy.noUpcoming(zone.id), Modifier.testTag("preview-none"), color = muted)
                } else {
                    state.at.forEachIndexed { i, t -> Text(formatInZone(t.toEpochMilli(), zone), Modifier.testTag("preview-start:$i")) }
                }
                Text(ScheduleCopy.enableZone(zone.id), Modifier.testTag("preview-zone"), style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
    }
}
