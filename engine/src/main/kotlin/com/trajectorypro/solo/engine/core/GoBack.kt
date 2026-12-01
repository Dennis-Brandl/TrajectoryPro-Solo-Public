package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.store.StoreTx
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

// Port of core/go-back.ts (C.7.2), the Pilot Stop route of api/app.ts (C.7.3) and
// core/force-complete.ts (spec 2026-10-13 §5.1). Standalone has no assignments, claims or roles:
// the reference's claimant checks (NOT_CLAIMANT) and the after-commit re-claim of the reopened
// screen do not exist here, and a step row is addressed by its id directly.

/** go-back.ts `offersBack`: a screen with the fixed bar and Back switched on (legacy steps never offer Back). */
internal fun offersBack(def: MasterWorkflowStep?): Boolean =
    def != null && isScreenType(def.canonical()) && def.buttonBar?.format == "fixed" && def.allowBack == true

/**
 * go-back.ts `goBack` (inside the caller's transaction, the instance lock held): set the waiting
 * screen T aside (its run `went_back`, trace OPERATOR on T), reset the screen S the cascade carried
 * to it (keeping S's own back target), prefill S with its last submit, supersede S's signatures and
 * reopen S. Returns S's oid.
 */
internal fun goBackCore(tx: StoreTx, deps: EngineDeps, instanceId: String, stepRowId: String, actor: String?): String {
    val row = tx.instance(instanceId)
    if (row == null || row.status != InstanceStatus.RUNNING) {
        throw SubmitRejection("NOT_RUNNING", "workflow_instance $instanceId is not running")
    }
    val target = tx.steps(instanceId).firstOrNull { it.id == stepRowId }
        ?: throw SubmitRejection("STEP_NOT_FOUND", "step row $stepRowId not found on workflow_instance $instanceId")
    if (target.state != StepState.WAITING_USER) {
        throw SubmitRejection("STEP_NOT_WAITING", "step ${target.stepOid} is not waiting for an operator")
    }

    val context = WorkflowContext.open(tx, row, deps)
    val stepCtx = context.contextForNode(target.nodeOid)
    val tOid = target.stepOid
    val tDef = stepCtx.stepDef(tOid)
    // backFrom also carries entries for automated steps — the target must itself be a screen.
    val sOid = (stepCtx.state.backFrom[tOid] as? JsonPrimitive)?.contentOrNull
    val sDef = sOid?.let { stepCtx.stepDef(it) }
    val sRow = sOid?.let { context.row(it) }
    if (!offersBack(tDef) || sOid == null || sDef == null || !isScreenType(sDef.canonical()) || sRow?.state != StepState.COMPLETED) {
        throw SubmitRejection("BACK_NOT_ALLOWED", "step $tOid does not allow Back")
    }

    // 1. T is set aside; its run is the operator's, recorded 'went_back'.
    context.root.stepRunActor = StepRunActor(tOid, actor)
    resetStepIfExists(stepCtx, tOid, "went_back")
    stepCtx.recordTrace(tOid, TraceState.OPERATOR, null, "went back to «${sDef.localId.ifEmpty { sOid }}» [by ${actor ?: "operator"}]")

    // 2. S is reset but keeps its own back target, and reopens prefilled with its last submit.
    val keep = stepCtx.state.backFrom[sOid]
    val prefill = stepCtx.state.lastFormValues[sOid] ?: JsonObject(emptyMap())
    resetStepIfExists(stepCtx, sOid)
    stepCtx.updateState {
        copy(backFrom = if (keep != null) backFrom.with(sOid, keep) else backFrom, backPrefill = backPrefill.with(sOid, prefill))
    }
    tx.supersedeSignatures(instanceId, sOid, deps.now())

    // 3. Reopen S.
    activateAndCascade(stepCtx, sOid, tOid)
    context.persist()
    return sOid
}

/**
 * api/app.ts `POST /api/assignments/:id/stop` (C.7.3), minus the claim check: the instance must be
 * exactly `running`, the step row `WAITING_USER`, and its fixed bar must allow Stop; then
 * `requestStop` with the step recorded on the control event.
 */
