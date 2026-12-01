// Port of mission-control-db/src/scheduling/values.ts (Copyright 2026 Dennis L. Brandl, Apache
// License 2.0), function by function.
//
// Starting-value sources for scheduled workflows (spec section 5.6). Pure: no database access.
// Every source resolves to a string, as all starting parameters do.

package com.trajectorypro.solo.scheduling.definition

import com.trajectorypro.solo.scheduling.jsString
import com.trajectorypro.solo.scheduling.recurrence.Slot
import com.trajectorypro.solo.scheduling.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class OccurrenceKind {
    DATE, DATETIME, NUMBER;

    /** The reference's `from` / placeholder name. */
    val wire: String get() = "occurrence." + name.lowercase()

    companion object {
        fun ofWire(s: String): OccurrenceKind? = entries.firstOrNull { it.wire == s }
    }
}

sealed interface ValueSource {
    data class Fixed(val value: String) : ValueSource

    /** `trigger.input` (output = false) or `trigger.output` (output = true). */
    data class Trigger(val output: Boolean, val name: String, val fallback: String?) : ValueSource
    data class Occurrence(val kind: OccurrenceKind, val fallback: String?) : ValueSource
    data class Template(val template: String, val fallback: String?) : ValueSource
}

/** The triggering run's starting values and outputs, keyed by parameter id. */
data class TriggerValues(val inputs: Map<String, String>, val outputs: Map<String, String>)

/** [trigger] is null on a start-list item. */
data class ResolveContext(val slot: Slot, val zone: ZoneId, val trigger: TriggerValues?)

private val PLACEHOLDER = Regex("""\{([^{}]*)\}""")
private val TRIGGER_PLACEHOLDER = Regex("""trigger\.(input|output)\.(.+)""")
private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
private val DATETIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

// ------------------------------------------------------------------ parsing

/** Placeholder names in `template`, in order. */
private fun placeholders(template: String): List<String> = PLACEHOLDER.findAll(template).map { it.groupValues[1] }.toList()

private fun placeholderProblem(name: String, allowTrigger: Boolean): String? {
    if (OccurrenceKind.ofWire(name) != null) return null
    if (!TRIGGER_PLACEHOLDER.matches(name)) return "unknown placeholder {$name}"
    if (!allowTrigger) return "{$name} needs a triggering run, which a start-list item does not have"
    return null
}

private class ValueSourceInvalid(message: String) : IllegalArgumentException(message)

/**
 * Validate one value source. [allowTrigger] is false for start-list items. Returns a normalized copy
 * (only known keys) or a failure whose message is the reference's one plain-words message.
 */
fun parseValueSource(json: JsonElement, allowTrigger: Boolean): Result<ValueSource> {
    fun bad(message: String): Result<ValueSource> = Result.failure(ValueSourceInvalid(message))
    if (json !is JsonObject) return bad("a value source must be an object")
    val forms = listOf("value", "from", "template").filter { json.containsKey(it) }
    if (forms.size != 1) return bad("needs exactly one of value, from, template")
    val form = forms[0]
    val fromText = str(json["from"])
    val allowed = when {
        form == "value" -> listOf("value")
        form == "template" -> listOf("template", "fallback")
        fromText == "trigger.input" || fromText == "trigger.output" -> listOf("from", "name", "fallback")
        else -> listOf("from", "fallback")
    }
    json.keys.firstOrNull { it !in allowed }?.let { return bad("unknown key: $it") }
    if (json.containsKey("fallback") && str(json["fallback"]) == null) return bad("fallback must be text")
    val fallback = str(json["fallback"])

    if (form == "value") {
        val v = str(json["value"]) ?: return bad("value must be text")
        return Result.success(ValueSource.Fixed(v))
    }
    if (form == "template") {
        val t = str(json["template"]) ?: return bad("template must be text")
        for (name in placeholders(t)) placeholderProblem(name, allowTrigger)?.let { return bad(it) }
        return Result.success(ValueSource.Template(t, fallback))
    }
    val from = json["from"] ?: JsonNull
    if (fromText == "trigger.input" || fromText == "trigger.output") {
        if (!allowTrigger) return bad("$fromText needs a triggering run, which a start-list item does not have")
        val name = str(json["name"])
        if (name == null || name == "") return bad("$fromText needs a name")
        return Result.success(ValueSource.Trigger(output = fromText == "trigger.output", name = name, fallback = fallback))
    }
    val kind = fromText?.let { OccurrenceKind.ofWire(it) }
    if (kind != null) return Result.success(ValueSource.Occurrence(kind, fallback))
    return bad("unknown source: ${jsString(from)}")
}

