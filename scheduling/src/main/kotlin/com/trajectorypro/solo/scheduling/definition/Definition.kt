// Port of mission-control-db/src/scheduling/definition.ts (Copyright 2026 Dennis L. Brandl, Apache
// License 2.0), function by function.
//
// The shape of a Master Schedule as the editor sends it (spec section 5.3), validated by hand.
// Whether workflows and parameters exist is checked elsewhere (a warning on save, enforced at Enable).
//
// Solo rulings: a workflow is {oid, name, version?} (S1); no `manual` / `runOnce` pattern (S10, in
// parseRecurrence). See scheduling/SCHEDULING_CONFORMANCE.md.

package com.trajectorypro.solo.scheduling.definition

import com.trajectorypro.solo.scheduling.jsString
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.recurrence.RecurrenceParse
import com.trajectorypro.solo.scheduling.recurrence.parseRecurrence
import com.trajectorypro.solo.scheduling.recurrence.toJson
import com.trajectorypro.solo.scheduling.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The library lineage `oid`, with `name` frozen for display (S1). */
data class WorkflowRef(val oid: String, val name: String, val version: String?)

/** `triggerOn` is null on a start-list item. */
data class ScheduleItemInput(
    val workflow: WorkflowRef,
    val triggerOn: List<String>?,
    val params: Map<String, ValueSource>,
    val chain: List<ScheduleItemInput>,
)

data class ScheduleDefinition(
    val name: String,
    val description: String?,
    val recurrence: Recurrence,
    val items: List<ScheduleItemInput>,
)

data class DefinitionProblem(val path: String, val code: String, val message: String)

/** Items in one schedule, counting chained ones. */
const val MAX_SCHEDULE_ITEMS = 100

/** Nesting depth with the start list as level 1. */
const val MAX_CHAIN_LEVELS = 8

/** TOO_MANY_ITEMS's message; the editor shows it beside a turned-off Add. */
const val TOO_MANY_ITEMS_MESSAGE = "a schedule holds at most $MAX_SCHEDULE_ITEMS workflows, chained ones included"

/** TOO_DEEP's message; the editor shows it beside a turned-off Add chained workflow. */
const val TOO_DEEP_MESSAGE = "chains go at most $MAX_CHAIN_LEVELS levels deep"

/** How a run can end (the reference's SCHEDULE_ENDINGS). */
val ENDINGS = listOf("completed", "stopped", "aborted", "errored")

sealed interface DefinitionParse {
    data class Ok(val value: ScheduleDefinition) : DefinitionParse
    data class Invalid(val problems: List<DefinitionProblem>) : DefinitionParse
}

/** How deep the raw body may nest, with the body as level 1. Far past anything a valid schedule needs. */
private const val MAX_NESTING = 64

/** A body with more problems than this is answered with the first ones only. */
private const val MAX_PROBLEMS = 20

private class Ctx {
    val problems = mutableListOf<DefinitionProblem>()
    var count = 0
    var tooDeep = false
    var walkStopped = false

    fun add(path: String, code: String, message: String) {
        problems += DefinitionProblem(path, code, message)
    }
}

private val TOP_KEYS = listOf("name", "description", "recurrence", "items")
private val ITEM_KEYS = listOf("workflow", "triggerOn", "params", "chain")
private val WORKFLOW_KEYS = listOf("oid", "name", "version")

/** A misspelled field must be refused: dropping it would make a correction look like a no-op. */
private fun refuseUnknown(input: JsonObject, allowed: List<String>, at: (String) -> String, ctx: Ctx) {
    for (key in input.keys) {
        if (key !in allowed) ctx.add(at(key), "UNKNOWN_FIELD", "unknown field: $key")
    }
}

/** True when [text] holds half of a Unicode character: a high surrogate with no low one after it, or a low one with no high before it. */
fun hasLoneSurrogate(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (Character.isHighSurrogate(c)) {
            if (i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) i++ else return true
        } else if (Character.isLowSurrogate(c)) {
            return true
        }
        i++
    }
    return false
}

/** Storage keeps neither of these in a text value, so one here could only end as a server error. */
private fun textProblem(text: String): String? {
    if (text.contains('\u0000')) return "text cannot contain the NUL character (\\u0000)"
    if (hasLoneSurrogate(text)) return "text cannot contain half of a Unicode character (a lone surrogate, such as \\ud800)"
    return null
}

