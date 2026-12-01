package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.spec.TrySpecification
import com.trajectorypro.solo.engine.store.StepRow
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Port of the TRY / CATCH / RETURN half of core/transition.ts (C.4.9): failStep (two-tier TRY
// lookup, CATCH_REENTRY, release_on_catch, the uncaught tail), the CATCH activation
// (step-handlers.ts activateCatchStep), dispatchReturn and its five command handlers,
// cleanupCatchNetwork, resetStepIfExists, clearStepScopedState and tearDownActiveChild.
// "Idle" means the row is DELETED (lazy materialization): a step with no row is IDLE.

private val ISO_MS: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

/** `Date.prototype.toISOString()` for an epoch-ms instant. */
internal fun isoMs(ms: Long): String = ISO_MS.format(Instant.ofEpochMilli(ms))

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

/** Rows in insertion order (the reference's unordered selects return heap order in practice). */
private fun List<StepRow>.inInsertionOrder() = sortedWith(compareBy<StepRow>({ it.createdAt }, { it.seq }))

// ── catch networks ──

/** catch-network.ts `partitionCatchNetworks` over CANONICAL step types: catch_id -> network oids (RETURN-gated). */
internal fun catchNetworks(ctx: WorkflowContext): Map<String, Set<String>> {
    val out = HashMap<String, MutableList<String>>()
    for (c in ctx.spec.connections) out.getOrPut(c.fromStepId) { ArrayList() }.add(c.toStepId)
    val typeOf = ctx.spec.steps.associate { it.oid to it.canonical() }
    val networks = LinkedHashMap<String, Set<String>>()
    for (step in ctx.spec.steps) {
        val cid = step.catchId
        if (step.canonical() != StepType.CATCH.wire || cid.isNullOrEmpty()) continue
        val visited = LinkedHashSet<String>()
        val queue = ArrayDeque(listOf(step.oid))
        var hasReturn = false
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!visited.add(cur)) continue
            if (typeOf[cur] == StepType.RETURN.wire) hasReturn = true
            for (n in out[cur] ?: emptyList()) if (n !in visited) queue.add(n)
        }
        if (hasReturn) networks[cid] = visited
    }
    return networks
}

/** Reference engine.ts:306 `findCatchByCatchId`. */
private fun findCatchByCatchId(ctx: WorkflowContext, catchId: String): MasterWorkflowStep? =
    ctx.spec.steps.firstOrNull { it.canonical() == StepType.CATCH.wire && it.catchId == catchId }

/** Reference engine.ts:319 `findActiveCatchForReturn`: the active CATCH (its oid) whose network holds this RETURN. */
private fun findActiveCatchForReturn(ctx: WorkflowContext, returnOid: String): String? {
    for ((catchId, net) in catchNetworks(ctx)) {
        if (returnOid !in net) continue
        val catchStep = findCatchByCatchId(ctx, catchId)
        if (catchStep != null && ctx.state.activeCatches[catchStep.oid] != null) return catchStep.oid
    }
    return null
}

/** step-handlers.ts `activateCatchStep`: write the trigger info to the CATCH's declared output targets. */
internal fun activateCatchStep(ctx: WorkflowContext, target: StepRow, stepDef: MasterWorkflowStep) {
    val c = ctx.state.activeCatches[target.stepOid] as? JsonObject ?: return
    for (out in stepDef.outputParameterSpecifications ?: emptyList()) {
        val value = when (out.id) {
            "Message" -> c.text("error_message") ?: ""
            "Reason" -> c.text("trigger_reason") ?: ""
            "Step" -> c.text("trigger_step_name") ?: ""
            "StepID" -> c.text("trigger_step_oid") ?: ""
            else -> null
        } ?: continue
        val tgt = out.target
        if (tgt.isNullOrEmpty()) continue
        ctx.props.set(tgt, value)
    }
}

// ── failStep (C.4.9) ──

/**
 * transition.ts `failStep`: a submitted `fail` or an engine-originated failure. A matching TRY
 * (the step's own row, then the owning spec's workflow-level row) whose CATCH is not already
 * active idles the trigger and activates the catch network; an active CATCH is CATCH_REENTRY
 * (abort); otherwise the failure is uncaught (root: errored). [nothingHeld]: the step failed
 * before acquiring anything, so its releases must not run. Returns true iff the instance settled.
 */
