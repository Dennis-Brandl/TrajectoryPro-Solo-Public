package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.spec.WorkflowConnection
import com.trajectorypro.solo.engine.spec.canonicalStepType
import com.trajectorypro.solo.engine.spec.needsUserAction
import com.trajectorypro.solo.engine.store.StepRow
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Port of the cascade core of core/transition.ts (C.3.5, C.3.6, C.4.1–C.4.3): routing,
// materializeAndActivate (with the resource gate), drainCascade (with the dequeue-time release),
// activateAndCascade, runStepActivation, finishStep and processReadyStep. failStep and RETURN live
// in TryCatch.kt, the resource commands in Resources.kt. Extension points for later tasks are marked
// "Task N:" at the exact place the reference code sits.

/** transition.ts `MAX_CASCADE_ACTIVATIONS` (C.1.10). */
const val MAX_CASCADE_ACTIVATIONS = 10_000

class CascadeExceededError(limit: Int) :
    RuntimeException("cascade exceeded $limit activations — possible unterminated machine cycle")

/** transition.ts `StartRecoveryFailedError`: the start path's own inline recovery threw. */
class StartRecoveryFailedError(override val cause: Throwable) : RuntimeException(cause.message, cause)

internal data class Activation(val settled: Boolean, val completed: Boolean) {
    companion object {
        val NONE = Activation(settled = false, completed = false)
    }
}

/** Canonical wire type of a step (C.4.1): `SELECT_1` -> `SELECT 1`, everything else as written. */
internal fun MasterWorkflowStep.canonical(): String = canonicalWire(stepType)

private fun unsupported(type: String): Nothing = error("engine v1: step type \"$type\" is not yet supported")

// ── materializeAndActivate / drainCascade / activateAndCascade (C.3.6) ──

/**
 * transition.ts `materializeAndActivate`: insert the target READY (or reset a COMPLETED row for a
 * cycle re-entry) and immediately activate it. [setBackTarget] distinguishes the reference's
 * "backTarget omitted" (false) from "backTarget = null" (true, [backTarget] null).
 */
internal fun materializeAndActivate(
    ctx: WorkflowContext, stepOid: String, stepDef: MasterWorkflowStep,
    setBackTarget: Boolean = false, backTarget: String? = null,
): Activation {
    if (ctx.dead) return Activation.NONE
    if (refuseOutsideCleanup(ctx, stepOid)) return Activation(settled = true, completed = false)
    val existing = ctx.row(stepOid)
    val target: StepRow
    if (existing != null) {
        if (existing.state == StepState.WAITING_GATE) {
            // Armed gate (transition.ts:929-945): complete it now if armedGates[t].open, else hold progress.
            return reachArmedGate(ctx, stepOid, existing, setBackTarget, backTarget)
        }
        if (existing.state != StepState.COMPLETED) return Activation.NONE // no re-entry onto a live step
        ctx.updateState { copy(routingContext = routingContext.without(stepOid)) }
        ctx.updateRow(existing.id) {
            copy(
                state = StepState.READY, completedAt = null, error = null, startedAt = null, updatedAt = ctx.now(),
                wakeAt = null, actionInstanceId = null, actionServerUri = null, actionInvokedOid = null,
            )
        }
        target = ctx.row(stepOid)!!
    } else {
        target = StepRow(
            id = UUID.randomUUID().toString(), instanceId = ctx.id, stepOid = stepOid,
            contextPath = contextPathOf(ctx.root.spec, ctx.spec.oid), state = StepState.READY,
            startedAt = null, wakeAt = null, stepParams = JsonObject(emptyMap()),
            nodeOid = ctx.spec.oid, stepType = stepDef.canonical(), createdAt = ctx.now(), updatedAt = ctx.now(),
        )
        ctx.tx.upsertStep(target)
    }
    if (setBackTarget) ctx.updateState { copy(backFrom = backFrom.with(stepOid, backTarget.json())) }

    if (stepHasResourceCommands(stepDef)) {
        when (val granted = tryActivateResources(ctx, stepOid, stepDef.resourceCommandSpecifications!!)) {
            is ResourceAttempt.BadCount -> {
                // A property-sourced Acquire count or Synchronize partner count is unusable, or the partner count differs
                // from the group already waiting: the step fails (TRY-catchable), holding nothing.
                return Activation(failStep(ctx, target, "ERROR", granted.error, nothingHeld = true), completed = false)
            }
            ResourceAttempt.Blocked -> {
                ctx.recordTrace(stepOid, TraceState.WAITING)
                // Earlier commands may have granted before a later one blocked: flush right here.
                return Activation(resumeGrantedSteps(ctx).settled, completed = false) // row stays READY
            }
            ResourceAttempt.Granted -> Unit
        }
    }

    return runStepActivation(ctx, target, stepDef)
}