/**
 * Walks the raw body before anything else reads it. It stops at MAX_NESTING and MAX_PROBLEMS, so a
 * hostile body cannot overflow the stack here. A stopped walk has left part of the body unchecked:
 * the caller must not go on, because later checks also recurse, as [jsString] does on nested arrays.
 */
private fun refuseBadText(value: JsonElement, path: String, depth: Int, ctx: Ctx) {
    fun stopped() = ctx.walkStopped || ctx.problems.size >= MAX_PROBLEMS
    if (value is JsonPrimitive) {
        if (value.isString && value !is JsonNull) textProblem(value.content)?.let { ctx.add(path, "TEXT_INVALID", it) }
        return
    }
    if (value is JsonNull) return
    if (depth > MAX_NESTING) {
        ctx.add(path, "NESTED_TOO_DEEP", "a schedule can be nested at most $MAX_NESTING levels deep")
        ctx.walkStopped = true
        return
    }
    if (value is JsonArray) {
        for ((i, v) in value.withIndex()) {
            if (stopped()) return
            refuseBadText(v, "$path[$i]", depth + 1, ctx)
        }
        return
    }
    for ((k, v) in (value as JsonObject)) {
        if (stopped()) return
        val at = if (path.isNotEmpty()) "$path.$k" else k
        textProblem(k)?.let { ctx.add(at, "TEXT_INVALID", it) }
        refuseBadText(v, at, depth + 1, ctx)
    }
}

private fun isBlank(text: String) = text.trim().isEmpty()

private fun parseItem(input: JsonElement, path: String, level: Int, ctx: Ctx): ScheduleItemInput? {
    ctx.count++
    if (input !is JsonObject) {
        ctx.add(path, "ITEM_INVALID", "an item must be an object")
        return null
    }
    refuseUnknown(input, ITEM_KEYS, { "$path.$it" }, ctx)
    val chained = level > 1
    var workflow = WorkflowRef("", "", null)

    val wf = input["workflow"]
    if (wf is JsonObject) refuseUnknown(wf, WORKFLOW_KEYS, { "$path.workflow.$it" }, ctx)
    val wfName = if (wf is JsonObject) str(wf["name"]) else null
    if (wf !is JsonObject || wfName == null || isBlank(wfName)) {
        ctx.add("$path.workflow", "WORKFLOW_INVALID", "workflow needs a name")
    }
    // S1: the oid is required as well.
    val wfOid = if (wf is JsonObject) str(wf["oid"]) else null
    if (wf is JsonObject && (wfOid == null || isBlank(wfOid))) {
        ctx.add("$path.workflow.oid", "DEFINITION_INVALID", "workflow needs an oid")
    }
    if (wf is JsonObject && wfName != null && !isBlank(wfName) && wfOid != null && !isBlank(wfOid)) {
        val version = str(wf["version"])
        if (wf.containsKey("version") && (version == null || isBlank(version))) {
            ctx.add("$path.workflow.version", "WORKFLOW_INVALID", "workflow version must be text")
        } else {
            workflow = WorkflowRef(wfOid, wfName, version)
        }
    }

    val on = input["triggerOn"]
    var triggerOn: List<String>? = null
    if (!chained) {
        if (on != null && on !is JsonNull) {
            ctx.add("$path.triggerOn", "TRIGGER_ON_NOT_ALLOWED", "a start-list item has nothing to react to, so it has no triggerOn")
        }
    } else if (on !is JsonArray || on.isEmpty()) {
        ctx.add("$path.triggerOn", "TRIGGER_ON_REQUIRED", "a chained item needs at least one ending: ${ENDINGS.joinToString(", ")}")
    } else {
        val ok = mutableListOf<String>()
        for ((i, e) in on.withIndex()) {
            val ending = str(e)
            if (ending == null || ending !in ENDINGS) {
                ctx.add("$path.triggerOn[$i]", "TRIGGER_ON_INVALID", "unknown ending: ${jsString(e)}")
            } else if (ending !in ok) {
                ok += ending
            }
        }
        triggerOn = ok
    }

    val params = LinkedHashMap<String, ValueSource>()
    if (input.containsKey("params")) {
        val raw = input["params"]
        if (raw !is JsonObject) {
            ctx.add("$path.params", "PARAMS_INVALID", "params must be an object")
        } else {
            for ((id, src) in raw) {
                val r = parseValueSource(src, chained)
                r.onSuccess { params[id] = it }
                    .onFailure { ctx.add("$path.params.$id", "VALUE_SOURCE_INVALID", it.message ?: "") }
            }
        }
    }

    val chain = mutableListOf<ScheduleItemInput>()
    if (input.containsKey("chain")) {
        val raw = input["chain"]
        if (raw !is JsonArray) {
            ctx.add("$path.chain", "CHAIN_INVALID", "chain must be a list")
        } else if (raw.isNotEmpty()) {
            if (level >= MAX_CHAIN_LEVELS) {
                ctx.tooDeep = true
            } else {
                for ((i, c) in raw.withIndex()) {
                    parseItem(c, "$path.chain[$i]", level + 1, ctx)?.let { chain += it }
                }
            }
        }
    }
    return ScheduleItemInput(workflow, triggerOn, params, chain)
}

