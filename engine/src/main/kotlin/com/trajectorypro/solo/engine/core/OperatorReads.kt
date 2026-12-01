package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.spec.canonicalStepType
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StoreTx
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The implementations behind MissionEngine's operator reads (Plan 5 Task 1). Each runs inside one
// EngineStore.read; the list reads walk the raw spec JSON (no full spec decode per live run on every change).

/** Row states an [ActiveStep] covers: READY, EXECUTING, every WAITING_* and PAUSED. */
private val ACTIVE_STATES = setOf(
    StepState.READY, StepState.EXECUTING, StepState.WAITING_USER, StepState.WAITING_ACTION, StepState.WAITING_GATE,
    StepState.WAITING_PROPERTIES, StepState.WAITING_SCRIPT, StepState.PAUSED,
)

private val USER_STATES = setOf(StepState.WAITING_USER, StepState.PAUSED)
private val USER_TYPES = setOf(StepType.USER_INTERACTION, StepType.YES_NO)

private fun JsonPrimitive.stringOrNull(): String? = takeIf { it.isString }?.content

/** oid -> display name (`local_id`, else the oid) of every step of the raw spec tree (root and `children`, any depth). */
private fun rawStepNames(spec: JsonObject, into: HashMap<String, String> = HashMap()): Map<String, String> {
    for (s in spec["steps"] as? JsonArray ?: JsonArray(emptyList())) {
        val o = s as? JsonObject ?: continue
        val oid = (o["oid"] as? JsonPrimitive)?.stringOrNull() ?: continue
        into[oid] = (o["local_id"] as? JsonPrimitive)?.stringOrNull()?.ifEmpty { null } ?: oid
    }
    for (c in spec["children"] as? JsonArray ?: JsonArray(emptyList())) (c as? JsonObject)?.let { rawStepNames(it, into) }
    return into
}

/** The raw ROOT spec has a workflow try row of [mode] (`OPERATOR_STOP` / `OPERATOR_ABORT`), as [operatorRowFor] reads it. */
private fun hasOperatorRow(spec: JsonObject, mode: String): Boolean =
    (spec["try_specifications"] as? JsonArray)?.any { ((it as? JsonObject)?.get("mode") as? JsonPrimitive)?.stringOrNull() == mode } == true

/** [rows]' active ones as [ActiveStep]s, oldest `started_at` first (then creation, then seq); unknown step types are left out. */
internal fun activeStepsOf(inst: InstanceRow, rows: List<StepRow>): List<ActiveStep> {
    val active = rows.filter { it.state in ACTIVE_STATES }
    if (active.isEmpty()) return emptyList()
    val names = rawStepNames(inst.specJson)
    return active.sortedWith(compareBy({ it.startedAt ?: it.createdAt }, { it.seq })).mapNotNull { r ->
        val type = canonicalStepType(r.stepType) ?: return@mapNotNull null
        ActiveStep(r.id, r.stepOid, names[r.stepOid] ?: r.stepOid, type, r.state, r.contextPath, r.startedAt, r.wakeAt)
    }
}

internal fun readActiveSteps(tx: StoreTx, instanceId: String): List<ActiveStep> {
    val inst = tx.instance(instanceId) ?: return emptyList()
    return activeStepsOf(inst, tx.steps(instanceId))
}

/**
 * The resources [instanceId]'s steps are queued for: every `blockedOnResources` record (`blockedOn.resource_name`)
 * at any workflow level of the run's engine state, distinct, in first-seen order. Empty when nothing waits or the
 * instance is gone. The run screen shows them instead of `Working…` (phone pass).
 */
internal fun readResourceWaits(tx: StoreTx, instanceId: String): List<String> {
    val inst = tx.instance(instanceId) ?: return emptyList()
    val names = LinkedHashSet<String>()
    fun walk(e: JsonElement?) {
        when (e) {
            is JsonObject -> for ((k, v) in e) {
                if (k == "blockedOnResources" && v is JsonObject) {
                    for (rec in v.values) {
                        val on = ((rec as? JsonObject)?.get("blockedOn") as? JsonObject)?.get("resource_name") as? JsonPrimitive
                        on?.stringOrNull()?.takeIf { it.isNotBlank() }?.let(names::add)
                    }
                } else {
                    walk(v)
                }
            }
            is JsonArray -> e.forEach(::walk)
            else -> Unit
        }
    }
    walk(inst.engineState)
    return names.toList()
}

/** Every non-terminal run, oldest `queued_at` first (never-queued runs last), then creation and runtime number. */
internal fun readLiveRuns(tx: StoreTx): List<LiveRun> =
    tx.instancesByStatus(InstanceStatus.LIVE)
        .sortedWith(compareBy<InstanceRow>({ it.queuedAt == null }, { it.queuedAt }, { it.createdAt }, { it.runtimeNumber }, { it.id }))
        .map { i ->
            LiveRun(
                instanceId = i.id, runtimeLabel = i.runtimeLabel, masterOid = i.masterOid, masterName = i.masterName,
                masterVersion = i.masterVersion, masterState = i.masterState, status = i.status, queuedAt = i.queuedAt,
                startedAt = i.startedAt, scheduleLabel = i.scheduleLabel,
                hasStopCleanup = hasOperatorRow(i.specJson, OPERATOR_MODE.getValue(STOP)),
                hasAbortCleanup = hasOperatorRow(i.specJson, OPERATOR_MODE.getValue(ABORT)),
                activeSteps = activeStepsOf(i, tx.steps(i.id)),
            )
        }

