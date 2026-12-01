package com.trajectorypro.solo.history

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.abs
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The History tab's and record's text formats (Task 12). Every time is shown in the zone the caller passes.

private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val HH_MM_SS: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
private val MEDIUM_DATE: DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)

fun localDate(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
fun hhmm(ms: Long, zone: ZoneId): String = HH_MM.withZone(zone).format(Instant.ofEpochMilli(ms))
fun hhmmss(ms: Long, zone: ZoneId): String = HH_MM_SS.withZone(zone).format(Instant.ofEpochMilli(ms))

/** `{medium date} {HH:mm:ss}` (the record's Started / Finished). */
fun dateTime(ms: Long, zone: ZoneId): String = "${MEDIUM_DATE.withZone(zone).format(Instant.ofEpochMilli(ms))} ${hhmmss(ms, zone)}"

/** The list's day header: `Today`, `Yesterday`, else the medium date. */
fun dayLabel(day: LocalDate, today: LocalDate): String = when (day) {
    today -> "Today"
    today.minusDays(1) -> "Yesterday"
    else -> MEDIUM_DATE.format(day)
}

private fun two(n: Long): String = n.toString().padStart(2, '0')
private fun two(n: Int): String = n.toString().padStart(2, '0')

/** `—` when the run never started, else `{h}h {mm}m` / `{m}m {ss}s` / `{s}s`. */
fun durationText(startedAt: Long?, finishedAt: Long): String {
    if (startedAt == null) return "—"
    val s = ((finishedAt - startedAt) / 1000L).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    return when {
        h > 0 -> "${h}h ${two(m)}m"
        m > 0 -> "${m}m ${two(s % 60)}s"
        else -> "${s}s"
    }
}

/** `Times are {zone} (UTC±hh:mm)`, with the zone's offset at [atMs]. */
fun zoneLine(zone: ZoneId, atMs: Long): String {
    val seconds = zone.rules.getOffset(Instant.ofEpochMilli(atMs)).totalSeconds
    val sign = if (seconds < 0) "-" else "+"
    val a = abs(seconds)
    return "Times are ${zone.id} (UTC$sign${two(a / 3600)}:${two((a % 3600) / 60)})"
}

/** A parameter value as text: a primitive's content, null as empty, anything else as its JSON. */
fun valueText(v: JsonElement?): String = when (v) {
    null, JsonNull -> ""
    is JsonPrimitive -> v.content
    else -> v.toString()
}

/** `k = v · …`, or null when there is nothing. */
fun pairsText(o: JsonObject?): String? =
    o?.takeIf { it.isNotEmpty() }?.entries?.joinToString(" · ") { (k, v) -> "$k = ${valueText(v)}" }

/**
 * A step run's result word. The engine writes `completed` / `failed` (its ERRORED trace) / `aborted` / `cancelled`
 * (step-state words `Completed` / `Errored` / `Aborted` / `Cancelled`) and `stopped` for steps a Stop ended (the
 * run's status word `Stopped`). An unknown result shows capitalised, like the words around it.
 */
fun stepResultWord(result: String): String = when (result.lowercase()) {
    "completed" -> "Completed"
    "failed", "errored" -> "Errored"
    "aborted" -> "Aborted"
    "cancelled" -> "Cancelled"
    "stopped" -> "Stopped"
    else -> result.replaceFirstChar { it.titlecase() }
}

/**
 * The signature method word: `fingerprint or face` (biometric), `screen lock` (device credential) or
 * `fingerprint, face or screen lock` (device_lock: Android 10 cannot say which unlock was used).
 */
fun methodWord(method: String?): String? = when (method) {
    "biometric" -> "fingerprint or face"
    "device_credential" -> "screen lock"
    "device_lock" -> "fingerprint, face or screen lock"
    else -> null
}

/** A YES_NO decision as shown: `Yes` / `No`, anything else as stored. */
fun decisionWord(decision: String): String = when (decision) {
    "yes" -> "Yes"
    "no" -> "No"
    else -> decision
}

/** A control event's log text, plus ` — reason: {reason}` when one was given. */
fun controlEventText(verb: String, effect: String, reason: String?): String {
    val base = when (effect) {
        "skip_cleanup" -> if (verb == "abort") "Abort cleanup skipped" else "Stop cleanup skipped"
        "escalate" -> if (verb == "abort") "Abort requested (escalated)" else "Stop requested"
        else -> if (verb == "abort") "Abort requested" else "Stop requested"
    }
    return if (reason.isNullOrBlank()) base else "$base — reason: $reason"
}
