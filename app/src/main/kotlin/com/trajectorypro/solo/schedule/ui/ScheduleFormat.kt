// Port of MissionCommander src/components/schedules/schedule-format.ts (Copyright 2026 Dennis L. Brandl,
// Apache License 2.0), function by function, plus `describePath` from master-schedule-model.ts (the Enable
// dialog needs it before Task 14's editor model lands; that task reuses this one).

package com.trajectorypro.solo.schedule.ui

import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.views.NeedsAttention
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException

private val IN_ZONE = DateTimeFormatter.ofPattern("EEE MMM d, HH:mm", Locale.US)
private val SLOT = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.US)
private val LONG_SLOT = DateTimeFormatter.ofPattern("EEEE HH:mm", Locale.US)

/** "Mon Nov 9, 09:00" in [zone]. */
fun formatInZone(at: Long, zone: ZoneId): String = Instant.ofEpochMilli(at).atZone(zone).format(IN_ZONE)

/** "Fri 10:00", as the Resume dialog words the missed window. */
fun formatSlot(at: Long, zone: ZoneId): String = Instant.ofEpochMilli(at).atZone(zone).format(SLOT)

/** "Monday 09:14", the long weekday the Resume dialog's first line uses. */
fun formatLongSlot(at: Long, zone: ZoneId): String = Instant.ofEpochMilli(at).atZone(zone).format(LONG_SLOT)

/** "4 days 2 hours", "3 hours", "12 minutes": how long ago, in words. */
fun agoText(from: Long, now: Long): String {
    val mins = maxOf(0L, (now - from) / 60_000L)
    val days = mins / 1440
    val hours = (mins % 1440) / 60
    fun unit(n: Long, w: String) = "$n $w${if (n == 1L) "" else "s"}"
    if (days > 0) return if (hours > 0) "${unit(days, "day")} ${unit(hours, "hour")}" else unit(days, "day")
    if (hours > 0) return unit(hours, "hour")
    return unit(mins, "minute")
}

val STATUS_LABEL: Map<String, String> = mapOf(
    RuntimeScheduleStatus.ACTIVE to "Active",
    RuntimeScheduleStatus.PAUSED to "Paused",
    RuntimeScheduleStatus.CANCELLED to "Cancelled",
    RuntimeScheduleStatus.FINISHED to "Finished",
)

fun statusLabel(status: String): String = STATUS_LABEL[status] ?: status

/** What needs a person, in plain words, for the pill's line and the detail header. */
fun needsAttentionText(a: NeedsAttention): String {
    val out = ArrayList<String>(3)
    if (a.failed > 0) out += "${a.failed} failed to start"
    if (a.lost > 0) out += "${a.lost} lost"
    if (a.missedWindow) out += "missed starts need a decision"
    return out.joinToString(", ")
}

private val INDEXED = Regex("""^(\w+)\[(\d+)]$""")

/** `items[1].chain[0].params.Lot` as "Start item 2, chained item 1, Lot". */
fun describePath(path: String): String {
    if (path == "") return "Schedule"
    val parts = ArrayList<String>()
    for (seg in path.split('.')) {
        val m = INDEXED.matchEntire(seg)
        if (m != null) {
            val (name, n) = m.destructured
            parts += when (name) {
                "items" -> "Start item ${n.toInt() + 1}"
                "chain" -> "chained item ${n.toInt() + 1}"
                else -> seg
            }
        } else when (seg) {
            "items" -> parts += "Start list"
            "recurrence" -> parts += "Recurrence"
            "name" -> parts += "Name"
            "params", "workflow" -> Unit
            else -> parts += seg
        }
    }
    return parts.joinToString(", ")
}

/** The reference's `apiErrorMessage(err, fallback)`: a [ScheduleError]'s own message, else [fallback]. */
fun scheduleErrorText(e: Throwable, fallback: String): String {
    if (e is CancellationException) throw e
    return (e as? ScheduleError)?.message?.takeIf { it.isNotBlank() } ?: fallback
}
