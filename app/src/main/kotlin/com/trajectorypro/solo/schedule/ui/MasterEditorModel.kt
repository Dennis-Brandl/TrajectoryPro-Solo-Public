// Port of MissionCommander src/components/schedules/master-schedule-model.ts (Copyright 2026 Dennis L. Brandl,
// Apache License 2.0), function by function. `describePath` lives in ScheduleFormat.kt (Task 12 moved it there
// for the Enable dialog); `problemsOf` is `ScheduleError.problems`.
//
// Solo rulings: an item names its workflow by lineage `oid` with `name` frozen for display (S1); the picker has one
// workflow per lineage, so `representative` falls back to that lineage's one row for a pinned other version; no
// drag and drop on the phone (no `dropItem`); a loaded definition is typed, so the reference's `hadParams` (a
// stored `params: {}`) cannot occur. "In this work center" reads "in the library": there are no work centers.

package com.trajectorypro.solo.schedule.ui

import com.trajectorypro.solo.library.versions.compareVersions
import com.trajectorypro.solo.scheduling.definition.ENDINGS
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.ScheduleItemInput
import com.trajectorypro.solo.scheduling.definition.ValueSource
import com.trajectorypro.solo.scheduling.definition.toJson
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.recurrence.toJson
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import com.trajectorypro.solo.scheduling.definition.OccurrenceKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The editor works on a tree of EditorItem (a ScheduleItemInput plus a key and a note) and turns it into the wire
// definition on Save. :scheduling's parseScheduleDefinition is the only validator.

val ENDING_LABEL: Map<String, String> = mapOf("completed" to "Completed", "stopped" to "Stopped", "aborted" to "Aborted", "errored" to "Errored")

data class EditorItem(
    val key: String,
    /** The library lineage (S1); "" until a workflow is chosen. */
    val workflowOid: String,
    val workflowName: String,
    /** null = "Resolve at Enable". */
    val version: String?,
    val triggerOn: List<String>,
    val params: Map<String, ValueSource>,
    val chain: List<EditorItem>,
    /** Stored blank fixed values: kept, so an unchanged Save reproduces the stored body (blanks the user makes go). */
    val keepBlank: Set<String> = emptySet(),
    /** A one-line remark shown under the item after its workflow changed; never saved. */
    val note: String? = null,
)

data class EditorState(
    val name: String,
    val description: String,
    /** The recurrence as wire JSON: the form edits it field by field, so it may not parse yet. */
    val recurrence: JsonObject,
    val items: List<EditorItem>,
    /** The loaded Master had a description (even blank): it is saved back verbatim. */
    val hadDescription: Boolean = false,
)

data class EditorWarning(val itemKey: String, val text: String)

private val keySeq = AtomicInteger()
fun newKey(): String = "i${keySeq.incrementAndGet()}"

fun newItem(triggerOn: List<String> = emptyList()): EditorItem =
    EditorItem(newKey(), workflowOid = "", workflowName = "", version = null, triggerOn = triggerOn, params = emptyMap(), chain = emptyList())

private fun isEmptyFixed(s: ValueSource) = s is ValueSource.Fixed && s.value == ""

private fun itemFrom(input: ScheduleItemInput): EditorItem = newItem().copy(
    workflowOid = input.workflow.oid,
    workflowName = input.workflow.name,
    version = input.workflow.version,
    triggerOn = input.triggerOn.orEmpty().filter { it in ENDINGS },
    params = LinkedHashMap(input.params),
    keepBlank = input.params.filterValues(::isEmptyFixed).keys,
    chain = input.chain.map(::itemFrom),
)

fun defaultRecurrence(today: LocalDate): JsonObject = buildJsonObject {
    put("type", "daily")
    put("every", 1)
    put("times", JsonArray(listOf(JsonPrimitive("06:00"))))
    put("range", buildJsonObject { put("startDate", today.toString()); put("noEnd", true) })
}

/** [today] is the phone's date (S2), the new Master's range start. */
fun fromDefinition(def: ScheduleDefinition?, today: LocalDate): EditorState {
    if (def == null) return EditorState("", "", defaultRecurrence(today), emptyList())
    return EditorState(
        def.name, def.description ?: "", def.recurrence.toJson(), def.items.map(::itemFrom),
        hadDescription = def.description != null,
    )
}

private fun itemTo(it: EditorItem, chained: Boolean): JsonObject = buildJsonObject {
    put("workflow", buildJsonObject {
        put("oid", it.workflowOid)
        put("name", it.workflowName)
        if (it.version != null) put("version", it.version)
    })
    // Loaded order is kept; toggling an ending appends or removes just that one.
    if (chained) put("triggerOn", JsonArray(it.triggerOn.map(::JsonPrimitive)))
    // A blank fixed value the user made is left out (the parameter then behaves as at a manual Start);
    // one that was loaded blank is kept, so an unchanged Save sends the stored body.
    val params = it.params.filter { (k, s) -> !isEmptyFixed(s) || k in it.keepBlank }
    if (params.isNotEmpty()) put("params", JsonObject(params.mapValues { (_, s) -> s.toJson() }))
    if (it.chain.isNotEmpty()) put("chain", JsonArray(it.chain.map { c -> itemTo(c, true) }))
}

