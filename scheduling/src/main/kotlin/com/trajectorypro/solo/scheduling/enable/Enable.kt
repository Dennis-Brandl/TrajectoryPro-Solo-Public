// Port of mission-control-db/src/scheduling/enable.ts (Copyright 2026 Dennis L. Brandl, Apache
// License 2.0), function by function.
//
// Enable: freeze a Master Schedule into a Runtime Schedule (spec 2026-11-08 section 5.4). Every
// workflow is resolved and its spec copied, every value is checked, and all problems come back
// together or the Runtime is created, inside the caller's ScheduleStore.transaction (S4).
//
// Not ported (removed from Solo): Run Once (`previewRunOnce`, `runMasterScheduleOnce`, `startRunOnce`,
// `run_once`, `RUN_ONCE_TIME_PASSED`) and the `manual` pattern's `MANUAL_ONLY` (S10); the row locks and
// the "removed while enabling" / "moved under the lock" re-reads (single writer, T5-5); the work center,
// `external_key`, `definition_hash`, `enabled_by_client`. Workflows resolve through [ScheduleCatalog] by
// lineage oid (S1). See scheduling/SCHEDULING_CONFORMANCE.md.

package com.trajectorypro.solo.scheduling.enable

import com.trajectorypro.solo.scheduling.controls.cancelRuntimeSchedule
import com.trajectorypro.solo.scheduling.definition.DefinitionProblem
import com.trajectorypro.solo.scheduling.definition.ScheduleItemInput
import com.trajectorypro.solo.scheduling.definition.ValueSource
import com.trajectorypro.solo.scheduling.definition.WorkflowRef
import com.trajectorypro.solo.scheduling.definition.toJson
import com.trajectorypro.solo.scheduling.masters.MasterScheduleView
import com.trajectorypro.solo.scheduling.masters.actorKind
import com.trajectorypro.solo.scheduling.masters.eventActorName
import com.trajectorypro.solo.scheduling.masters.getMasterSchedule
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.ports.ScheduleCatalog
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.recurrence.Slot
import com.trajectorypro.solo.scheduling.recurrence.describeInstant
import com.trajectorypro.solo.scheduling.recurrence.localToInstant
import com.trajectorypro.solo.scheduling.recurrence.nextOccurrence
import com.trajectorypro.solo.scheduling.recurrence.toJson
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import java.math.BigInteger
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A Runtime Schedule that is on (active or paused): the copy an Enable with `replace` cancels. */
data class LiveCopy(val id: String, val label: String)

/**
 * What Enable would do now: up to [PREVIEW_FIRE_TIMES] first starts in [zone], the warnings and every problem, and
 * the [live] copy that is on now (reference `f4066543`: Enable can replace it, so the dialog asks first).
 */
data class EnablePreview(
    val firstStarts: List<Instant>,
    val zone: ZoneId,
    val warnings: List<String>,
    val problems: List<DefinitionProblem>,
    val live: LiveCopy? = null,
    /** The Master's version Enable would turn on ("Enabling cancels RS-1 and turns on version N"). */
    val revision: Int = 0,
)

/**
 * Longest fixed starting value (design call P13; the reference's MAX_STARTING_PARAM_VALUE_LENGTH).
 * The same cap as `:app`'s `MAX_PARAM_LENGTH` in StartViewModel.kt, duplicated because `:scheduling`
 * cannot import `:app` (T5-4).
 */
const val MAX_PARAM_LENGTH = 10_000

/** First starts the Enable dialog shows (T5-6; the reference shows 5). */
const val PREVIEW_FIRE_TIMES = 3

private val TRIGGER_REF = Regex("""^trigger\.(input|output)\.(.+)$""")
private val PLACEHOLDER = Regex("""\{([^{}]*)\}""")

/** In-force first, then the fallback tiers (S1). */
private const val EFFECTIVE = "Effective"
private val FALLBACK_TIERS = listOf("Approved", "InReview", "InTest", "Draft")
private val UNUSABLE = setOf("Superseded", "Obsolete")

