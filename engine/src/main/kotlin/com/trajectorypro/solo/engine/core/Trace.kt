package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.store.StepRunRow
import com.trajectorypro.solo.engine.store.TraceRow
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** trace_entry.state vocabulary (C.2.3) — the reference StepState words, never row states. */
object TraceState {
    const val COMPLETED = "COMPLETED"
    const val EXECUTING = "EXECUTING"
    const val WAITING = "WAITING"
    const val ERRORED = "ERRORED"
    const val IDLE = "IDLE"
    const val PAUSED = "PAUSED"
    const val ABORTED = "ABORTED"
    const val OPENED = "OPENED"
    const val WARNING = "WARNING"
    const val OPERATOR = "OPERATOR"
    const val SIGNED = "SIGNED"
}

/** context.ts `TRACE_RUN_RESULT`: the trace states that end a step run. */
private val TRACE_RUN_RESULT = mapOf(
    TraceState.COMPLETED to "completed", TraceState.ERRORED to "failed", TraceState.ABORTED to "aborted",
)

/**
 * context.ts `recordTrace`: append one trace_entry. `order_index` is a per-OWNING-spec counter
 * (`engine_state.orderCounters[spec.oid]`, starting at 1; null-step rows count on the context
 * they are recorded through, always the root in practice). Every COMPLETED/ERRORED/ABORTED with
 * a step oid also writes that step's step_run row in this same transaction (C.2.4).
 */
internal fun WorkflowContext.recordTrace(stepOid: String?, state: String, afterAction: Int? = null, error: String? = null) {
    val key = counterKey
    val next = (this.state.orderCounters[key] ?: 0) + 1
    updateState { copy(orderCounters = orderCounters + (key to next)) }
    tx.appendTrace(TraceRow(
        instanceId = id, stepOid = stepOid, state = state, orderIndex = next,
        error = error, afterAction = afterAction, atMs = now(),
    ))
    val result = TRACE_RUN_RESULT[state]
    if (stepOid != null && result != null) recordStepRun(stepOid, result, error)
}

// ── step_run (port of core/step-run.ts) ──

/** step-run.ts `ACTIVE_ROW_STATES`: rows that are actually doing something (READY is not). */
internal val ACTIVE_ROW_STATES = setOf(
    StepState.EXECUTING, StepState.WAITING_ACTION, StepState.WAITING_USER, StepState.WAITING_GATE,
    StepState.WAITING_PROPERTIES, StepState.WAITING_SCRIPT, StepState.PAUSED,
)

/** step-handlers.ts `canonicalStepType` on the raw string (unknown strings pass through). */
internal fun canonicalWire(raw: String): String = if (raw == "SELECT_1") "SELECT 1" else raw

/** step-run.ts `stepRunKind`: who performed a step no person submitted. */
internal fun stepRunKind(stepType: String): String = when (canonicalWire(stepType)) {
    "SCRIPT", "MATH" -> "script"
    "ACTION PROXY" -> "action"
    "GATE" -> "gate"
    "USER_INTERACTION", "YES_NO" -> "user"
    else -> "system"
}

/** step-run.ts `declaredInputs`: only the step's declared input ids and binding parameter ids. */
private fun declaredInputs(stepDef: MasterWorkflowStep?, inputs: JsonObject): JsonObject {
    val ids = buildSet {
        stepDef?.inputParameterSpecifications?.forEach { add(it.id) }
        stepDef?.actionPropertyBindings?.forEach { add(it.parameterId) }
        stepDef?.gateConfig?.actionPropertyBindings?.forEach { add(it.parameterId) }
    }
    return JsonObject(inputs.filterKeys { it in ids })
}