/** The wire definition the editor saves (what `parseScheduleDefinition` reads). */
fun toDefinition(state: EditorState): JsonObject = buildJsonObject {
    put("name", state.name)
    if (state.description != "" || state.hadDescription) put("description", state.description)
    put("recurrence", state.recurrence)
    put("items", JsonArray(state.items.map { itemTo(it, false) }))
}

fun countItems(items: List<EditorItem>): Int = items.sumOf { 1 + countItems(it.chain) }

// ------------------------------------------------------------------------ tree edits (by key)

fun mapItem(items: List<EditorItem>, key: String, fn: (EditorItem) -> EditorItem): List<EditorItem> =
    items.map { if (it.key == key) fn(it) else it.copy(chain = mapItem(it.chain, key, fn)) }

fun removeItem(items: List<EditorItem>, key: String): List<EditorItem> =
    items.filter { it.key != key }.map { it.copy(chain = removeItem(it.chain, key)) }

private fun moveWithin(list: List<EditorItem>, from: Int, to: Int): List<EditorItem> {
    if (from < 0 || to < 0 || from >= list.size || to >= list.size || from == to) return list
    val next = list.toMutableList()
    val moved = next.removeAt(from)
    next.add(to, moved)
    return next
}

/** Move an item up (-1) or down (+1) among its siblings. */
fun moveItem(items: List<EditorItem>, key: String, delta: Int): List<EditorItem> {
    val at = items.indexOfFirst { it.key == key }
    if (at >= 0) return moveWithin(items, at, at + delta)
    return items.map { it.copy(chain = moveItem(it.chain, key, delta)) }
}

// ------------------------------------------------------------------------------ workflows

/** States Enable refuses a pinned version in (S1). */
val UNUSABLE_STATES = setOf("Superseded", "Obsolete")

/**
 * The row whose parameters an item shows: with a pinned [version], the last-stored row of that version in
 * [versions] (the lineage's stored versions, once loaded); otherwise, or while they are not loaded, the
 * lineage's row in [options] (the one Enable would resolve).
 */
fun representative(
    options: List<CatalogWorkflow>,
    oid: String,
    version: String?,
    versions: Map<String, List<CatalogWorkflow>> = emptyMap(),
): CatalogWorkflow? {
    if (version != null) pinnedRow(versions[oid], version)?.let { return it }
    return options.firstOrNull { it.oid == oid }
}

/** The last-stored row of [version] among a lineage's stored [rows] (stored order), or null. */
fun pinnedRow(rows: List<CatalogWorkflow>?, version: String): CatalogWorkflow? =
    rows?.lastOrNull { it.version == version.trim() }

/**
 * The Version menu: Resolve at Enable, then each stored version newest first, with its state. A version Enable
 * would refuse (Superseded, Obsolete, or one needing version 2) is listed but cannot be chosen. A pinned version
 * no longer stored stays listed as not found. Before [rows] load, the lineage's [rep] stands in for them.
 */
fun versionChoices(rows: List<CatalogWorkflow>?, rep: CatalogWorkflow?, pinned: String?): List<Choice> = buildList {
    add(Choice("", ScheduleCopy.RESOLVE_AT_ENABLE))
    val stored = (rows ?: listOfNotNull(rep))
        .groupBy { it.version }.mapValues { it.value.last() }.values
        .sortedWith { a, b -> compareVersions(b.version, a.version) }
    for (r in stored) {
        add(Choice(r.version, ScheduleCopy.versionOption(r.version, r.state), enabled = r.state !in UNUSABLE_STATES && !r.needsV2))
    }
    if (pinned != null && stored.none { it.version == pinned }) {
        add(Choice(pinned, if (rows == null) pinned else ScheduleCopy.versionNotFound(pinned)))
    }
}

/** Literal defaults, as the Start form prefills them. Empty ones are left out. */
fun literalDefaults(wf: CatalogWorkflow?): Map<String, ValueSource> {
    val out = LinkedHashMap<String, ValueSource>()
    for (p in wf?.startingParams.orEmpty()) if (!p.isProperty && p.default != "") out[p.id] = ValueSource.Fixed(p.default)
    return out
}

/** The item with another workflow: values whose parameter id still exists stay; the rest go, with a note. */
fun changeWorkflow(it: EditorItem, wf: CatalogWorkflow, options: List<CatalogWorkflow>): EditorItem {
    val rep = representative(options, wf.oid, null) ?: wf
    val ids = rep.startingParams.map { p -> p.id }.toSet()
    val kept = LinkedHashMap<String, ValueSource>()
    val dropped = ArrayList<String>()
    for ((id, src) in it.params) {
        if (id in ids) kept[id] = src else if (!isEmptyFixed(src)) dropped += id
    }
    val params = LinkedHashMap(literalDefaults(rep)).apply { putAll(kept) }
    val name = rep.name
    val note = if (it.workflowName == "" || dropped.isEmpty()) null
    else "Kept ${kept.size} value${if (kept.size == 1) "" else "s"} that $name also has. Dropped ${dropped.joinToString(", ")}: $name has no such parameter."
    return it.copy(workflowOid = rep.oid, workflowName = name, version = null, params = params, note = note)
}