/** The reference wire shape, in the reference's key order. */
fun ValueSource.toJson(): JsonObject = buildJsonObject {
    when (this@toJson) {
        is ValueSource.Fixed -> put("value", value)
        is ValueSource.Trigger -> {
            put("from", if (output) "trigger.output" else "trigger.input")
            put("name", name)
            if (fallback != null) put("fallback", fallback)
        }
        is ValueSource.Occurrence -> {
            put("from", kind.wire)
            if (fallback != null) put("fallback", fallback)
        }
        is ValueSource.Template -> {
            put("template", template)
            if (fallback != null) put("fallback", fallback)
        }
    }
}

// --------------------------------------------------------------- resolution

sealed interface Resolved {
    data class Ok(val values: Map<String, String>) : Resolved
    data class Missing(val reason: String) : Resolved
}

private sealed interface One {
    data class Value(val value: String) : One
    data class NoValue(val reason: String) : One
}

private fun noValue(name: String) = One.NoValue("$name has no value from the triggering run")

private fun occurrenceValue(kind: OccurrenceKind, ctx: ResolveContext): String {
    if (kind == OccurrenceKind.NUMBER) return ctx.slot.number.toString()
    val local = ctx.slot.at.atZone(ctx.zone)
    return local.format(if (kind == OccurrenceKind.DATE) DATE_FORMAT else DATETIME_FORMAT)
}

private fun triggerValue(output: Boolean, name: String, ctx: ResolveContext): String {
    val t = ctx.trigger ?: return ""
    return (if (output) t.outputs else t.inputs)[name] ?: ""
}

private fun resolveOne(src: ValueSource, ctx: ResolveContext): One {
    if (src is ValueSource.Fixed) return One.Value(src.value)
    val fallback = when (src) {
        is ValueSource.Trigger -> src.fallback
        is ValueSource.Occurrence -> src.fallback
        is ValueSource.Template -> src.fallback
        is ValueSource.Fixed -> null
    }
    fun empty(name: String): One = if (fallback != null) One.Value(fallback) else noValue(name)

    when (src) {
        is ValueSource.Template -> {
            var missing: String? = null
            val text = PLACEHOLDER.replace(src.template) { m ->
                val name = m.groupValues[1]
                val t = TRIGGER_PLACEHOLDER.matchEntire(name)
                // Parsing admits only occurrence.* and trigger.* names; the reference treats any other as a datetime.
                val v = if (t != null) {
                    triggerValue(t.groupValues[1] == "output", t.groupValues[2], ctx)
                } else {
                    occurrenceValue(OccurrenceKind.ofWire(name) ?: OccurrenceKind.DATETIME, ctx)
                }
                if (v == "" && missing == null) missing = if (t != null) t.groupValues[2] else name
                v
            }
            return missing?.let { empty(it) } ?: One.Value(text)
        }
        is ValueSource.Trigger -> {
            val v = triggerValue(src.output, src.name, ctx)
            return if (v == "") empty(src.name) else One.Value(v)
        }
        is ValueSource.Occurrence -> return One.Value(occurrenceValue(src.kind, ctx))
        is ValueSource.Fixed -> return One.Value(src.value)
    }
}

/** Resolve every starting parameter, or report the first one that has no value. */
fun resolveParams(params: Map<String, ValueSource>, ctx: ResolveContext): Resolved {
    val values = LinkedHashMap<String, String>()
    for ((id, src) in params) {
        when (val r = resolveOne(src, ctx)) {
            is One.Value -> values[id] = r.value
            is One.NoValue -> return Resolved.Missing(r.reason)
        }
    }
    return Resolved.Ok(values)
}
