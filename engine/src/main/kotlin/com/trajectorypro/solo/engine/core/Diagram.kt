package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.spec.canonicalStepType
import com.trajectorypro.solo.engine.store.StoreTx

/**
 * One step box of the workflow diagram: its Designer canvas position ([x], [y]; null when the spec has none), its
 * canonical step type wire ([type], e.g. `START`, `USER_INTERACTION`; the raw string when unknown), its row state
 * ([IDLE_STATE] with no row) and whether it is the step on screen.
 */
data class DiagramNode(
    val stepOid: String,
    val name: String,
    val type: String,
    val x: Double?,
    val y: Double?,
    val state: String,
    val current: Boolean,
)

/**
 * A connection from one step to another: the source handle it leaves by ([sourceHandle], `yes` / `no` on a YES_NO
 * step) and Designer's routing [waypoints] (only the first one moves the line, as in Mission Pilot).
 */
data class DiagramEdge(
    val from: String,
    val to: String,
    val sourceHandle: String? = null,
    val waypoints: List<com.trajectorypro.solo.engine.spec.Point> = emptyList(),
)

/** The notations Designer draws in (`display_style`); anything else is drawn as [FLOWCHART]. */
const val FLOWCHART = "flowchart"
const val BPMN = "bpmn"
const val ISA88 = "isa88"

/**
 * The (sub-)workflow holding a step, as Mission Designer draws it (phone pass). [name] is its `local_id`;
 * [notation] is its `display_style` ([FLOWCHART], [BPMN] or [ISA88]): BPMN flows left to right, the others top down.
 */
data class WorkflowDiagram(
    val name: String,
    val nodes: List<DiagramNode>,
    val edges: List<DiagramEdge>,
    val notation: String = FLOWCHART,
)

/** The diagram of [owner] with the row states of [states] (stepOid -> state) and [currentOid] marked. */
internal fun diagramOf(owner: MasterWorkflowSpecification, states: Map<String, String>, currentOid: String?): WorkflowDiagram {
    val oids = owner.steps.map { it.oid }.toSet()
    return WorkflowDiagram(
        name = owner.localId.ifEmpty { owner.oid },
        nodes = owner.steps.map { s ->
            DiagramNode(
                s.oid, s.localId.ifEmpty { s.oid }, canonicalStepType(s.stepType)?.wire ?: s.stepType,
                s.position?.x, s.position?.y, states[s.oid] ?: IDLE_STATE, s.oid == currentOid,
            )
        },
        edges = owner.connections.filter { it.fromStepId in oids && it.toStepId in oids }
            .map { DiagramEdge(it.fromStepId, it.toStepId, it.sourceHandleId, it.waypoints.orEmpty()) },
        notation = owner.displayStyle?.takeIf { it == BPMN || it == ISA88 } ?: FLOWCHART,
    )
}

/**
 * [MissionEngine.diagram]: the workflow that owns step row [stepRowId] (the same owner as [readWhereYouAre]), every
 * step including START and END. Null when the instance or the row is gone or the spec cannot be read. With no
 * [stepRowId]: the run's top-level workflow, no step marked current.
 */
internal fun readDiagram(tx: StoreTx, instanceId: String, stepRowId: String?): WorkflowDiagram? {
    val inst = tx.instance(instanceId) ?: return null
    val rows = tx.steps(instanceId)
    val target = if (stepRowId == null) null else rows.firstOrNull { it.id == stepRowId } ?: return null
    val spec = try { SpecJson.parseElement(inst.specJson) } catch (e: Exception) { return null }
    val owner = if (target == null) spec else findSpecByOid(spec, target.nodeOid) ?: findStepInSpec(spec, target.stepOid)?.first ?: spec
    return diagramOf(owner, rows.associate { it.stepOid to it.state }, target?.stepOid)
}
