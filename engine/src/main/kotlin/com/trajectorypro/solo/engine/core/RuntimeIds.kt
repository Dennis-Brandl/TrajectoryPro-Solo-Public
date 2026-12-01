package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.store.RuntimeCounters
import com.trajectorypro.solo.engine.store.StoreTx
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Runtime ID allocation and rendering (E.5; mission-control-db `allocateRuntimeIdentity` and
 * `lib/runtime-id.ts`).
 *
 * Standalone Solo has no work center: ONE device-wide set of counters ([RuntimeCounters]) is
 * kept in the store and the `{WC}` token renders as `WC` (an empty name). The template is the
 * built-in `RW-{SEQ}` until a Settings task adds a configurable one; template validation (E.5
 * "Validation") belongs to that task. `now` is the engine clock (the reference uses the creating
 * process's wall clock) so tests stay deterministic.
 */
internal object RuntimeIds {
    const val DEFAULT_TEMPLATE = "RW-{SEQ}"
    private const val MAX_PROBES = 1000
    private val TOKEN = Regex("""\{([A-Za-z]+)(?::(\d))?\}""")
    private val DATE_TOKENS = setOf("YYYY", "YY", "MM", "DD", "HH", "mm", "ss")

    data class Identity(val runtimeNumber: Int, val runtimeLabel: String)

    private fun two(n: Int) = n.toString().padStart(2, '0')

    private fun dateToken(name: String, t: ZonedDateTime): String = when (name) {
        "YYYY" -> t.year.toString().padStart(4, '0')
        "YY" -> t.year.toString().padStart(4, '0').takeLast(2)
        "MM" -> two(t.monthValue)
        "DD" -> two(t.dayOfMonth)
        "HH" -> two(t.hour)
        "mm" -> two(t.minute)
        "ss" -> two(t.second)
        else -> error(name)
    }

    /** `{WC}` = name upper-cased, runs outside `[A-Z0-9]` -> `-`, trimmed, cut to 24, empty -> `WC`. */
    fun wcToken(workCenterName: String): String {
        val s = workCenterName.uppercase(java.util.Locale.ROOT).replace(Regex("[^A-Z0-9]+"), "-").trim('-')
        return s.take(24).trim('-').ifEmpty { "WC" }
    }

    private fun template(t: String?): String = t?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_TEMPLATE

    fun render(template: String?, nowMs: Long, zone: ZoneId, workCenterName: String, seq: Int): String {
        val t = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        return TOKEN.replace(template(template)) { m ->
            val name = m.groupValues[1]
            when {
                name in DATE_TOKENS -> dateToken(name, t)
                name == "WC" -> wcToken(workCenterName)
                name == "SEQ" -> {
                    val w = m.groupValues[2].toIntOrNull()
                    if (w != null) seq.toString().padStart(w, '0') else seq.toString()
                }
                else -> m.value
            }
        }
    }

    /** The concatenated date/time tokens only (`""` for the default template). */
    fun bucket(template: String?, nowMs: Long, zone: ZoneId): String {
        val t = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        return TOKEN.findAll(template(template)).map { it.groupValues[1] }.filter { it in DATE_TOKENS }
            .joinToString("") { dateToken(it, t) }
    }

    /** `allocateRuntimeIdentity` steps 2–6, inside the creating transaction. */
    fun allocate(tx: StoreTx, nowMs: Long, zone: ZoneId, template: String? = null, workCenterName: String = ""): Identity {
        val c = tx.runtimeCounters()
        val number = c.nextRuntimeNumber
        val bucket = bucket(template, nowMs, zone)
        val baseSeq = if (c.seqBucket == bucket) c.seqNext else 1
        var label: String? = null
        var nextSeq = baseSeq + MAX_PROBES
        for (seq in baseSeq until baseSeq + MAX_PROBES) {
            val candidate = render(template, nowMs, zone, workCenterName, seq)
            if (!tx.runtimeLabelExists(candidate)) { label = candidate; nextSeq = seq + 1; break }
        }
        val finalLabel = label ?: "${render(template, nowMs, zone, workCenterName, baseSeq + MAX_PROBES - 1)}-$number"
        tx.saveRuntimeCounters(RuntimeCounters(nextRuntimeNumber = number + 1, seqBucket = bucket, seqNext = nextSeq))
        return Identity(number, finalLabel)
    }
}
