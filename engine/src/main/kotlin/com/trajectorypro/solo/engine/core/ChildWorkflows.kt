package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.store.StepRow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Port of the WORKFLOW PROXY half of core/transition.ts (C.3.8, C.4.8, A.3.15): activateWorkflowProxy,
// isChildComplete, completeChildWorkflow, the child case of settleIfComplete and escalateChildFailure.
// A child spec runs as step rows of the SAME instance (node_oid = child oid) through a memoized child
// view of the root context ([WorkflowContext.contextForNode]); `engine_state.childActive` links each
// parked proxy step oid to the child spec oid it is running.

/** The proxy step oid whose `childActive` entry names [childOid], if any (reference `Object.entries(...).find`). */
internal fun proxyOfChild(root: WorkflowContext, childOid: String): String? =
    root.state.childActive.entries.firstOrNull { (it.value as? JsonPrimitive)?.contentOrNull == childOid }?.key

/**
 * transition.ts `activateWorkflowProxy`. The child is the FIRST `children[]` entry of the owning
 * spec whose `local_id` equals the step's `local_id`; none -> the step auto-completes as a no-op.
 * Otherwise: map starting params from the step's resolved inputs, build a FRESH child (order
 * counter, step-scoped state, property home and cached view all reset), register the child's
 * non-environment resources, trace EXECUTING and park WAITING_ACTION (action instance null, no
 * wake), link `childActive`, trace the child START COMPLETED on the child's own counter and drain
 * the child cascade, then check whether the child already finished.
 */
internal fun activateWorkflowProxy(ctx: WorkflowContext, target: StepRow, stepDef: MasterWorkflowStep): Activation {
    val childSpec = ctx.spec.childSpecs().firstOrNull { it.localId == stepDef.localId }
    if (childSpec == null) {
        val settled = finishStep(ctx, target)
        return Activation(settled, !settled)
    }

    val startingParams = LinkedHashMap<String, String>()
    val inputs = stepDef.inputParameterSpecifications
    val childStarting = childSpec.startingParameterSpecifications
    if (inputs != null && childStarting != null) {
        // D9: the step's RESOLVED inputs (runStepActivation resolved them just above).
        val resolved = ctx.props.getInputParameters()
        for (childParam in childStarting) {
            val parentParam = inputs.firstOrNull { it.id == childParam.id } ?: continue
            startingParams[childParam.id] = resolved[parentParam.id] ?: parentParam.defaultValue
        }
    }

    // Fresh child every activation (the reference builds a new engine per activation).
    val root = ctx.root
    root.updateState { copy(orderCounters = orderCounters - childSpec.oid) }
    clearStepScopedState(root, childSpec.steps.map { it.oid })
    root.updateState { copy(childProperties = childProperties.with(childSpec.oid, JsonObject(emptyMap()))) }
    root.dropCachedView(childSpec.oid)
    val childCtx = root.contextForNode(childSpec.oid)
    childCtx.props.initializeFromWorkflow(childSpec)
    childCtx.props.initializeFromSetup(ctx.props.toFlatMap())
    childCtx.props.initializeStartingParameters(childSpec.startingParameterSpecifications, startingParams)

    // The child's own workflow-scoped resources join the shared manager (no-op when already registered).
    root.res.resources?.let { mgr ->
        for (r in childSpec.resourcePropertySpecifications ?: emptyList()) {
            if (r.scope != "environment") mgr.registerResource("${childSpec.oid}:${r.name}", r, childSpec.oid, "workflow")
        }
    }

    ctx.recordTrace(target.stepOid, TraceState.EXECUTING)
    ctx.updateRow(target.id) { copy(state = StepState.WAITING_ACTION, startedAt = ctx.now(), updatedAt = ctx.now()) }
    ctx.updateState { copy(childActive = childActive.with(target.stepOid, JsonPrimitive(childSpec.oid))) }

    // No child START (validation does not walk children): the parent stays parked, as in the reference.
    val childStart = childSpec.steps.firstOrNull { it.canonical() == StepType.START.wire } ?: return Activation.NONE
    childCtx.recordTrace(childStart.oid, TraceState.COMPLETED)
    if (drainCascade(childCtx, listOf(childStart.oid))) return Activation(settled = true, completed = false)
    // A child that never parked has already finished: complete the proxy inline (reference engine.ts:716-718).
    settleIfComplete(root, childSpec.oid)
    return Activation.NONE
}

/**
 * transition.ts `isChildComplete`: some END row of the child is COMPLETED and no row scoped to the
 * child's node is non-terminal (a running grandchild keeps its own proxy row non-terminal here).
 */