internal fun failStep(
    ctx: WorkflowContext, target: StepRow, mode: String?, error: String?,
    actionIndex: Int? = null, nothingHeld: Boolean = false,
): Boolean {
    val stepOid = target.stepOid
    val stepDef = ctx.stepDef(stepOid)
    ctx.updateState { copy(resolvedAmounts = resolvedAmounts.without(stepOid)) }
    teardownGateScriptState(ctx, stepOid) // gate spec §5.3.4 + repeating-script state

    // Spec 2026-11-06 C6: while an Operator cleanup runs, only the step-level row is consulted.
    val inCleanup = isCleanupActive(ctx.root)
    var matching: TrySpecification? = null
    var catchStep: MasterWorkflowStep? = null
    if (mode != null) {
        for (candidate in listOf(
            stepDef?.trySpecifications?.firstOrNull { it.mode == mode },
            if (inCleanup) null else ctx.spec.trySpecifications?.firstOrNull { it.mode == mode },
        )) {
            if (candidate == null) continue
            val cs = findCatchByCatchId(ctx, candidate.catchId) ?: continue
            matching = candidate; catchStep = cs
            break
        }
    }

    if (mode != null && stepDef != null && matching != null && catchStep != null) {
        if (ctx.state.activeCatches[catchStep.oid] != null) {
            val reason = "CATCH_REENTRY on ${matching.catchId}"
            ctx.recordTrace(stepOid, TraceState.ERRORED, actionIndex, reason)
            ctx.updateRow(target.id) { copy(state = StepState.ERRORED, error = reason, completedAt = ctx.now(), updatedAt = ctx.now(), wakeAt = null) }
            ctx.root.persist()
            if (inCleanup) {
                // C6 / U3: a re-entry inside the cleanup ends the cleanup — never 'aborted'.
                endOperatorCleanup(ctx.root, CleanupEnd.Failure(reason))
                return true
            }
            settleTerminal(ctx.root, InstanceStatus.ABORTED, InstanceStatus.ABORTED)
            return true
        }

        ctx.updateState {
            copy(activeCatches = activeCatches.with(catchStep.oid, JsonObject(linkedMapOf(
                "catch_oid" to JsonPrimitive(catchStep.oid),
                "trigger_step_oid" to JsonPrimitive(stepOid),
                "trigger_step_name" to JsonPrimitive(stepDef.localId),
                "trigger_reason" to JsonPrimitive(mode),
                "error_message" to error.json(),
                "activated_at" to JsonPrimitive(isoMs(ctx.now())),
            ))))
        }

        if (nothingHeld) {
            ctx.updateState { copy(releasedOnCatch = releasedOnCatch.with(stepOid, JsonPrimitive(true))) }
        } else if (matching.releaseOnCatch != false && !stepDef.resourceCommandSpecifications.isNullOrEmpty()) {
            val errors = releaseResourceCompletionCommands(ctx, stepOid, stepDef.resourceCommandSpecifications)
            recordReleaseErrors(ctx, stepOid, errors)
            ctx.updateState { copy(releasedOnCatch = releasedOnCatch.with(stepOid, JsonPrimitive(true))) }
            if (resumeGrantedSteps(ctx).settled) return true
        }

        // Caught: the run ends as `caught`, the trigger is idled (IDLE with after_action), never ERRORED.
        ctx.recordStepRun(stepOid, "caught", error)
        ctx.recordTrace(stepOid, TraceState.IDLE, actionIndex)
        ctx.tx.deleteStep(target.id)
        ctx.updateState { copy(blockedOnResources = blockedOnResources.without(stepOid)) }
        return activateAndCascade(ctx, catchStep.oid, stepOid)
    }

    // Uncaught in THIS spec.
    ctx.recordTrace(stepOid, TraceState.ERRORED, actionIndex, error)
    ctx.updateRow(target.id) {
        copy(state = StepState.ERRORED, error = error, completedAt = ctx.now(), updatedAt = ctx.now(), wakeAt = null)
    }
    ctx.updateState { copy(blockedOnResources = blockedOnResources.without(stepOid)) }

    // Spec 2026-08-22 §3.1 step 3 (D3): inside a child, escalate — tear the child down and re-raise
    // as a failure of the parent's WORKFLOW PROXY step with the same mode.
    if (!ctx.isRoot && mode != null) {
        escalateChildFailure(ctx, stepDef, mode, error)?.let { return it }
        // No childActive link / proxy row (defensive): fall through to the dead-branch shape.
    }

    cancelWaitersOf(ctx, knownStepOids(ctx), flushWorkflow = false)
    if (!ctx.isRoot) return false
    ctx.persist()
    if (inCleanup) {
        // C6 / U3: an uncaught cleanup failure ends the cleanup; never 'errored'.
        endOperatorCleanup(ctx, CleanupEnd.Failure(error ?: mode ?: "failed"))
        return true
    }
    settleTerminal(ctx, InstanceStatus.ERRORED, InstanceStatus.ERRORED)
    return true
}