private class FrozenNode(
    val path: String,
    val input: ScheduleItemInput,
    val wf: CatalogWorkflow?,
    val params: Map<String, ValueSource>,
) {
    var children: List<FrozenNode> = emptyList()
}

private class Plan(
    val problems: List<DefinitionProblem>,
    val warnings: List<String>,
    val nodes: List<FrozenNode>,
    val zone: ZoneId,
    /** The recurrence the Runtime runs: a `once` frozen to its instant (S2), anything else as it is. */
    val recurrence: Recurrence,
    val firstFire: Slot?,
)

private data class TriggerRef(val output: Boolean, val name: String)

/** Parameter names this value source takes from the triggering run. */
private fun triggerRefs(src: ValueSource): List<TriggerRef> = when (src) {
    is ValueSource.Trigger -> listOf(TriggerRef(src.output, src.name))
    is ValueSource.Template -> PLACEHOLDER.findAll(src.template).mapNotNull { m ->
        TRIGGER_REF.matchEntire(m.groupValues[1])?.let { TriggerRef(it.groupValues[1] == "output", it.groupValues[2]) }
    }.toList()
    else -> emptyList()
}

private data class PickKey(val oid: String, val version: String?)

private fun pickKey(it: ScheduleItemInput) = PickKey(it.workflow.oid, it.workflow.version)

private sealed interface Pick {
    data class Found(val wf: CatalogWorkflow) : Pick
    data class Refused(val code: String, val message: String) : Pick
}

private val DIGITS = Regex("[0-9]+")

/**
 * Dotted-segment version compare, as the library's `compareVersions` (`environment-precedence.ts`):
 * all-digit segments compare numerically, others as strings; a missing segment ties with a numeric 0.
 */
internal fun compareVersions(a: String, b: String): Int {
    val aSegs = a.split('.')
    val bSegs = b.split('.')
    for (i in 0 until maxOf(aSegs.size, bSegs.size)) {
        val ax = aSegs.getOrElse(i) { "" }
        val bx = bSegs.getOrElse(i) { "" }
        if (ax == bx) continue
        val an = if (DIGITS.matches(ax)) BigInteger(ax) else null
        val bn = if (DIGITS.matches(bx)) BigInteger(bx) else null
        if (an != null && bn != null) {
            val c = an.compareTo(bn)
            if (c != 0) return c
            continue
        }
        if (ax.isEmpty() && bn == BigInteger.ZERO) continue
        if (bx.isEmpty() && an == BigInteger.ZERO) continue
        val s = ax.compareTo(bx)
        if (s != 0) return if (s < 0) -1 else 1
    }
    return 0
}

/** The highest version; among equal versions the one stored last (the reference's newest `updated_at`). */
private fun newest(rows: List<CatalogWorkflow>): CatalogWorkflow? =
    rows.withIndex().maxWithOrNull { x, y -> compareVersions(x.value.version, y.value.version).takeIf { it != 0 } ?: x.index.compareTo(y.index) }?.value

/**
 * The S1 order over one lineage's stored versions (in the order they were stored): the newest
 * `Effective`, else the newest of `Approved`, `InReview`, `InTest`, `Draft` in that state order;
 * null when only `Superseded` / `Obsolete` are left. Needs-v2 is not looked at. The app's catalog
 * picks the editor's one workflow per lineage with it.
 */
fun s1Pick(rows: List<CatalogWorkflow>): CatalogWorkflow? =
    newest(rows.filter { it.state == EFFECTIVE })
        ?: FALLBACK_TIERS.firstNotNullOfOrNull { tier -> newest(rows.filter { it.state == tier }) }

/**
 * resolve.ts `resolveMasterWorkflow` (S1): the newest `Effective` version, else the newest of
 * `Approved`, `InReview`, `InTest`, `Draft` in that state order. With a pinned `version` only that
 * version's rows count, and Superseded / Obsolete are refused by name. A Needs-v2 pick is refused.
 */
