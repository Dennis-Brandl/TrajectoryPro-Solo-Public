package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.store.StoreTx
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Port of core/submit.ts `submitUserAction` / `submitCore` (C.4.3 "Submission").

data class UserAction(
    val action: String /* submit|button_press|yes|no|fail|pause|resume */,
    /** null = not given (reference `form_values` absent); `{}` = given but empty. */
    val formValues: Map<String, JsonElement>? = null,
    val buttonOutput: String? = null,
    val failureMode: String? = null,
    val error: String? = null,
)

/**
 * Result of every operator entry point on [MissionEngine] (submit, back, stopFromStep,
 * forceComplete, pause / resume / stop / abort / skipCleanup). Rejection codes:
 * - [INSTANCE_BUSY]: another unit of work holds the instance right now (submit, back,
 *   forceComplete take the lock with `tryLock`). Nothing was written; the run may well be running.
 *   Retry after a short wait. Control requests (pause, resume, stop, abort, skipCleanup,
 *   stopFromStep) wait for the lock instead and never return it.
 * - `NOT_RUNNING`: the instance is missing or truly not in a status that accepts the request
 *   (e.g. terminal, `stopping`; Back needs exactly `running`).
 * - `STEP_NOT_FOUND` / `STEP_NOT_WAITING`: no such step row, or it is not waiting for an operator
 *   (also: a stale activation token on submit).
 * - [SignatureCodes] (submit): `SIGNATURE_REQUIRED` and the [SignatureVerifier]'s refusal codes.
 * - `BACK_NOT_ALLOWED`, `STOP_NOT_ALLOWED`, and force-complete's `RUNTIME_NOT_FOUND`,
 *   `INSTANCE_PAUSED`, `RUNTIME_INVALID_STATE`, `ALREADY_COMPLETED`, `NOT_FORCEABLE`, `ALREADY_OPEN`.
 * - Control requests: `RUNTIME_NOT_FOUND`, `RUNTIME_INVALID_STATE` (`cannot <verb> from <status>`).
 * - [ENGINE_ERROR]: any other [Exception] (a store failure, a corrupt row, an engine bug). The
 *   transaction was rolled back, so nothing was written; the message is the exception's.
 */
sealed interface SubmitOutcome {
    object Accepted : SubmitOutcome
    data class Rejected(val code: String, val message: String) : SubmitOutcome
}

/** [SubmitOutcome.Rejected] code: the instance lock is held by another unit of work (retry). */
const val INSTANCE_BUSY = "INSTANCE_BUSY"

/**
 * [SubmitOutcome.Rejected] code (Solo addition, Plan 5): an operator entry point threw an [Exception] that is not a
 * rejection. Its transaction rolled back (nothing written); `message` is the exception's message, else its class
 * name. An [Error] is never mapped: it propagates.
 */
const val ENGINE_ERROR = "ENGINE_ERROR"

/**
 * Thrown inside the submit transaction to roll it back and surface as [SubmitOutcome.Rejected].
 * `NOT_RUNNING` is the reference's EngineError code; for the reference's two PLAIN errors
 * (`Step <oid> not found`, `Step <oid> is not EXECUTING`) Solo adds the codes `STEP_NOT_FOUND`
 * and `STEP_NOT_WAITING` and keeps the messages verbatim.
 */
internal class SubmitRejection(val code: String, override val message: String) : RuntimeException(message)

/** [MissionEngine.submit]'s activation guard: the step row (and/or its `started_at`) the operator answered. */
internal data class ActivationToken(val stepRowId: String?, val startedAt: Long?) {
    companion object {
        fun of(stepRowId: String?, startedAt: Long?): ActivationToken? =
            if (stepRowId == null && startedAt == null) null else ActivationToken(stepRowId, startedAt)
    }
}

/** Statuses in which a user-step completion is accepted but its routing is held for resume. */
private val HOLD_ROUTING_STATUSES = setOf("paused", "pausing", "resuming")

/**
 * submit.ts `submitCore`, inside the caller's transaction (the caller holds the instance lock).
 * [actionIndex] null = the reference's `'auto'` (post-increment `engine_state.userActionCounter`).
 */