// ── step-scoped state ──

/** transition.ts `clearStepScopedState`: what a freshly-built engine starts with for [oids]. */
internal fun clearStepScopedState(ctx: WorkflowContext, oids: Collection<String>) {
    val set = oids.toSet()
    ctx.updateState {
        fun JsonObject.minus(keys: Set<String>) = if (keys.none { it in this }) this else JsonObject(filterKeys { it !in keys })
        copy(
            routingContext = routingContext.minus(set), stepSnapshots = stepSnapshots.minus(set), waitAll = waitAll.minus(set),
            blockedOnResources = blockedOnResources.minus(set), childActive = childActive.minus(set),
            releasedOnCatch = releasedOnCatch.minus(set), resolvedAmounts = resolvedAmounts.minus(set),
            armedGates = armedGates.minus(set), scriptRuns = scriptRuns.minus(set), activeCatches = activeCatches.minus(set),
        )
    }
    // Drop any armed-gate entry whose PREDECESSOR is in scope (map-only: its rows are already gone).
    for ((gateOid, entry) in ctx.state.armedGates.entries.toList()) {
        if ((entry as? JsonObject)?.text("predecessorOid") in set) ctx.updateState { copy(armedGates = armedGates.without(gateOid)) }
    }
}

/** transition.ts `tearDownActiveChild`: recursively drop the active child spawned from [parentStepOid]. */
internal fun tearDownActiveChild(ctx: WorkflowContext, parentStepOid: String) {
    val childOid = (ctx.state.childActive[parentStepOid] as? JsonPrimitive)?.contentOrNull ?: return
    val childRows = ctx.root.rows().filter { it.nodeOid == childOid }
    for (row in childRows) {
        tearDownActiveChild(ctx, row.stepOid)
        if (row.state in ACTIVE_ROW_STATES) ctx.root.recordStepRun(row.stepOid, "cancelled")
    }
    ctx.updateState { copy(childActive = childActive.without(parentStepOid)) }
    for (row in childRows) ctx.tx.deleteStep(row.id)
    ctx.updateState { copy(childProperties = childProperties.without(childOid)) }
    ctx.dropCachedView(childOid)
}

/**
 * transition.ts `resetStepIfExists` (GOTO / RETRY / Back): idle-trace + delete the row (no-op
 * without one), sweep a dying child subtree's waiters, and drop the step's per-step state.
 */
internal fun resetStepIfExists(ctx: WorkflowContext, oid: String, runResult: String = "cancelled") {
    val existing = ctx.row(oid) ?: return
    val dyingChild = (ctx.state.childActive[oid] as? JsonPrimitive)?.contentOrNull
    val dyingKnown = if (dyingChild != null) knownStepOidsUnder(ctx.root, dyingChild) else emptySet()
    tearDownActiveChild(ctx, oid)
    if (dyingKnown.isNotEmpty()) cancelWaitersOf(ctx.root, dyingKnown, flushWorkflow = true)
    if (existing.state in ACTIVE_ROW_STATES) ctx.recordStepRun(oid, runResult)
    ctx.recordTrace(oid, TraceState.IDLE)
    ctx.tx.deleteStep(existing.id)
    ctx.updateState {
        copy(
            routingContext = routingContext.without(oid), stepSnapshots = stepSnapshots.without(oid), waitAll = waitAll.without(oid),
            blockedOnResources = blockedOnResources.without(oid), releasedOnCatch = releasedOnCatch.without(oid),
            resolvedAmounts = resolvedAmounts.without(oid), backFrom = backFrom.without(oid), backPrefill = backPrefill.without(oid),
            armedGates = armedGates.without(oid), scriptRuns = scriptRuns.without(oid),
        )
    }
    for ((gateOid, entry) in ctx.state.armedGates.entries.toList()) {
        if ((entry as? JsonObject)?.text("predecessorOid") != oid) continue
        ctx.updateState { copy(armedGates = armedGates.without(gateOid)) }
        val gateRow = ctx.row(gateOid)
        if (gateRow != null && gateRow.state == StepState.WAITING_GATE) {
            ctx.recordStepRun(gateOid, "cancelled")
            ctx.updateRow(gateRow.id) { copy(state = StepState.CANCELLED, wakeAt = null, updatedAt = ctx.now()) }
        }
    }
}

