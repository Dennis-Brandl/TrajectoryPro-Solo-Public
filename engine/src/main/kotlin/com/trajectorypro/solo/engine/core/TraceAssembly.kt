package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.spec.canonicalStepType
import com.trajectorypro.solo.engine.store.TraceRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One entry of the reference-order trace (types.ts `TraceEntry`). [timestampMs] and [error] are
 * Task 7 additions (defaulted, after the brief's four fields) so the history payload (E.6.2)
 * can be built from the same list the conformance harness compares.
 */
data class ReferenceTraceEntry(
    val stepOid: String,
    val state: String,
    val order: Int,
    val afterAction: Int?,
    val timestampMs: Long = 0,
    val error: String? = null,
) {
    /** E.6.2 history entry: `{step_oid, state, order, timestamp, after_action?, error?}`. */
    fun toJson(): JsonObject = JsonObject(LinkedHashMap<String, JsonElement>().apply {
        put("step_oid", JsonPrimitive(stepOid))
        put("state", JsonPrimitive(state))
        put("order", JsonPrimitive(order))
        put("timestamp", JsonPrimitive(timestampMs))
        afterAction?.let { put("after_action", JsonPrimitive(it)) }
        error?.takeIf { it.isNotEmpty() }?.let { put("error", JsonPrimitive(it)) }
    })
}

fun List<ReferenceTraceEntry>.toJson(): JsonArray = JsonArray(map { it.toJson() })

/**
 * Port of core/trace-assembly.ts `assembleReferenceTrace` (C.3.8, E.6.2). Rows are grouped by the
 * spec that owns their step (null-step and unknown-step rows belong to the root), each group sorted
 * by `(orderIndex, id)`; a completed child's whole trace is spliced immediately before the parent
 * WORKFLOW PROXY's first COMPLETED entry; still-active children are appended at the end of their
 * owner's trace, ordered by their smallest row id. The conformance harness and the terminal
 * history assembler both use this one function.
 */
fun assembleReferenceTrace(rows: List<TraceRow>, spec: MasterWorkflowSpecification): List<ReferenceTraceEntry> {
    val nodeOfStep = HashMap<String, String>()
    val proxyChild = HashMap<String, String>()
    val specByOid = HashMap<String, MasterWorkflowSpecification>()

    fun collect(s: MasterWorkflowSpecification) {
        specByOid[s.oid] = s
        val children = s.childSpecs()
        for (st in s.steps) {
            nodeOfStep[st.oid] = s.oid
            if (canonicalStepType(st.stepType) == StepType.WORKFLOW_PROXY) {
                children.firstOrNull { it.localId == st.localId }?.let { proxyChild[st.oid] = it.oid }
            }
        }
        for (c in children) collect(c)
    }
    collect(spec)

    val byNode = LinkedHashMap<String, MutableList<TraceRow>>()
    for (row in rows) {
        val nodeOid = row.stepOid?.let { nodeOfStep[it] }?.takeIf { it.isNotEmpty() } ?: spec.oid
        byNode.getOrPut(nodeOid) { ArrayList() }.add(row)
    }
    for (list in byNode.values) list.sortWith(compareBy<TraceRow>({ it.orderIndex }, { it.id }))

    fun toEntry(r: TraceRow) = ReferenceTraceEntry(
        stepOid = r.stepOid ?: "", state = r.state, order = r.orderIndex, afterAction = r.afterAction,
        timestampMs = r.atMs, error = r.error?.takeIf { it.isNotEmpty() },
    )

    fun assembleNode(nodeOid: String, consumed: MutableSet<String>): List<ReferenceTraceEntry> {
        val result = ArrayList<ReferenceTraceEntry>()
        for (row in byNode[nodeOid] ?: emptyList()) {
            if (row.state == TraceState.COMPLETED && row.stepOid != null) {
                val childOid = proxyChild[row.stepOid]
                if (childOid != null && childOid !in consumed && childOid in byNode) {
                    consumed.add(childOid)
                    result.addAll(assembleNode(childOid, consumed))
                }
            }
            result.add(toEntry(row))
        }
        val stillActive = LinkedHashSet<String>()
        for (s in specByOid[nodeOid]?.steps ?: emptyList()) {
            val childOid = proxyChild[s.oid]
            if (childOid != null && childOid !in consumed && childOid in byNode) stillActive.add(childOid)
        }
        for (childOid in stillActive.sortedBy { c -> byNode.getValue(c).minOf { it.id } }) {
            consumed.add(childOid)
            result.addAll(assembleNode(childOid, consumed))
        }
        return result
    }

    return assembleNode(spec.oid, HashSet())
}
