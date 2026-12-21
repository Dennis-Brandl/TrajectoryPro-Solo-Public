package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.store.HistoryRow
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Port of context.ts `settleTerminal` (C.1.3, E.6.1) and transition.ts `isWorkflowComplete` /
// `settleIfComplete` (C.1.5), plus mission-control-db's `workflowOutputs` (E.6.2).

/**
 * transition.ts `isWorkflowComplete` (C.1.5): at least one ROOT END row COMPLETED and no row of
 * the instance (any node) non-terminal.
 */
internal fun isWorkflowComplete(ctx: WorkflowContext, rootOid: String): Boolean {
    val rows = ctx.root.rows()
    if (rows.none { it.nodeOid == rootOid && it.stepType == "END" && it.state == StepState.COMPLETED }) return false
    return rows.all { StepState.isTerminal(it.state) }
}

/**
 * transition.ts `settleIfComplete`. Root case: settle `completed` when [isWorkflowComplete]; while an
 * Operator cleanup is active, a network that ran out of work ends the cleanup (never `completed`). Child
 * case: a finished child completes its WORKFLOW PROXY and recurses up ([settleChildIfComplete]).
 */
internal fun settleIfComplete(root: WorkflowContext, nodeOid: String) {
    if (nodeOid == root.spec.oid) {
        // Spec 2026-11-06 §5.1 step 5: a cleanup network that runs out of work without reaching a
        // RETURN ends the cleanup; the instance never settles 'completed' while one is active.
        if (isCleanupActive(root)) {
            if (root.root.rows().none { !StepState.isTerminal(it.state) }) endOperatorCleanup(root, CleanupEnd.Drained)
            return
        }
        if (isWorkflowComplete(root, root.spec.oid)) settleTerminal(root, InstanceStatus.COMPLETED, InstanceStatus.COMPLETED)
        return
    }
    // A finished child completes its WORKFLOW PROXY and recurses up (ChildWorkflows.kt).
    settleChildIfComplete(root, nodeOid)
}

/**
 * context.ts `settleTerminal` (E.6.1): the ONE terminal operation. Inside the caller's transaction:
 * guarded status flip (`WHERE status = from`; zero rows -> no-op, first terminal wins), cancelled
 * step runs for rows left active, and the one runtime_history row. All-or-nothing with the unit
 * of work that called it (a throw anywhere rolls back both the status and the history row).
 *
 * Operator-cleanup redirect (spec 2026-11-06 U3 / C2 catch-all): while a cleanup network runs, any
 * settle its steps reach on a path not hooked explicitly (errorReturnStep, settleFailedInstance, …)
 * ends the cleanup with the command's final status instead — never errored / aborted / completed —
 * including a settle from the skip's re-halt (HALT_STATUS while the phase is still 'cleanup'). A
 * settle from 'running' is always moved to the cleanup status (the instance is in it). The
 * redirect's OPERATOR trace says why ([cleanupEndReason]) and live cleanup actions are queued.
 * The environment-tier settle ([settleEnvTierAtTerminal]: holds kept, claims dropped) follows.
 */
internal fun settleTerminal(
    ctx: WorkflowContext,
    status: String,
    finalState: String,
    from: String = InstanceStatus.RUNNING,
    cleanupEndReason: String = "step failed",
) {
    val root = ctx.root
    var toStatus = status
    var toFinal = finalState
    var fromStatus = from
    val oc = root.operatorCleanup
    var cleanupEnded = false
    if (oc?.phase == "cleanup") {
        val final = FINAL_STATUS.getValue(oc.kind)
        if (toStatus != final && (fromStatus == InstanceStatus.RUNNING || fromStatus == CLEANUP_STATUS[oc.kind] || fromStatus == HALT_STATUS[oc.kind])) {
            toStatus = final; toFinal = final
            if (fromStatus != HALT_STATUS[oc.kind]) fromStatus = CLEANUP_STATUS.getValue(oc.kind)
            cleanupEnded = true
        } else if (fromStatus == InstanceStatus.RUNNING) {
            fromStatus = CLEANUP_STATUS.getValue(oc.kind)
            cleanupEnded = true
        }
    }
    val row = root.tx.instance(root.id) ?: return
    if (row.status != fromStatus) return // first terminal wins
    val at = root.now()
    root.tx.updateInstance(row.copy(status = toStatus, finalState = toFinal, endedAt = at, updatedAt = at))

    if (cleanupEnded) {
        root.recordTrace(null, TraceState.OPERATOR, null, "${cleanupLabel(oc!!.kind)} cleanup ended: $cleanupEndReason")
        queueLiveCleanupActions(root)
    }

    flushSharedValues(root)
    settleEnvTierAtTerminal(root)

    root.recordFailedActiveRuns(null, "cancelled")

    val trace = assembleReferenceTrace(root.tx.trace(root.id).sortedBy { it.id }, root.spec)
    val properties = root.props.toHistoryJson()
    // Fitted to a byte budget so the record can be read back (HistoryLimits, Plan 9).
    root.tx.insertHistory(HistoryLimits.fit(HistoryRow(
        instanceId = root.id,
        finalState = toFinal,
        startingParams = row.startingParams,
        outputs = workflowOutputs(root.spec.raw, properties),
        id = UUID.randomUUID().toString(),
        runtimeNumber = row.runtimeNumber,
        runtimeLabel = row.runtimeLabel,
        masterName = row.masterName,
        masterOid = row.masterOid,
        masterVersion = row.masterVersion,
        masterState = row.masterState,
        startedAt = row.startedAt,
        finishedAt = at,
        trace = trace.toJson(),
        properties = properties,
        stepParams = root.state.stepSnapshots,
        stepNames = JsonObject(collectStepNames(root.spec).mapValues { JsonPrimitive(it.value) }),
        createdByInstanceId = row.createdByInstanceId,
        createdByLabel = row.createdByLabel,
        scheduleLabel = row.scheduleLabel,
        createdAt = at,
    )))
}

/**
 * mission-control-db `workflowOutputs` (E.6.2): for each root output spec with a non-empty string
 * `id`: key = non-empty string `target` else `id`; value = exact key, else the whole-property group
 * JSON, else `props[id]`, else "".
 */
internal fun workflowOutputs(spec: JsonObject, props: JsonObject): JsonArray {
    val specs = spec["output_parameter_specifications"] as? JsonArray ?: return JsonArray(emptyList())
    val flat = props.mapValues { JsValues.stringOf(it.value) }
    fun resolveFlatKey(key: String): String? {
        flat[key]?.let { return it }
        val prefix = "$key."
        val entries = flat.entries.filter { it.key.startsWith(prefix) }
            .map { it.key.substring(prefix.length) to it.value }
            .filter { JsValues.lowerRoot(it.first) != "description" }
        if (entries.isEmpty()) return null
        return JsValues.stringOf(JsonArray(entries.map { (n, v) ->
            JsonObject(linkedMapOf("name" to JsonPrimitive(n), "value" to JsonPrimitive(v)))
        }))
    }
    val out = ArrayList<JsonObject>()
    for (p in specs) {
        val o = p as? JsonObject ?: continue
        val id = (o["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (id.isNullOrEmpty()) continue
        val target = (o["target"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val key = if (!target.isNullOrEmpty()) target else id
        out.add(JsonObject(linkedMapOf(
            "name" to JsonPrimitive(id),
            "value" to JsonPrimitive(resolveFlatKey(key) ?: flat[id] ?: ""),
        )))
    }
    return JsonArray(out)
}