private fun resolveWorkflow(catalog: ScheduleCatalog, ref: WorkflowRef): Pick {
    val text = ref.name.trim()
    var rows = catalog.versions(ref.oid)
    if (rows.isEmpty()) return Pick.Refused("WORKFLOW_NOT_FOUND", "Master Workflow \"$text\" not found in the library")
    if (ref.version != null) {
        val pinned = ref.version.trim()
        rows = rows.filter { it.version == pinned }
        if (rows.isEmpty()) return Pick.Refused("WORKFLOW_NOT_FOUND", "Master Workflow \"$text\" has no version $pinned in the library")
        if (rows.all { it.state in UNUSABLE }) {
            return Pick.Refused("WORKFLOW_UNUSABLE", "Master Workflow \"$text\" version $pinned is ${rows[0].state} and cannot be scheduled")
        }
    }
    val pick = s1Pick(rows)
        ?: return if (ref.version != null) {
            Pick.Refused("WORKFLOW_NOT_FOUND", "Master Workflow \"$text\" version ${ref.version.trim()} cannot be used yet (it is not in force)")
        } else {
            Pick.Refused("WORKFLOW_NOT_FOUND", "Master Workflow \"$text\" has no usable version (only Superseded or Obsolete versions)")
        }
    if (pick.needsV2) return Pick.Refused("WORKFLOW_NEEDS_V2", "\"${pick.name}\" needs Mission Solo version 2.")
    return Pick.Found(pick)
}

/**
 * The version Enable would pick now for the lineage [oid] with no pinned version (S1 order), or null
 * when there is none it could use. The Runtime detail's "newer version" reads it.
 */
internal fun currentPick(catalog: ScheduleCatalog, oid: String, name: String): CatalogWorkflow? =
    (resolveWorkflow(catalog, WorkflowRef(oid, name, null)) as? Pick.Found)?.wf

private fun plan(master: MasterScheduleView, catalog: ScheduleCatalog, zone: ZoneId, now: Long): Plan {
    val problems = ArrayList<DefinitionProblem>()
    val add = { path: String, code: String, message: String -> problems += DefinitionProblem(path, code, message) }

    // 1. Resolve each item (pinned or current), remembering the problems.
    val picks = HashMap<PickKey, Pick>()
    fun visit(list: List<ScheduleItemInput>, base: String) {
        for ((i, it) in list.withIndex()) {
            val path = "$base[$i]"
            val p = picks.getOrPut(pickKey(it)) { resolveWorkflow(catalog, it.workflow) }
            if (p is Pick.Refused) add("$path.workflow", p.code, p.message)
            if (it.chain.isNotEmpty()) visit(it.chain, "$path.chain")
        }
    }
    visit(master.definition.items, "items")

    // 2. Build the frozen tree and validate it.
    val warnings = ArrayList<String>()
    fun build(list: List<ScheduleItemInput>, base: String, parent: FrozenNode?): List<FrozenNode> =
        list.mapIndexed { i, it ->
            val path = "$base[$i]"
            val wf = (picks.getValue(pickKey(it)) as? Pick.Found)?.wf
            // A version that is not Effective is used without a warning (user ruling 2026-11-23).
            val params = if (wf != null) {
                freezeParams(wf, it.params, path, parent, add)
            } else {
                it.params
            }
            FrozenNode(path, it, wf, params).also { n -> n.children = build(it.chain, "$path.chain", n) }
        }
    val nodes = build(master.definition.items, "items", null)

    // 3. The first fire, in the phone's zone (S2); a `once` is frozen to its instant.
    val recurrence = when (val r = master.definition.recurrence) {
        is Recurrence.Once -> Recurrence.OnceAt(localToInstant(r.at, zone))
        else -> r
    }
    val nowAt = Instant.ofEpochMilli(now)
    val firstFire = nextOccurrence(recurrence, zone, nowAt)
    if (firstFire == null) {
        add("", "NO_FUTURE_START", "This schedule has no future start: its times have passed in ${zone.id}, where it is now ${describeInstant(nowAt, zone)}")
    }
    return Plan(problems, warnings, nodes, zone, recurrence, firstFire)
}