/**
 * inbox.ts `continueLabelOf`: the value of the step's first `Button` UI parameter when it is a non-blank string;
 * else the label of a legacy form's `button` block whose `outputValue` is `continue`; else null.
 */
internal fun continueLabelOf(def: MasterWorkflowStep): String? {
    val params = def.raw["ui_parameter_specifications"] as? JsonArray
    val button = params?.firstOrNull { ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.stringOrNull() == "Button" } as? JsonObject
    ((button?.get("value") as? JsonPrimitive)?.stringOrNull())?.let { if (JsValues.trim(it).isNotEmpty()) return it }
    for (section in def.formDocument?.get("sections") as? JsonArray ?: return null) {
        for (row in (section as? JsonObject)?.get("rows") as? JsonArray ?: continue) {
            for (b in (row as? JsonObject)?.get("blocks") as? JsonArray ?: continue) {
                val o = b as? JsonObject ?: continue
                fun str(k: String) = (o[k] as? JsonPrimitive)?.stringOrNull()
                val label = str("label")
                if (str("type") == "button" && str("outputValue") == "continue" && label != null && JsValues.trim(label).isNotEmpty()) return label
            }
        }
    }
    return null
}

/** inbox.ts `workflowPathOf`: child-workflow names from the root down to [nodeOid] (a blank name shows as `Sub-workflow`); [] at the root or when not found. */
internal fun workflowPathOf(root: MasterWorkflowSpecification, nodeOid: String): List<String> {
    fun visit(s: MasterWorkflowSpecification, trail: List<String>): List<String>? {
        if (s.oid == nodeOid) return trail
        for (c in s.childSpecs()) visit(c, trail + (if (JsValues.trim(c.localId).isNotEmpty()) c.localId else "Sub-workflow"))?.let { return it }
        return null
    }
    return visit(root, emptyList()) ?: emptyList()
}

/** [MissionEngine.stepView]: non-null only for a USER_INTERACTION / YES_NO row in WAITING_USER or PAUSED whose definition is found. */
internal fun readStepView(tx: StoreTx, instanceId: String, stepRowId: String): StepView? {
    val inst = tx.instance(instanceId) ?: return null
    val target = tx.steps(instanceId).firstOrNull { it.id == stepRowId } ?: return null
    if (target.state !in USER_STATES) return null
    val type = canonicalStepType(target.stepType)?.takeIf { it in USER_TYPES } ?: return null
    val spec = try { SpecJson.parseElement(inst.specJson) } catch (e: Exception) { return null }
    val def = findSpecByOid(spec, target.nodeOid)?.steps?.firstOrNull { it.oid == target.stepOid }
        ?: findStepInSpec(spec, target.stepOid)?.second ?: return null
    val fixed = def.buttonBar?.format == "fixed"
    val backFrom = (inst.engineState["backFrom"] as? JsonObject)?.get(target.stepOid) as? JsonPrimitive
    return StepView(
        instanceId = instanceId, stepRowId = target.id, stepOid = target.stepOid,
        stepName = def.localId.ifEmpty { target.stepOid }, stepType = type, startedAt = target.startedAt,
        paused = target.state == StepState.PAUSED,
        formDocument = deliveredFormOf(inst, target, spec),
        yesLabel = def.yesNoConfig?.yesLabel, noLabel = def.yesNoConfig?.noLabel,
        continueLabel = continueLabelOf(def),
        buttonBar = def.raw["button_bar"]?.takeIf { it !is JsonNull },
        allowStop = fixed && def.allowStop == true,
        backAvailable = fixed && def.allowBack == true && backFrom?.isString == true,
        prefill = (inst.engineState["backPrefill"] as? JsonObject)?.get(target.stepOid) as? JsonObject,
        workflowPath = workflowPathOf(spec, target.nodeOid),
    )
}

/** [MissionEngine.historyRecord]: the row by its own id plus its step runs, signatures and control events, each in time order. */
internal fun readHistoryRecord(tx: StoreTx, historyId: String): HistoryRecord? {
    val row = tx.historyById(historyId) ?: return null
    return HistoryRecord(
        row = row,
        stepRuns = tx.stepRuns(row.instanceId).sortedWith(compareBy({ it.startedAt ?: it.finishedAt }, { it.finishedAt }, { it.runNumber }, { it.id })),
        signatures = tx.signatures(row.instanceId).sortedWith(compareBy({ it.signedAt }, { it.id })),
        controlEvents = tx.controlEvents(row.instanceId).sortedWith(compareBy({ it.atMs }, { it.id })),
    )
}