internal fun stopFromStepCore(tx: StoreTx, now: Long, instanceId: String, stepRowId: String, actor: String?, reason: String?) {
    val inst = tx.instance(instanceId) ?: throw ControlRejection("RUNTIME_NOT_FOUND", "RUNTIME_NOT_FOUND")
    if (inst.status != InstanceStatus.RUNNING) throw SubmitRejection("NOT_RUNNING", "workflow_instance $instanceId is not running")
    val step = tx.steps(instanceId).firstOrNull { it.id == stepRowId }
        ?: throw SubmitRejection("STEP_NOT_FOUND", "step row $stepRowId not found on workflow_instance $instanceId")
    if (step.state != StepState.WAITING_USER) throw SubmitRejection("STEP_NOT_WAITING", "step ${step.stepOid} is not waiting for an operator")
    val spec = com.trajectorypro.solo.engine.spec.SpecJson.parseElement(inst.specJson)
    val def = findSpecByOid(spec, step.nodeOid)?.steps?.firstOrNull { it.oid == step.stepOid }
    if (def == null || def.buttonBar?.format != "fixed" || def.allowStop != true) {
        throw SubmitRejection("STOP_NOT_ALLOWED", "step ${step.stepOid} does not allow Stop")
    }
    requestStop(tx, now, instanceId, actor, reason, StopStep(step.stepOid, def.localId.ifEmpty { step.stepOid }))
}

// ── force-complete.ts ──

private fun refuseUnlessRunning(status: String) {
    if (status == "paused" || status == "pausing") throw SubmitRejection("INSTANCE_PAUSED", "Resume the workflow first")
    if (!InstanceStatus.isRunningLike(status)) throw SubmitRejection("RUNTIME_INVALID_STATE", "runtime workflow is $status")
}

/** The status check before the instance lock is taken (checked again under it). */
internal fun forceCompletePrecheck(tx: StoreTx, instanceId: String) {
    val head = tx.instance(instanceId) ?: throw SubmitRejection("RUNTIME_NOT_FOUND", "runtime workflow not found")
    refuseUnlessRunning(head.status)
}

/**
 * force-complete.ts `forceCompleteStep`'s transaction body: the step must still be WAITING_GATE /
 * WAITING_SCRIPT under the lock (whoever loses a race with the timer gets ALREADY_COMPLETED);
 * trace `OPERATOR` `Forced complete[: <reason>] [by <actor>]`, credit the run to the operator, then
 * the same open path a TRUE evaluation takes. Returns the summary.
 */
internal fun forceCompleteCore(
    tx: StoreTx, deps: EngineDeps, instanceId: String, stepRowId: String, reason: String?, actor: String?, fromPilot: Boolean,
): String {
    val wfRow = tx.instance(instanceId) ?: throw SubmitRejection("RUNTIME_NOT_FOUND", "runtime workflow not found")
    refuseUnlessRunning(wfRow.status)
    val row = tx.steps(instanceId).firstOrNull { it.id == stepRowId }
        ?: throw SubmitRejection("STEP_NOT_FOUND", "step not found on this runtime workflow")
    val waitingScript = row.state == StepState.WAITING_SCRIPT
    if (row.state != StepState.WAITING_GATE && !waitingScript) throw SubmitRejection("ALREADY_COMPLETED", "This step is no longer waiting")
    val context = WorkflowContext.open(tx, wfRow, deps)
    val stepDef = context.findStep(row.stepOid)?.second
        ?: throw SubmitRejection("STEP_NOT_FOUND", "step not found in this runtime workflow's recipe")
    // §5.1: the Pilot may continue timed gates and repeating scripts, never a condition gate.
    if (!waitingScript && fromPilot && gateMode(stepDef) == GateMode.CONDITION) {
        throw SubmitRejection("NOT_FORCEABLE", "Only timed gates can be continued from the Pilot")
    }
    val armed = context.root.state.armedGates[row.stepOid] as? JsonObject
    if (!waitingScript && (armed?.get("open") as? JsonPrimitive)?.booleanOrNull == true) {
        throw SubmitRejection("ALREADY_OPEN", "The gate is already open — it is waiting for the action it controls to finish")
    }
    val stepCtx = context.contextForNode(row.nodeOid)
    val why = reason?.let { JsValues.trim(it) }?.takeIf { it.isNotEmpty() }
    val summary = "Forced complete${if (why != null) ": $why" else ""}"
    stepCtx.recordTrace(row.stepOid, TraceState.OPERATOR, null, "$summary [by ${actor ?: "operator"}]")
    // Spec 2026-10-27 §6.3: the operator is who performed this run.
    context.root.stepRunActor = StepRunActor(row.stepOid, actor)
    if (waitingScript) {
        completeRepeatingScript(context, stepCtx, row, stepDef, pendingOutputs(context.root.state.scriptRuns[row.stepOid] as? JsonObject))
    } else {
        openGateOnClaim(context, stepCtx, row)
    }
    return summary
}