fun parseScheduleDefinition(json: JsonElement): DefinitionParse {
    if (json !is JsonObject) {
        return DefinitionParse.Invalid(listOf(DefinitionProblem("", "DEFINITION_INVALID", "a schedule must be an object")))
    }
    val ctx = Ctx()

    refuseBadText(json, "", 1, ctx)
    if (ctx.walkStopped || ctx.problems.size >= MAX_PROBLEMS) return DefinitionParse.Invalid(ctx.problems.take(MAX_PROBLEMS))
    refuseUnknown(json, TOP_KEYS, { it }, ctx)
    val name = str(json["name"])
    if (name == null || isBlank(name)) ctx.add("name", "NAME_REQUIRED", "a schedule needs a name")
    val description = json["description"]
    if (json.containsKey("description") && str(description) == null) {
        ctx.add("description", "DESCRIPTION_INVALID", "description must be text")
    }

    val rec = parseRecurrence(json["recurrence"] ?: JsonNull)
    if (rec is RecurrenceParse.Invalid) {
        rec.unknownFields.forEach { ctx.add("recurrence.$it", "UNKNOWN_FIELD", "unknown field: $it") }
        // The unknown fields come first in `problems`; each has its row above.
        rec.problems.drop(rec.unknownFields.size).forEach { ctx.add("recurrence", "RECURRENCE_INVALID", it) }
    }

    val items = mutableListOf<ScheduleItemInput>()
    val rawItems = json["items"]
    if (rawItems !is JsonArray || rawItems.isEmpty()) {
        ctx.add("items", "ITEMS_REQUIRED", "a schedule needs at least one workflow to start")
    } else {
        for ((i, it) in rawItems.withIndex()) parseItem(it, "items[$i]", 1, ctx)?.let { p -> items += p }
        if (ctx.count > MAX_SCHEDULE_ITEMS) {
            ctx.add("items", "TOO_MANY_ITEMS", TOO_MANY_ITEMS_MESSAGE)
        }
        if (ctx.tooDeep) ctx.add("items", "TOO_DEEP", TOO_DEEP_MESSAGE)
    }

    if (ctx.problems.isNotEmpty() || rec !is RecurrenceParse.Ok) return DefinitionParse.Invalid(ctx.problems.take(MAX_PROBLEMS))
    return DefinitionParse.Ok(ScheduleDefinition(name!!.trim(), str(description), rec.value, items))
}

// ------------------------------------------------------------------- wire

private fun ScheduleItemInput.toJson(): JsonObject = buildJsonObject {
    put("workflow", buildJsonObject {
        put("oid", workflow.oid)
        put("name", workflow.name)
        if (workflow.version != null) put("version", workflow.version)
    })
    if (triggerOn != null) put("triggerOn", JsonArray(triggerOn.map { JsonPrimitive(it) }))
    if (params.isNotEmpty()) put("params", JsonObject(params.mapValues { it.value.toJson() }))
    if (chain.isNotEmpty()) put("chain", JsonArray(chain.map { it.toJson() }))
}

/** The wire shape the editor sends: name, description, recurrence, items; an empty `params` / `chain` is left out. */
fun ScheduleDefinition.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    if (description != null) put("description", description)
    put("recurrence", recurrence.toJson())
    put("items", JsonArray(items.map { it.toJson() }))
}