/**
 * transition.ts `drainCascade`: breadth-first cascade of just-completed step oids through
 * [WorkflowContext.cascadeQueue]. Re-entrant calls for the SAME context only enqueue. Returns
 * true iff the cascade settled the whole instance.
 */
internal fun drainCascade(ctx: WorkflowContext, seed: List<String>): Boolean {
    ctx.cascadeQueue.addAll(seed)
    if (ctx.cascadeDraining) return false
    ctx.cascadeDraining = true
    try {
        while (true) {
            if (ctx.dead) { ctx.cascadeQueue.clear(); return false }
            while (ctx.cascadeQueue.isNotEmpty()) {
                if (ctx.dead) { ctx.cascadeQueue.clear(); return false }
                val stepOid = ctx.cascadeQueue.removeFirst()
                val dequeuedDef = ctx.stepDef(stepOid)

                // Dequeue-time release (I2): a step whose release already ran at CATCH time
                // (release_on_catch) consumes its marker instead; resumeGrantedSteps always runs.
                if (dequeuedDef != null && stepHasResourceCommands(dequeuedDef)) {
                    if (ctx.state.releasedOnCatch[stepOid] != null) {
                        ctx.updateState { copy(releasedOnCatch = releasedOnCatch.without(stepOid)) }
                    } else {
                        val errors = releaseResourceCompletionCommands(ctx, stepOid, dequeuedDef.resourceCommandSpecifications!!)
                        recordReleaseErrors(ctx, stepOid, errors)
                    }
                    if (resumeGrantedSteps(ctx).settled) return true
                }

                val outgoing = getRoutedConnections(ctx, stepOid)
                val carry = carriedBackTarget(
                    dequeuedDef?.canonical() ?: "", stepOid,
                    (ctx.state.backFrom[stepOid] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content, outgoing.size,
                )
                for (conn in outgoing) {
                    if (ctx.dead) break
                    val stepDef = ctx.stepDef(conn.toStepId) ?: continue
                    val targetType = stepDef.canonical()
                    if (targetType == StepType.WAIT_ALL.wire) {
                        ctx.updateState { copy(backFrom = backFrom.with(stepDef.oid, JsonNull)) }
                        if (refuseOutsideCleanup(ctx, stepDef.oid)) return true
                        if (waitAllArrival(ctx, stepDef, stepOid)) ctx.cascadeQueue.addLast(stepDef.oid)
                    } else {
                        if (ctx.root.cascadeActivationCount >= MAX_CASCADE_ACTIVATIONS) throw CascadeExceededError(MAX_CASCADE_ACTIVATIONS)
                        ctx.root.cascadeActivationCount++
                        val r = materializeAndActivate(
                            ctx, conn.toStepId, stepDef, setBackTarget = true,
                            backTarget = if (isJoinType(targetType)) null else carry,
                        )
                        if (r.settled) return true
                        if (r.completed) ctx.cascadeQueue.addLast(conn.toStepId)
                    }
                }
            }
            if (ctx.dead) { ctx.cascadeQueue.clear(); return false }
            val swept = sweepPendingWaitAlls(ctx)
            if (swept.isEmpty()) break
            ctx.cascadeQueue.addAll(swept)
        }
        return false
    } finally {
        ctx.cascadeDraining = false
    }
}

/**
 * transition.ts `activateAndCascade`: activate ONE target directly (GOTO/RETRY re-entry, a CATCH
 * entered by failStep, Back) and continue the cascade if it completes. Returns settled.
 */
internal fun activateAndCascade(ctx: WorkflowContext, targetOid: String, sourceOid: String): Boolean {
    val stepDef = ctx.stepDef(targetOid) ?: return false
    if (refuseOutsideCleanup(ctx, targetOid)) return true
    if (stepDef.canonical() == StepType.WAIT_ALL.wire) {
        if (!waitAllArrival(ctx, stepDef, sourceOid)) return false
        return drainCascade(ctx, listOf(stepDef.oid))
    }
    val r = materializeAndActivate(ctx, targetOid, stepDef)
    if (r.settled) return true
    if (r.completed) return drainCascade(ctx, listOf(targetOid))
    return false
}

/** transition.ts `getIncomingStepOids`: distinct sources of connections into [targetOid], in connection order. */
private fun incomingStepOids(ctx: WorkflowContext, targetOid: String): List<String> =
    ctx.spec.connections.filter { it.toStepId == targetOid }.map { it.fromStepId }.distinct()

private fun waitAllRow(ctx: WorkflowContext, join: MasterWorkflowStep, state: String, completed: Boolean): StepRow {
    val now = ctx.now()
    return StepRow(
        id = UUID.randomUUID().toString(), instanceId = ctx.id, stepOid = join.oid,
        contextPath = contextPathOf(ctx.root.spec, ctx.spec.oid), state = state,
        startedAt = now, wakeAt = null, stepParams = JsonObject(emptyMap()),
        nodeOid = ctx.spec.oid, stepType = join.canonical(), completedAt = if (completed) now else null,
        createdAt = now, updatedAt = now,
    )
}

private fun waitAllTracking(expected: List<String>, completed: Collection<String>): JsonObject = JsonObject(linkedMapOf(
    "expected" to JsonArray(expected.map { JsonPrimitive(it) }),
    "completed" to JsonArray(completed.map { JsonPrimitive(it) }),
))

private fun JsonElement?.stringList(): List<String> =
    (this as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: emptyList()

/**
 * transition.ts `waitAllArrival` (C.3.7): record that [sourceOid] reached [join]. Only traces and
 * mutates the row; returns true iff the join just became COMPLETED (the caller queues it for the
 * next wave). First touch seeds `expected` from the incoming edges and `completed` from the
 * arriving source plus every incoming predecessor already COMPLETED; an already-satisfied first
 * touch skips the EXECUTING park. A join that is no longer EXECUTING never re-enters.
 */
internal fun waitAllArrival(ctx: WorkflowContext, join: MasterWorkflowStep, sourceOid: String): Boolean {
    val existing = ctx.row(join.oid)
    if (existing == null) {
        val expected = incomingStepOids(ctx, join.oid)
        val completed = LinkedHashSet<String>()
        if (expected.isNotEmpty()) {
            val done = ctx.rows().filter { it.state == StepState.COMPLETED }.map { it.stepOid }.toSet()
            for (e in expected) if (e in done) completed.add(e)
        }
        completed.add(sourceOid)
        ctx.updateState { copy(waitAll = waitAll.with(join.oid, waitAllTracking(expected, completed))) }
        if (expected.isNotEmpty() && completed.size >= expected.size) {
            ctx.updateState { copy(waitAll = waitAll.without(join.oid)) }
            ctx.recordTrace(join.oid, TraceState.COMPLETED)
            ctx.tx.upsertStep(waitAllRow(ctx, join, StepState.COMPLETED, completed = true))
            return true
        }
        ctx.recordTrace(join.oid, TraceState.EXECUTING)
        ctx.tx.upsertStep(waitAllRow(ctx, join, StepState.EXECUTING, completed = false))
        return false
    }
    if (existing.state != StepState.EXECUTING) return false

    val tracking = ctx.state.waitAll[join.oid] as? JsonObject
    val expected = if (tracking != null) tracking["expected"].stringList() else incomingStepOids(ctx, join.oid)
    val completed = LinkedHashSet(tracking?.get("completed").stringList())
    completed.add(sourceOid)
    ctx.updateState { copy(waitAll = waitAll.with(join.oid, waitAllTracking(expected, completed))) }
    if (completed.size >= expected.size) {
        ctx.updateState { copy(waitAll = waitAll.without(join.oid)) }
        ctx.recordTrace(join.oid, TraceState.COMPLETED)
        ctx.updateRow(existing.id) { copy(state = StepState.COMPLETED, completedAt = ctx.now(), updatedAt = ctx.now()) }
        return true
    }
    return false
}

/**
 * transition.ts `sweepPendingWaitAlls` (C.3.7), run once per drain wave after the queue empties:
 * seed any untouched WAIT ALL whose every incoming source already has a row, in step-definition
 * order, tracing EXECUTING and (when already satisfied) COMPLETED. Returns the oids that became
 * COMPLETED so the caller re-drains them. (The reference leaves those un-redrained until the next
 * trigger; no fixture can tell the difference, see the reference doc comment.)
 */
internal fun sweepPendingWaitAlls(ctx: WorkflowContext): List<String> {
    val completedNow = ArrayList<String>()
    for (stepDef in ctx.spec.steps) {
        if (stepDef.canonical() != StepType.WAIT_ALL.wire) continue
        if (ctx.row(stepDef.oid) != null) continue
        val incoming = incomingStepOids(ctx, stepDef.oid)
        if (incoming.isEmpty()) continue
        val byOid = ctx.rows().filter { it.stepOid in incoming }.associate { it.stepOid to it.state }
        if (!incoming.all { it in byOid }) continue

        val completed = incoming.filter { byOid[it] == StepState.COMPLETED }
        ctx.updateState { copy(waitAll = waitAll.with(stepDef.oid, waitAllTracking(incoming, completed))) }
        ctx.recordTrace(stepDef.oid, TraceState.EXECUTING)
        val inserted = waitAllRow(ctx, stepDef, StepState.EXECUTING, completed = false)
        ctx.tx.upsertStep(inserted)
        if (completed.size >= incoming.size) {
            ctx.updateState { copy(waitAll = waitAll.without(stepDef.oid)) }
            ctx.recordTrace(stepDef.oid, TraceState.COMPLETED)
            ctx.updateRow(inserted.id) { copy(state = StepState.COMPLETED, completedAt = ctx.now(), updatedAt = ctx.now()) }
            completedNow.add(stepDef.oid)
        }
    }
    return completedNow
}

// ── Step activation (transition.ts runStepActivation, C.3.6 / C.4) ──

internal fun runStepActivation(
    ctx: WorkflowContext, target: StepRow, stepDef: MasterWorkflowStep,
    @Suppress("UNUSED_PARAMETER") overlay: Map<String, String>? = null,
): Activation {
    val type = stepDef.canonical()

    ctx.props.resolveInputParameters(stepDef.inputParameterSpecifications)
    // v2: step-level action_property_bindings park WAITING_PROPERTIES here (C.6.6); the v1
    // capability check refuses such workflows before they can start.
    ctx.updateState {
        copy(stepSnapshots = stepSnapshots.with(target.stepOid, JsonObject(mapOf("inputParameters" to inputsJson(ctx.props.getInputParameters())))))
    }
    // formSources (§A.7.1, X.3): property/input-sourced defaults and placeholders, right after inputParameters.
    resolveFormSources(stepDef, ctx.props)?.let { sources ->
        ctx.updateState {
            val snap = stepSnapshots[target.stepOid] as JsonObject
            copy(stepSnapshots = stepSnapshots.with(target.stepOid, snap.with("formSources", sources)))
        }
    }

    when (type) {
        // dispatchReturn owns the RETURN's terminal state; it never "completes" in the cascade sense.
        StepType.RETURN.wire -> return Activation(dispatchReturn(ctx, target, stepDef), completed = false)
        // activateWorkflowProxy owns the park / no-op-complete lifecycle (ChildWorkflows.kt).
        StepType.WORKFLOW_PROXY.wire -> return activateWorkflowProxy(ctx, target, stepDef)
        StepType.GATE.wire -> return activateGateStep(ctx, target, stepDef)
    }

    val canonicalType = canonicalStepType(type)
    if (canonicalType != null && needsUserAction(canonicalType)) {
        // USER_INTERACTION / YES_NO -> WAITING_USER; ACTION PROXY -> WAITING_ACTION (C.4.3, C.4.6).
        // v1's UnsupportedActionGateway never dispatches, so no wake_at is scheduled.
        val isActionProxy = canonicalType == StepType.ACTION_PROXY
        ctx.recordTrace(target.stepOid, TraceState.EXECUTING)
        ctx.updateRow(target.id) {
            val parked = copy(
                state = if (isActionProxy) StepState.WAITING_ACTION else StepState.WAITING_USER,
                startedAt = ctx.now(), updatedAt = ctx.now(), wakeAt = null,
            )
            if (isActionProxy) parked.copy(actionInstanceId = null, actionServerUri = null, actionInvokedOid = null) else parked
        }
        if (isActionProxy) {
            // Gate spec §5.3.1 (amended 2026-08-30): a GATE that is this step's single routed
            // successor arms NOW only when its gate_config.control_previous_action is true.
            val outgoing = getRoutedConnections(ctx, target.stepOid)
            val gateDef = if (outgoing.size == 1) ctx.stepDef(outgoing[0].toStepId) else null
            if (gateDef != null && gateDef.canonical() == StepType.GATE.wire && gateDef.gateConfig?.controlPreviousAction == true) {
                armGateStep(ctx, target.stepOid, gateDef)
            }
        }
        return Activation.NONE
    }

    when (type) {
        StepType.START.wire, StepType.END.wire, StepType.PARALLEL.wire, StepType.MATH.wire, StepType.WAIT_ANY.wire -> Unit
        StepType.SELECT_1.wire -> {
            val routing = handleSelect1(stepDef, ctx.props)
            if (!routing.connectionId.isNullOrEmpty()) {
                ctx.updateState { copy(routingContext = routingContext.with(target.stepOid, routing.toJson())) }
            }
        }
        StepType.SCRIPT.wire -> {
            // D.3.4: repeating = `repeat` present as a non-null, non-array object.
            if (scriptRepeat(stepDef) != null) return activateRepeatingScript(ctx, target, stepDef)
            val failure = runOneShotScript(ctx, target, stepDef)
            if (failure != null) {
                val settled = failStep(ctx, target, "ERROR", failure)
                return Activation(settled, completed = false)
            }
        }
        // A CATCH is only ever entered by failStep (0 incoming connections); outputs come from its CatchContext.
        StepType.CATCH.wire -> activateCatchStep(ctx, target, stepDef)
        else -> unsupported(type)
    }

    val settled = finishStep(ctx, target)
    return Activation(settled, !settled)
}

/**
 * transition.ts `finishStep`: trace COMPLETED (with [afterAction] for a user-submitted completion)
 * and flip the row COMPLETED with `wake_at = null`. Never routes: the caller's cascade does.
 */
internal fun finishStep(ctx: WorkflowContext, target: StepRow, afterAction: Int? = null): Boolean {
    ctx.recordTrace(target.stepOid, TraceState.COMPLETED, afterAction)
    ctx.updateRow(target.id) {
        copy(state = StepState.COMPLETED, completedAt = ctx.now(), updatedAt = ctx.now(), wakeAt = null)
    }
    return false
}

// ── processReadyStep (C.3.5) ──

/**
 * transition.ts `processReadyStep`: advance the oldest actionable READY row of a running-like
 * instance. READY rows are ordered by `(created_at, seq)` — the store-assigned insertion
 * sequence ([StepRow.seq]) stands in for the reference's random-uuid tiebreak so a fixed test
 * clock stays deterministic. Never relies on store iteration order.
 */
internal fun processReadyStep(ctx: WorkflowContext): Boolean {
    val row = ctx.tx.instance(ctx.id) ?: return false
    if (!InstanceStatus.isRunningLike(row.status)) return false

    val readyRows = ctx.rows().filter { it.state == StepState.READY }
        .sortedWith(compareBy<StepRow>({ it.createdAt }, { it.seq }))

    // Phase 4a (D12): an operator-cancelled environment wait fails its step before a target is chosen.
    when (failOperatorCancelledWaits(ctx, readyRows)) {
        "settled" -> return true
        "failed" -> { ctx.persist(); return true }
    }

    val target = readyRows.firstOrNull { it.stepOid !in ctx.state.blockedOnResources }
    if (target == null) {
        if (readyRows.isNotEmpty()) {
            // A foreign instance's release may have granted one of this instance's queued waiters.
            val r = resumeGrantedSteps(ctx)
            if (r.settled) return true
            if (r.resumedAny) { ctx.persist(); return true }
            // Every READY step is blocked: rotate to the back of the claim order (head-of-line guard).
            ctx.tx.updateInstance(ctx.instanceRow().copy(updatedAt = ctx.now()))
        }
        return false
    }

    val stepCtx = ctx.contextForNode(target.nodeOid)
    val stepDef = stepCtx.stepDef(target.stepOid)
        ?: error("step \"${target.stepOid}\" not found in spec \"${stepCtx.spec.oid}\"")
    if (refuseOutsideCleanup(stepCtx, target.stepOid)) return true
    if (stepHasResourceCommands(stepDef)) {
        when (val granted = tryActivateResources(stepCtx, target.stepOid, stepDef.resourceCommandSpecifications!!)) {
            is ResourceAttempt.BadCount -> {
                if (failStep(stepCtx, target, "ERROR", granted.error, nothingHeld = true)) return true
                settleIfComplete(ctx, target.nodeOid)
                ctx.persist()
                return true
            }
            ResourceAttempt.Blocked -> {
                stepCtx.recordTrace(target.stepOid, TraceState.WAITING)
                if (resumeGrantedSteps(ctx).settled) return true
                ctx.persist()
                return true // did work: recorded the block
            }
            ResourceAttempt.Granted -> Unit
        }
    }

    val r = runStepActivation(stepCtx, target, stepDef)
    if (r.settled) return true
    if (r.completed && drainCascade(stepCtx, listOf(target.stepOid))) return true
    settleIfComplete(ctx, target.nodeOid)
    ctx.persist()
    return true
}