/** Fills left-out literal defaults, then checks the ids and references to the triggering run. */
private fun freezeParams(
    wf: CatalogWorkflow, given: Map<String, ValueSource>, path: String, parent: FrozenNode?,
    add: (String, String, String) -> Unit,
): Map<String, ValueSource> {
    val byId = wf.startingParams.associateBy { it.id }
    val frozen = LinkedHashMap<String, ValueSource>()
    for (s in wf.startingParams) {
        if (!s.isProperty && s.default != "" && s.id !in given) frozen[s.id] = ValueSource.Fixed(s.default)
    }
    frozen.putAll(given)

    for ((id, src) in given) {
        val at = "$path.params.$id"
        if (id !in byId) {
            add(at, "PARAM_UNKNOWN", "This workflow has no starting parameter \"$id\"")
            continue
        }
        // The reference's validateStartingParams on a fixed value: Solo's one rule is the length cap (T5-4).
        if (src is ValueSource.Fixed && src.value.length > MAX_PARAM_LENGTH) {
            add(at, "PARAM_INVALID", "parameter $id exceeds length cap")
        }
        val parentWf = parent?.wf ?: continue
        for (ref in triggerRefs(src)) {
            if (ref.output) {
                if (ref.name !in parentWf.outputs) {
                    add(at, "TRIGGER_OUTPUT_UNKNOWN", "\"${parentWf.name}\" has no output named \"${ref.name}\"")
                }
            } else if (ref.name !in parent.params) {
                val declared = parentWf.startingParams.firstOrNull { it.id == ref.name }
                when {
                    declared == null ->
                        add(at, "UNKNOWN_PARENT_PARAMETER", "\"${parentWf.name}\" has no starting parameter named \"${ref.name}\"")
                    declared.isProperty ->
                        add(at, "TRIGGER_INPUT_PROPERTY",
                            "\"${ref.name}\" is read from a property when \"${parentWf.name}\" starts, so it is not a recorded starting value; pass it as an output instead")
                    else ->
                        add(at, "TRIGGER_INPUT_NO_VALUE", "\"${parentWf.name}\" is given no starting value for \"${ref.name}\"")
                }
            }
        }
    }
    return frozen
}

private fun ScheduleTx.loadMaster(masterId: String): MasterScheduleView =
    getMasterSchedule(masterId) ?: throw ScheduleError("MASTER_SCHEDULE_NOT_FOUND", "MASTER_SCHEDULE_NOT_FOUND")

/** Problems, warnings and the first starts Enable would have now, in [zone]; writes nothing. */
fun ScheduleTx.previewEnable(masterId: String, catalog: ScheduleCatalog, zone: ZoneId, now: Long): EnablePreview {
    val master = loadMaster(masterId)
    val p = plan(master, catalog, zone, now)
    val firstStarts = ArrayList<Instant>()
    var after = Instant.ofEpochMilli(now)
    while (firstStarts.size < PREVIEW_FIRE_TIMES) {
        val slot = nextOccurrence(p.recurrence, zone, after) ?: break
        firstStarts += slot.at
        after = slot.at
    }
    return EnablePreview(firstStarts, zone, p.warnings, p.problems, liveRuntimeOfMaster(masterId)?.let { LiveCopy(it.id, it.label) }, master.revision)
}