// ── RETURN (C.4.9 "RETURN dispatch") ──

/** transition.ts `cleanupCatchNetwork`: idle every row of the catch's network. */
private fun cleanupCatchNetwork(ctx: WorkflowContext, catchOid: String) {
    val cid = ctx.stepDef(catchOid)?.catchId
    if (cid.isNullOrEmpty()) return
    val net = catchNetworks(ctx)[cid]
    if (net.isNullOrEmpty()) return
    for (row in ctx.rows().filter { it.stepOid in net }.inInsertionOrder()) {
        if (row.state in ACTIVE_ROW_STATES) ctx.recordStepRun(row.stepOid, "cancelled")
        ctx.recordTrace(row.stepOid, TraceState.IDLE)
        ctx.tx.deleteStep(row.id)
    }
}

/** transition.ts `returnAbandon`: idle every ACTIVE row of this spec, cancel READY rows, drop waiters. */
private fun returnAbandon(ctx: WorkflowContext) {
    val rows = ctx.rows().filter { it.nodeOid == ctx.spec.oid }.inInsertionOrder()
    val known = knownStepOids(ctx)
    for (row in rows) {
        if (row.state in ACTIVE_ROW_STATES) {
            tearDownActiveChild(ctx, row.stepOid)
            ctx.recordStepRun(row.stepOid, "cancelled")
            ctx.recordTrace(row.stepOid, TraceState.IDLE)
            ctx.tx.deleteStep(row.id)
        } else if (row.state == StepState.READY) {
            ctx.updateRow(row.id) { copy(state = StepState.CANCELLED, updatedAt = ctx.now()) }
        }
    }
    releaseAllInstanceResources(ctx, known)
}

/** transition.ts `returnRestart`: wipe this spec's rows and step state, then re-fire START. Returns settled. */
private fun returnRestart(ctx: WorkflowContext, mode: String): Boolean {
    val rows = ctx.rows().filter { it.nodeOid == ctx.spec.oid }.inInsertionOrder()
    val known = knownStepOids(ctx)
    for (row in rows) {
        tearDownActiveChild(ctx, row.stepOid)
        if (row.state in ACTIVE_ROW_STATES) ctx.recordStepRun(row.stepOid, "cancelled")
        ctx.recordTrace(row.stepOid, TraceState.IDLE)
    }
    for (row in rows) ctx.tx.deleteStep(row.id)
    clearStepScopedState(ctx, ctx.spec.steps.map { it.oid })
    releaseAllInstanceResources(ctx, known)
    if (mode == "CLEAN") ctx.props.initializeFromWorkflow(ctx.spec)
    val start = ctx.spec.steps.firstOrNull { it.canonical() == StepType.START.wire } ?: return false
    ctx.recordTrace(start.oid, TraceState.COMPLETED)
    return drainCascade(ctx, listOf(start.oid))
}

/** transition.ts `returnComplete`: force-complete the trigger and cascade its successors. */
private fun returnComplete(ctx: WorkflowContext, triggerOid: String?): Boolean {
    triggerOid ?: return false
    val triggerDef = ctx.stepDef(triggerOid) ?: return false
    ctx.recordTrace(triggerOid, TraceState.COMPLETED)
    val existing = ctx.row(triggerOid)
    val now = ctx.now()
    if (existing != null) {
        ctx.updateRow(existing.id) { copy(state = StepState.COMPLETED, completedAt = now, updatedAt = now, wakeAt = null) }
    } else {
        ctx.tx.upsertStep(StepRow(
            id = UUID.randomUUID().toString(), instanceId = ctx.id, stepOid = triggerOid,
            contextPath = contextPathOf(ctx.root.spec, ctx.spec.oid), state = StepState.COMPLETED,
            startedAt = null, wakeAt = null, stepParams = JsonObject(emptyMap()),
            nodeOid = ctx.spec.oid, stepType = triggerDef.canonical(), completedAt = now, createdAt = now, updatedAt = now,
        ))
    }
    return drainCascade(ctx, listOf(triggerOid))
}