internal fun isChildComplete(root: WorkflowContext, childSpec: MasterWorkflowSpecification): Boolean {
    val rows = root.rows().filter { it.nodeOid == childSpec.oid }
    if (rows.none { it.stepType == "END" && it.state == StepState.COMPLETED }) return false
    return rows.all { StepState.isTerminal(it.state) }
}

/**
 * transition.ts `completeChildWorkflow`: drop the link, map the child's outputs (by id, the child's
 * flat property NAMED BY THE OUTPUT ID, missing = '') onto the proxy step's output targets in the
 * OWNING context, trace COMPLETED (no after_action), flip the row and drain the owner's cascade.
 */
internal fun completeChildWorkflow(root: WorkflowContext, parentRow: StepRow, childSpec: MasterWorkflowSpecification) {
    val ownerCtx = root.contextForNode(parentRow.nodeOid)
    val parentStepDef = ownerCtx.stepDef(parentRow.stepOid) ?: return

    root.updateState { copy(childActive = childActive.without(parentRow.stepOid)) }

    val childOuts = childSpec.outputParameterSpecifications
    val parentOuts = parentStepDef.outputParameterSpecifications
    if (childOuts != null && parentOuts != null) {
        val childProps = root.contextForNode(childSpec.oid).props.toFlatMap()
        for (childOut in childOuts) {
            val target = parentOuts.firstOrNull { it.id == childOut.id }?.target
            if (!target.isNullOrEmpty()) ownerCtx.props.set(target, childProps[childOut.id] ?: "")
        }
    }

    ownerCtx.recordTrace(parentRow.stepOid, TraceState.COMPLETED)
    ownerCtx.updateRow(parentRow.id) { copy(state = StepState.COMPLETED, completedAt = ownerCtx.now(), updatedAt = ownerCtx.now()) }
    drainCascade(ownerCtx, listOf(parentRow.stepOid))
}

/** The child case of transition.ts `settleIfComplete` (the root case lives in Settle.kt). */
internal fun settleChildIfComplete(ctx: WorkflowContext, nodeOid: String) {
    val root = ctx.root
    val childSpec = findSpecByOid(root.spec, nodeOid) ?: return
    if (!isChildComplete(root, childSpec)) return
    val parentStepOid = proxyOfChild(root, nodeOid) ?: return // already completed / cleared
    val parentRow = root.row(parentStepOid) ?: return
    completeChildWorkflow(root, parentRow, childSpec)
    settleIfComplete(root, parentRow.nodeOid)
}

/**
 * transition.ts `escalateChildFailure` (C.4.8 failure escalation): an uncaught failure in child
 * [ctx] tears the child subtree down (rows deleted with `cancelled` runs, links / property homes /
 * cached views dropped, queued waiters and pending grants of the subtree discarded, step-scoped and
 * deferred state cleared) and fails the parent's proxy step with the same mode and the wrapped
 * message `Uncaught <MODE> in child workflow '<child local_id>' at step '<step local_id>'[: <error>]`.
 * Returns the recursive failStep's settled flag, or null when the link / proxy row is missing
 * (defensive: the caller falls back to the dead-branch shape).
 */
internal fun escalateChildFailure(ctx: WorkflowContext, stepDef: MasterWorkflowStep?, mode: String, error: String?): Boolean? {
    val root = ctx.root
    val proxyStepOid = proxyOfChild(root, ctx.spec.oid) ?: return null
    val (parentCtx, _) = root.findStep(proxyStepOid) ?: return null
    val proxyRow = root.row(proxyStepOid) ?: return null

    // Snapshot BEFORE teardown: knownStepOids walks the childActive links the teardown deletes.
    val childKnown = knownStepOids(ctx)
    tearDownActiveChild(parentCtx, proxyStepOid)
    cancelWaitersOf(root, childKnown, flushWorkflow = true)
    clearStepScopedState(root, childKnown)
    root.updateState {
        copy(
            deferredFailures = kotlinx.serialization.json.JsonArray(deferredFailures.filter { f ->
                ((f as? JsonObject)?.get("stepOid") as? JsonPrimitive)?.contentOrNull !in childKnown
            }),
            deferredRouting = deferredRouting.filter { it !in childKnown },
        )
    }

    val wrapped = "Uncaught $mode in child workflow '${ctx.spec.localId}' at step '${stepDef?.localId ?: "unknown"}'" +
        (if (!error.isNullOrEmpty()) ": $error" else "")
    if (failStep(parentCtx, proxyRow, mode, wrapped)) return true
    // Only when the parent is not mid-drain: a live outer drain has merely QUEUED the catch network,
    // and its own caller tail runs settleIfComplete once the network has actually run.
    if (!parentCtx.cascadeDraining) settleIfComplete(root, parentCtx.spec.oid)
    return false
}