private fun itemRows(runtimeId: String, nodes: List<FrozenNode>, parent: String?, out: MutableList<RuntimeItemRow>) {
    for ((position, n) in nodes.withIndex()) {
        val wf = n.wf!!
        val id = UUID.randomUUID().toString()
        out += RuntimeItemRow(
            id = id, runtimeId = runtimeId, parentItemId = parent, position = position,
            triggerOn = n.input.triggerOn, params = JsonObject(n.params.mapValues { (_, v) -> v.toJson() }),
            libraryMasterId = wf.libraryMasterId, specJson = wf.spec,
            masterName = wf.name, masterOid = wf.oid, masterVersion = wf.version, masterState = wf.state,
            disabled = false, disabledAt = null,
        )
        itemRows(runtimeId, n.children, id, out)
    }
}

/** Writes the frozen Runtime (`RS-n`, S7) and its items. */
private fun ScheduleTx.freezeRuntime(master: MasterScheduleView, p: Plan, now: Long): RuntimeScheduleRow {
    val runtimeNumber = maxRuntimeNumber() + 1
    val row = RuntimeScheduleRow(
        id = UUID.randomUUID().toString(), masterScheduleId = master.id, runtimeNumber = runtimeNumber,
        label = "RS-$runtimeNumber", name = master.definition.name, recurrence = p.recurrence.toJson(),
        timeZone = p.zone.id, masterRevision = master.revision, status = RuntimeScheduleStatus.ACTIVE,
        nextFireAt = p.firstFire!!.at.toEpochMilli(), missedFrom = null, missedTo = null,
        catchupMode = null, catchupCursor = null, catchupTo = null,
        enabledAt = now, pausedAt = null, endedAt = null, removedAt = null,
    )
    insertRuntime(row)
    val items = ArrayList<RuntimeItemRow>()
    itemRows(row.id, p.nodes, null, items)
    insertRuntimeItems(items)
    return row
}

/** enable.ts `replaceReason`: the cancel reason a replace records, "Replaced by version N" plus the change reason. */
fun replaceReason(revision: Int, reason: String?): String {
    val why = reason?.trim().orEmpty()
    return if (why.isNotEmpty()) "Replaced by version $revision: $why" else "Replaced by version $revision"
}

/**
 * Freezes the Master [masterId] into a new active Runtime Schedule, its workflows resolved through
 * [catalog] and its times read in [zone] (the phone's zone, S2). While the Master has a live Runtime it
 * is refused with `RUNTIME_ACTIVE`, unless [replace] (reference `f4066543`): then the live copy is
 * cancelled with [replaceReason] ([reason] is the change reason, if any) in the caller's transaction, so
 * a refusal (`ENABLE_INVALID` and every problem) rolls the cancel back and the old copy stays on. Runs the
 * old copy started keep going, as with Cancel.
 */
fun ScheduleTx.enableMasterSchedule(
    masterId: String, catalog: ScheduleCatalog, zone: ZoneId, actor: ScheduleActor, now: Long,
    replace: Boolean = false, reason: String? = null,
): RuntimeScheduleRow {
    val master = loadMaster(masterId)
    liveRuntimeOfMaster(masterId)?.let { live ->
        if (!replace) throw ScheduleError("RUNTIME_ACTIVE", "${live.label} is already on for this Master Schedule; cancel it first")
        cancelRuntimeSchedule(live.id, replaceReason(master.revision, reason), actor, now)
    }
    val p = plan(master, catalog, zone, now)
    if (p.problems.isNotEmpty()) throw ScheduleError("ENABLE_INVALID", "The schedule cannot be enabled", p.problems)

    val row = freezeRuntime(master, p, now)
    insertEvent(ScheduleEventRow(
        id = UUID.randomUUID().toString(), runtimeId = row.id, masterId = master.id, at = now, action = "enabled",
        actorKind = actorKind(actor), actorName = eventActorName(actor), reason = null,
        detail = buildJsonObject {
            put("label", row.label)
            put("name", master.definition.name)
            put("masterRevision", master.revision)
            put("warnings", JsonArray(p.warnings.map { JsonPrimitive(it) }))
        },
    ))
    return row
}