/** step-run.ts `recordStepRun`: one step_run row for [stepOid] as it ends. */
internal fun WorkflowContext.recordStepRun(stepOid: String, result: String, error: String? = null) {
    val root = this.root
    val row = root.row(stepOid)
    val owner = findStepInSpec(root.spec, stepOid)
    val stepDef = owner?.second
    val stepType = canonicalWire(stepDef?.stepType ?: "UNKNOWN")

    var performedByKind = stepRunKind(stepType)
    var performedByLoginName: String? = null
    val actor = root.stepRunActor
    if (actor != null && actor.stepOid == stepOid) {
        performedByKind = "user"
        performedByLoginName = actor.loginName
        root.stepRunActor = null // credited once
    }

    val form = root.stepRunForm?.takeIf { it.stepOid == stepOid }
    if (form != null) root.stepRunForm = null
    val snapshot = root.state.stepSnapshots[stepOid] as? JsonObject
    val finishedAt = now()
    val ownerSpecOid = owner?.first?.oid ?: spec.oid
    tx.upsertStepRun(StepRunRow(
        id = UUID.randomUUID().toString(),
        instanceId = root.id,
        runtimeLabel = root.instanceRow().runtimeLabel,
        stepInstanceId = row?.id,
        stepOid = stepOid,
        stepName = stepDef?.localId ?: stepOid,
        stepType = stepType,
        runNumber = tx.stepRuns(root.id).count { it.stepOid == stepOid } + 1,
        startedAt = row?.startedAt ?: finishedAt,
        finishedAt = finishedAt,
        result = result,
        error = error,
        inputParameters = snapshot?.let { s -> declaredInputs(stepDef, s["inputParameters"] as? JsonObject ?: JsonObject(emptyMap())) },
        outputParameters = (snapshot?.get("outputParameters") as? JsonObject)?.let { JsonObject(LinkedHashMap(it)) },
        performedByLoginName = performedByLoginName,
        performedByKind = performedByKind,
        nodePath = nodePathForSpec(root, ownerSpecOid),
        formValues = form?.let { enteredValues(stepDef, it.values) },
    ))
}

/**
 * step-run.ts `nodePathForSpec`: the sub-workflow path from the root down to [specOid], outermost
 * first — one `{proxyStepOid, proxyRun, workflowName}` per WORKFLOW PROXY level (`[]` for the root).
 */
private fun nodePathForSpec(root: WorkflowContext, specOid: String): JsonArray {
    val path = ArrayList<JsonObject>()
    var current = specOid
    val seen = HashSet<String>()
    while (current != root.spec.oid && seen.add(current)) {
        val proxyOid = root.state.childActive.entries
            .firstOrNull { (it.value as? JsonPrimitive)?.content == current }?.key ?: break
        val owner = findStepInSpec(root.spec, proxyOid) ?: break
        val childSpec: MasterWorkflowSpecification = findSpecByOid(root.spec, current) ?: break
        path.add(0, JsonObject(linkedMapOf(
            "proxyStepOid" to JsonPrimitive(proxyOid),
            "proxyRun" to JsonPrimitive(activeProxyRun(root, proxyOid)),
            "workflowName" to JsonPrimitive(childSpec.localId),
        )))
        current = owner.first.oid
    }
    return JsonArray(path)
}

/** step-run.ts `activeProxyRun`: runs of the proxy that started before its current activation, plus one. */
private fun activeProxyRun(root: WorkflowContext, proxyOid: String): Int {
    val runs = root.tx.stepRuns(root.id).filter { it.stepOid == proxyOid }
    val startedAt = root.row(proxyOid)?.startedAt ?: return runs.size + 1
    return runs.count { (it.startedAt ?: Long.MAX_VALUE) < startedAt } + 1
}

/**
 * step-run.ts `recordFailedActiveRuns`: a run for every ACTIVE row (engine give-up paths record
 * `failed`; settleTerminal records `cancelled` for rows a settle leaves active). Rows are unchanged.
 */
internal fun WorkflowContext.recordFailedActiveRuns(error: String?, result: String = "failed") {
    for (r in root.rows()) if (r.state in ACTIVE_ROW_STATES) root.recordStepRun(r.stepOid, result, error)
}

/** JSON view of a resolved input map (undefined values are dropped, as JSON.stringify does). */
internal fun inputsJson(m: Map<String, String?>): JsonObject =
    JsonObject(m.filterValues { it != null }.mapValues { JsonPrimitive(it.value) })