internal fun submitCore(
    tx: StoreTx, deps: EngineDeps, instanceId: String, stepOid: String, submitted: UserAction, actionIndex: Int?,
    actor: String? = null, signature: VerifiedSignature? = null, expected: ActivationToken? = null,
) {
    var action = submitted
    val row = tx.instance(instanceId)
    // A paused (or pausing/resuming) instance still accepts a completion; its routing is deferred.
    val holdRouting = row != null && row.status in HOLD_ROUTING_STATUSES && action.action != "fail"
    if (row == null || !(InstanceStatus.isRunningLike(row.status) || holdRouting)) {
        throw SubmitRejection("NOT_RUNNING", "workflow_instance $instanceId is not running")
    }
    val context = WorkflowContext.open(tx, row, deps)

    val idx: Int = actionIndex ?: context.state.userActionCounter.also { n ->
        context.updateState { copy(userActionCounter = n + 1) }
    }

    val target = context.row(stepOid) ?: throw SubmitRejection("STEP_NOT_FOUND", "Step $stepOid not found")
    if (expected != null &&
        ((expected.stepRowId != null && expected.stepRowId != target.id) || (expected.startedAt != null && expected.startedAt != target.startedAt))
    ) {
        throw SubmitRejection("STEP_NOT_WAITING", "Step $stepOid was re-activated since it was shown; reload it")
    }

    // No operator claim guard: standalone has no assignments (one operator).

    val stepCtx = context.contextForNode(target.nodeOid)
    val stepDef = stepCtx.stepDef(stepOid) ?: throw SubmitRejection("STEP_NOT_FOUND", "Step $stepOid not found")
    val stepType = stepDef.canonical()

    // E-signature gate, re-checked here under the lock (the submit pre-check ran unlocked), then the
    // signed audit row, atomic with the completion it authorises (spec D6; ESignature.kt).
    requireSignatureFor(stepDef, action, target, signature)
    if (signature != null && signatureRequirement(stepDef, action) != null) {
        action = recordSignature(context, stepCtx, row, target, stepDef, signature, action)
    }

    // Pause/resume short-circuit (checked BEFORE the "must be parked" guard, as the reference does).
    if (action.action == "pause") {
        if (target.state == StepState.WAITING_USER || target.state == StepState.WAITING_ACTION) {
            stepCtx.recordTrace(target.stepOid, TraceState.PAUSED)
            context.updateRow(target.id) { copy(state = StepState.PAUSED, updatedAt = context.now()) }
            context.persist()
        }
        return
    }
    if (action.action == "resume") {
        if (target.state == StepState.PAUSED) {
            val isChildParked = stepCtx.state.childActive[stepOid] != null
            val restored = if (stepType == StepType.ACTION_PROXY.wire || isChildParked) StepState.WAITING_ACTION else StepState.WAITING_USER
            stepCtx.recordTrace(target.stepOid, TraceState.EXECUTING)
            context.updateRow(target.id) { copy(state = restored, updatedAt = context.now()) }
            context.persist()
        }
        return
    }

    if (target.state != StepState.WAITING_USER && target.state != StepState.WAITING_ACTION) {
        throw SubmitRejection("STEP_NOT_WAITING", "Step $stepOid is not EXECUTING")
    }
    // A WORKFLOW PROXY parked on its child is not itself actionable.
    if (stepCtx.state.childActive[stepOid] != null) {
        throw SubmitRejection("STEP_NOT_WAITING", "Step $stepOid is not EXECUTING")
    }

    // Spec 2026-10-27 §6.3: the operator who submitted performed this step (the reference credits
    // the claimant; standalone credits the operator name the caller passes, when it knows one).
    if (actor != null) context.root.stepRunActor = StepRunActor(target.stepOid, actor)
    action.formValues?.let { context.root.stepRunForm = StepRunForm(target.stepOid, it) }

    if (action.action == "fail") {
        if (failStep(stepCtx, target, action.failureMode ?: "ERROR", action.error, idx)) return
        settleIfComplete(context, target.nodeOid)
        context.persist()
        return
    }

    val routing = handleUserAction(stepDef, action, stepCtx.props)

    // Fixed button row: remember a screen's submitted values; a submit consumes any Back prefill.
    if (isScreenType(stepType)) {
        stepCtx.updateState {
            copy(
                lastFormValues = lastFormValues.with(stepOid, JsonObject(LinkedHashMap(action.formValues ?: emptyMap()))),
                backPrefill = backPrefill.without(stepOid),
            )
        }
    }

    // Snapshot output parameters (reference engine.ts:219-246) — only when a snapshot exists.
    (stepCtx.state.stepSnapshots[stepOid] as? JsonObject)?.let { snapshot ->
        val outputs = LinkedHashMap<String, JsonElement>()
        (snapshot["outputParameters"] as? JsonObject)?.let { outputs.putAll(it) }
        for (spec in stepDef.outputParameterSpecifications ?: emptyList()) {
            val key = spec.target ?: spec.id
            stepCtx.props.get(key)?.let { outputs[key] = JsonPrimitive(it) }
        }
        if (action.formValues != null) {
            for (el in getFormElements(stepDef)) {
                val op = el.outputParameter
                if (op.isNullOrEmpty()) continue
                val outSpec = stepDef.outputParameterSpecifications?.firstOrNull { it.id == op }
                val key = outSpec?.target ?: op
                stepCtx.props.get(key)?.let { outputs[key] = JsonPrimitive(it) }
            }
        }
        val updated = JsonObject(LinkedHashMap(snapshot).apply { put("outputParameters", JsonObject(outputs)) })
        stepCtx.updateState { copy(stepSnapshots = stepSnapshots.with(stepOid, updated)) }
    }

    // Store routing BEFORE completing so the cascade's routing pass sees this step's decision.
    if (!routing.conditionValue.isNullOrEmpty() || !routing.connectionId.isNullOrEmpty()) {
        stepCtx.updateState { copy(routingContext = routingContext.with(stepOid, routing.toJson())) }
    }

    if (finishStep(stepCtx, target, idx)) return

    if (holdRouting) {
        if (stepOid !in context.root.state.deferredRouting) {
            context.root.updateState { copy(deferredRouting = deferredRouting + stepOid) }
        }
        context.persist()
        return
    }

    if (drainCascade(stepCtx, listOf(stepOid))) return
    settleIfComplete(context, target.nodeOid)
    context.persist()
}