/**
 * Warnings :scheduling would only raise at Enable; Save never waits on them. A pinned version is checked against
 * the lineage's stored [versions] once they are loaded.
 */
fun warningsFor(
    items: List<EditorItem>,
    options: List<CatalogWorkflow>,
    versions: Map<String, List<CatalogWorkflow>> = emptyMap(),
): List<EditorWarning> {
    val out = ArrayList<EditorWarning>()
    fun visit(list: List<EditorItem>, parent: EditorItem?) {
        for (it in list) {
            if (it.workflowName != "") {
                val wf = representative(options, it.workflowOid, it.version, versions)
                val rows = versions[it.workflowOid]
                val pinned = it.version?.let { v -> pinnedRow(rows, v) }
                if (wf != null && it.version != null && !rows.isNullOrEmpty() && pinned == null) {
                    out += EditorWarning(it.key, ScheduleCopy.pinnedNotFound(it.version, it.workflowName))
                } else if (pinned != null && pinned.state in UNUSABLE_STATES) {
                    out += EditorWarning(it.key, ScheduleCopy.pinnedUnusable(pinned.version, it.workflowName, pinned.state))
                }
                if (wf == null) {
                    out += EditorWarning(it.key, "Workflow \"${it.workflowName}\" was not found in the library. Enable will refuse it until it is added again.")
                } else {
                    val ids = wf.startingParams.map { p -> p.id }.toSet()
                    for (id in it.params.keys) if (id !in ids) out += EditorWarning(it.key, "${it.workflowName} has no parameter $id.")
                }
                val parentWf = parent?.let { p -> representative(options, p.workflowOid, p.version, versions) }
                if (parent != null && parentWf != null) {
                    for ((id, src) in it.params) {
                        if (src !is ValueSource.Trigger || src.name == "") continue
                        val have = if (src.output) parentWf.outputs else parentWf.startingParams.map { p -> p.id }
                        if (src.name !in have) {
                            val what = if (src.output) "output" else "starting value"
                            out += EditorWarning(it.key, "$id reads ${src.name} from ${parent.workflowName}, which has no such $what.")
                        }
                    }
                }
            }
            visit(it.chain, it)
        }
    }
    visit(items, null)
    return out
}

// ------------------------------------------------------------------------------- problems

/** Path prefix of the item at [indexes] (start index first). */
fun itemPath(indexes: List<Int>): String =
    indexes.mapIndexed { d, n -> if (d == 0) "items[$n]" else "chain[$n]" }.joinToString(".")

// ------------------------------------------------------------------------- saved state (Solo, R16)

private fun JsonObject.textOf(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** A saved draft's value source, read leniently: a draft may hold what the parser refuses (a trigger with no name yet). */
private fun draftSource(json: JsonElement): ValueSource? {
    val o = json as? JsonObject ?: return null
    val fallback = o.textOf("fallback")
    o.textOf("value")?.let { return ValueSource.Fixed(it) }
    o.textOf("template")?.let { return ValueSource.Template(it, fallback) }
    val from = o.textOf("from") ?: return null
    if (from == "trigger.input" || from == "trigger.output") return ValueSource.Trigger(from == "trigger.output", o.textOf("name").orEmpty(), fallback)
    return OccurrenceKind.ofWire(from)?.let { ValueSource.Occurrence(it, fallback) }
}

private fun draftItem(json: JsonElement): EditorItem? {
    val o = json as? JsonObject ?: return null
    val wf = o["workflow"] as? JsonObject
    val params = LinkedHashMap<String, ValueSource>()
    (o["params"] as? JsonObject)?.forEach { (id, src) -> draftSource(src)?.let { params[id] = it } }
    return newItem().copy(
        workflowOid = wf?.textOf("oid").orEmpty(),
        workflowName = wf?.textOf("name").orEmpty(),
        version = wf?.textOf("version"),
        triggerOn = (o["triggerOn"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.filter { it in ENDINGS }.orEmpty(),
        params = params,
        // A blank fixed value in a saved draft was one toDefinition kept: it stays kept.
        keepBlank = params.filterValues(::isEmptyFixed).keys,
        chain = (o["chain"] as? JsonArray)?.mapNotNull(::draftItem).orEmpty(),
    )
}

/**
 * The editor state back from a saved [toDefinition] draft (process death). Item keys are new and notes are gone;
 * everything [toDefinition] writes reads back, so `toDefinition(stateFromDraft(d)) == d`.
 */
fun stateFromDraft(draft: JsonObject, today: LocalDate): EditorState = EditorState(
    name = draft.textOf("name").orEmpty(),
    description = draft.textOf("description").orEmpty(),
    recurrence = draft["recurrence"] as? JsonObject ?: defaultRecurrence(today),
    items = (draft["items"] as? JsonArray)?.mapNotNull(::draftItem).orEmpty(),
    hadDescription = "description" in draft,
)
