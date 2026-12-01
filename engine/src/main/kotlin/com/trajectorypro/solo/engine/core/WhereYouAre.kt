package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.store.StoreTx

// Port of MissionPilot src/task/where.ts ("Where you are in <runtime>", FormKit spec H.9).

/** One line of "Where you are": a step of the current (sub-)workflow, its raw [StepState] ([IDLE_STATE] with no row), and whether it is the step on screen. */
data class WhereItem(val stepOid: String, val name: String, val state: String, val current: Boolean)

/** The state of a step that has no row yet (Pilot `IDLE_STATE`). */
const val IDLE_STATE = "IDLE"

private val ENDPOINTS = setOf(StepType.START.wire, StepType.END.wire)

/**
 * where.ts `orderSteps`: a breadth-first walk from the START steps along the connections (each step once, so
 * branches and loops are listed once), then the steps no connection from START reaches, by position (`y`, then
 * `x`; steps without a position after those with one, in spec order). START and END are left out.
 */
internal fun orderSteps(spec: MasterWorkflowSpecification): List<MasterWorkflowStep> {
    val byOid = spec.steps.associateBy { it.oid }
    val next = LinkedHashMap<String, MutableList<String>>()
    for (c in spec.connections) next.getOrPut(c.fromStepId) { ArrayList() }.add(c.toStepId)

    val seen = HashSet<String>()
    val walked = ArrayList<MasterWorkflowStep>()
    val queue = ArrayDeque(spec.steps.filter { it.canonical() == StepType.START.wire }.map { it.oid })
    while (queue.isNotEmpty()) {
        val oid = queue.removeFirst()
        if (!seen.add(oid)) continue
        byOid[oid]?.let { walked.add(it) }
        for (to in next[oid].orEmpty()) if (to !in seen) queue.addLast(to)
    }
    val rest = spec.steps.filter { it.oid !in seen }.sortedWith(
        compareBy<MasterWorkflowStep>({ it.position == null }, { it.position?.y }, { it.position?.x }),
    )
    return (walked + rest).filter { it.canonical() !in ENDPOINTS }
}

/**
 * where.ts `whereItems` over [owner], the (sub-)workflow holding the step: every listed step with its row state
 * from [states] (stepOid -> state; [IDLE_STATE] when absent) and `current` for [currentOid]. The name is `local_id`, else the oid.
 */
internal fun whereItems(owner: MasterWorkflowSpecification, states: Map<String, String>, currentOid: String?): List<WhereItem> =
    orderSteps(owner).map { s -> WhereItem(s.oid, s.localId.ifEmpty { s.oid }, states[s.oid] ?: IDLE_STATE, s.oid == currentOid) }

/**
 * [MissionEngine.whereYouAre]: the steps of the workflow that owns step row [stepRowId] (its `node_oid`; a step
 * inside a WORKFLOW PROXY child lists that child's steps only). Empty when the instance or the row is gone or the
 * spec cannot be read.
 */
internal fun readWhereYouAre(tx: StoreTx, instanceId: String, stepRowId: String): List<WhereItem> {
    val inst = tx.instance(instanceId) ?: return emptyList()
    val rows = tx.steps(instanceId)
    val target = rows.firstOrNull { it.id == stepRowId } ?: return emptyList()
    val spec = try { SpecJson.parseElement(inst.specJson) } catch (e: Exception) { return emptyList() }
    val owner = findSpecByOid(spec, target.nodeOid) ?: findStepInSpec(spec, target.stepOid)?.first ?: spec
    return whereItems(owner, rows.associate { it.stepOid to it.state }, target.stepOid)
}