/** transition.ts `errorReturnStep`: a malformed RETURN errors its own row (and, at the root, the instance). */
private fun errorReturnStep(ctx: WorkflowContext, target: StepRow, reason: String): Boolean {
    ctx.recordTrace(target.stepOid, TraceState.ERRORED, null, reason)
    ctx.updateRow(target.id) { copy(state = StepState.ERRORED, error = reason, completedAt = ctx.now(), updatedAt = ctx.now()) }
    if (!ctx.isRoot) return false
    ctx.persist()
    settleTerminal(ctx, InstanceStatus.ERRORED, InstanceStatus.ERRORED, cleanupEndReason = "step failed: $reason")
    return true
}

private val RETURN_COMMANDS = setOf("ABANDON", "RESTART", "GOTO", "RETRY", "COMPLETE")

/**
 * transition.ts `dispatchReturn`: owns the RETURN step's own terminal state. Returns true iff the
 * instance settled (ABANDON at the root, an invalid command, or a nested cascade's own settle).
 */
internal fun dispatchReturn(ctx: WorkflowContext, target: StepRow, stepDef: MasterWorkflowStep): Boolean {
    val rc = stepDef.returnConfig
    if (rc == null || rc.command.isEmpty() || rc.command !in RETURN_COMMANDS) {
        val reason = if (rc != null && rc.command.isNotEmpty()) "RETURN has unknown command '${rc.command}'" else "RETURN has no return_config"
        return errorReturnStep(ctx, target, reason)
    }
    if (rc.command == "GOTO" && (rc.gotoStepOid.isNullOrEmpty() || ctx.stepDef(rc.gotoStepOid) == null)) {
        return errorReturnStep(ctx, target, "RETURN GOTO target not found: '${rc.gotoStepOid ?: "none"}'")
    }

    ctx.recordTrace(target.stepOid, TraceState.COMPLETED)
    ctx.updateRow(target.id) { copy(state = StepState.COMPLETED, completedAt = ctx.now(), updatedAt = ctx.now()) }

    val catchOid = findActiveCatchForReturn(ctx, target.stepOid)
    val catchCtx = catchOid?.let { ctx.state.activeCatches[it] as? JsonObject }
    val triggerOid = catchCtx?.text("trigger_step_oid")

    // Spec 2026-11-06 C5: any RETURN in the Operator cleanup network ends the cleanup, whatever its
    // command — there is no main flow to go back to.
    if (catchOid != null && ctx.isRoot && isCleanupActive(ctx) && ctx.operatorCleanup?.catchOid == catchOid) {
        endOperatorCleanup(ctx, CleanupEnd.Return)
        return true
    }
    // §5.4: a RETURN of a CATCH nested inside the cleanup whose command would leave the cleanup
    // (ABANDON / RESTART act on the whole halted workflow; a GOTO may target a main-flow step) ends
    // the cleanup instead. A GOTO that stays inside, RETRY and COMPLETE work as usual.
    if (ctx.isRoot && isCleanupActive(ctx)) {
        val leaves = rc.command == "ABANDON" || rc.command == "RESTART" ||
            (rc.command == "GOTO" && rc.gotoStepOid !in cleanupAllowedOids(ctx))
        if (leaves) {
            if (catchOid != null) ctx.updateState { copy(activeCatches = activeCatches.without(catchOid)) }
            endOperatorCleanup(ctx, CleanupEnd.Return)
            return true
        }
    }

    val settled = when (rc.command) {
        "ABANDON" -> { returnAbandon(ctx); ctx.isRoot }
        "RESTART" -> returnRestart(ctx, rc.restartMode ?: "KEEP")
        "GOTO" -> {
            val goto = rc.gotoStepOid!!
            resetStepIfExists(ctx, goto)
            activateAndCascade(ctx, goto, target.stepOid)
        }
        "RETRY" -> if (triggerOid == null || ctx.stepDef(triggerOid) == null) false else {
            resetStepIfExists(ctx, triggerOid)
            activateAndCascade(ctx, triggerOid, target.stepOid)
        }
        else -> if (catchCtx == null) false else returnComplete(ctx, triggerOid) // COMPLETE
    }

    if (catchOid != null) {
        cleanupCatchNetwork(ctx, catchOid)
        ctx.updateState { copy(activeCatches = activeCatches.without(catchOid)) }
    }

    if (settled) {
        // ABANDON's own settle, or a no-op after a nested cascade already settled (first terminal wins).
        ctx.root.persist()
        settleTerminal(ctx.root, InstanceStatus.ABORTED, InstanceStatus.ABORTED)
        return true
    }
    return false
}
