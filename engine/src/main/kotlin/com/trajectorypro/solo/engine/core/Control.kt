package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.store.ControlEventRow
import com.trajectorypro.solo.engine.store.StoreTx
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Port of core/control.ts (the four control passes, C.1.6-C.1.8, C.1.10) and of mission-control-db's
// dao/runtime-control.ts (the request transitions, C.1.2).
//
// v1 has no action client (ActionGateway's only implementation never dispatches), so every step
// row's `action_instance_id` is null: every branch the reference guards on `client &&
// row.actionInstanceId` (PAUSE / RESUME / STOP / ABORT commands, the capability cache, the
// unreachable-server waits and warnings) never applies, and no command is ever collected to send
// after commit. Those branches are not ported; each pass keeps the reference's order otherwise.

/** control.ts `TRANSITIONAL_STATUSES`: the statuses the control pass claims. */
internal val TRANSITIONAL_STATUSES = setOf("pausing", "resuming", "stopping", "aborting")

/** control.ts `MAX_CONTROL_PASS_ATTEMPTS`. */
internal const val MAX_CONTROL_PASS_ATTEMPTS = 3

/** transition.ts `STOP_ACTIVE_STEP_STATES`: what an orderly stop waits out. */
internal val STOP_ACTIVE_STEP_STATES = setOf(StepState.WAITING_ACTION, StepState.PAUSED, StepState.EXECUTING)

// ── request transitions (dao/runtime-control.ts) ──

/** A refused control request: `RUNTIME_NOT_FOUND` / `RUNTIME_INVALID_STATE` (`cannot <verb> from <status>`), … */
internal class ControlRejection(val code: String, override val message: String) : RuntimeException(message)

/** One `controlTransition` rule: the first whose [from] holds the current status wins. */
private data class ControlRule(val from: Set<String>, val to: String, val effect: String)

/** `requestTransition` (pause / resume): a guarded status flip that writes no control event. */
private fun requestTransition(tx: StoreTx, now: Long, id: String, from: Set<String>, to: String, verb: String) {
    val row = tx.instance(id) ?: throw ControlRejection("RUNTIME_NOT_FOUND", "RUNTIME_NOT_FOUND")
    if (row.status !in from) throw ControlRejection("RUNTIME_INVALID_STATE", "cannot $verb from ${row.status}")
    tx.updateInstance(row.copy(status = to, updatedAt = now))
}

internal fun requestPause(tx: StoreTx, now: Long, id: String) = requestTransition(tx, now, id, setOf(InstanceStatus.RUNNING), "pausing", "pause")
internal fun requestResume(tx: StoreTx, now: Long, id: String) = requestTransition(tx, now, id, setOf("paused"), "resuming", "resume")

/** The step a Pilot Stop was pressed on, recorded on the control event (Back/Stop spec 2026-11-11). */
internal data class StopStep(val stepOid: String, val stepName: String)

/**
 * `controlTransition` (stop / abort / skip cleanup): the status flip, the optional `cleanup_skip`
 * and the audit row in one transaction; a refusal writes nothing. Standalone has no user table:
 * [actor] is the operator's name when known (actor kind `user`, recorded as login and display
 * name), else the request is recorded as a `user` with no name (shown as `system`, like the
 * reference's nameless actor).
 */
private fun controlTransition(
    tx: StoreTx, now: Long, id: String, verb: String, label: String, rules: List<ControlRule>,
    actor: String?, skip: String?, reason: String?, step: StopStep? = null,
) {
    val cur = tx.instance(id) ?: throw ControlRejection("RUNTIME_NOT_FOUND", "RUNTIME_NOT_FOUND")
    val rule = rules.firstOrNull { cur.status in it.from }
        ?: throw ControlRejection("RUNTIME_INVALID_STATE", "cannot $label from ${cur.status}")
    tx.updateInstance(cur.copy(status = rule.to, updatedAt = now, cleanupSkip = skip ?: cur.cleanupSkip))
    tx.appendControlEvent(ControlEventRow(
        instanceId = id, verb = verb, effect = rule.effect, fromStatus = cur.status, toStatus = rule.to,
        actorKind = "user", actorLoginName = actor, actorDisplayName = actor,
        stepOid = step?.stepOid, stepName = step?.stepName, atMs = now, reason = reason,
    ))
}

internal fun requestStop(tx: StoreTx, now: Long, id: String, actor: String?, reason: String?, step: StopStep? = null) =
    controlTransition(tx, now, id, STOP, "stop", listOf(
        ControlRule(setOf(InstanceStatus.RUNNING, "paused", "pausing"), "stopping", "request"),
    ), actor, null, reason, step)

internal fun requestAbort(tx: StoreTx, now: Long, id: String, actor: String?, reason: String?) =
    controlTransition(tx, now, id, ABORT, "abort", listOf(
        ControlRule(setOf(InstanceStatus.QUEUED, InstanceStatus.RUNNING, "pausing", "paused", "resuming", "stopping"), "aborting", "request"),
        ControlRule(setOf("stopping_cleanup"), "aborting", "escalate"),
    ), actor, null, reason)

/** `requestSkipCleanup`: the only way to skip a running cleanup (a second Stop/Abort never is, U7). */
internal fun requestSkipCleanup(tx: StoreTx, now: Long, id: String, kind: String, actor: String?) =
    controlTransition(tx, now, id, kind, "skip cleanup", listOf(
        if (kind == STOP) ControlRule(setOf("stopping", "stopping_cleanup"), "stopping", "skip_cleanup")
        else ControlRule(setOf("aborting", "aborting_cleanup"), "aborting", "skip_cleanup"),
    ), actor, kind, null)

// ── the passes ──

/**
 * `runPausing` (C.1.6). Every WAITING_ACTION row is skipped by the reference's `!client` guard in
 * v1 (no action to PAUSE, nothing unknown to wait on), so the pass settles `paused` at once.
 */
internal fun runPausing(ctx: WorkflowContext): Boolean {
    val row = ctx.instanceRow()
    if (row.status == "pausing") ctx.tx.updateInstance(row.copy(status = "paused", updatedAt = ctx.now()))
    ctx.persist()
    return true
}

private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

/**
 * `drainDeferredWork`: replay every deferred failure through the real [failStep] (in order,
 * settleIfComplete after each), then drain every deferred routing oid. Returns true iff the
 * instance settled.
 */
private fun drainDeferredWork(ctx: WorkflowContext): Boolean {
    val failures = ctx.state.deferredFailures.mapNotNull { it as? JsonObject }
    ctx.updateState { copy(deferredFailures = JsonArray(emptyList())) }
    for (f in failures) {
        val oid = f.s("stepOid") ?: continue
        val row = ctx.row(oid) ?: continue // defensive
        val stepCtx = ctx.contextForNode(row.nodeOid)
        if (failStep(stepCtx, row, f.s("mode"), f.s("message"))) return true
        settleIfComplete(ctx.root, row.nodeOid)
    }
    val oids = ctx.state.deferredRouting
    ctx.updateState { copy(deferredRouting = emptyList()) }
    for (oid in oids) {
        val (owner, _) = ctx.findStep(oid) ?: continue
        if (drainCascade(owner, listOf(oid))) return true
        settleIfComplete(ctx.root, owner.spec.oid)
    }
    return false
}

/**
 * `runResuming` (C.1.6): every PAUSED row traces EXECUTING, has its `started_at` shifted forward by
 * how long it sat paused, and goes back to WAITING_ACTION due now (no RESUME to send in v1). Every
 * parked gate / property wait / repeating script is re-armed due now, so its first evaluation after
 * the resume is immediate. Status flips to running BEFORE the deferred work drains (a nested
 * uncaught failure must find `running` to settle from).
 */
internal fun runResuming(ctx: WorkflowContext) {
    val now = ctx.now()
    for (row in ctx.rows().filter { it.state == StepState.PAUSED }.sortedWith(compareBy({ it.createdAt }, { it.seq }))) {
        ctx.contextForNode(row.nodeOid).recordTrace(row.stepOid, TraceState.EXECUTING)
        val pausedAtMs = ctx.state.pausedAt[row.stepOid]
        val startedAt = if (pausedAtMs != null && row.startedAt != null) row.startedAt + maxOf(0L, now - pausedAtMs) else row.startedAt
        ctx.updateState { copy(pausedAt = pausedAt - row.stepOid) }
        if (isStepPausedScreen(row)) {
            // DIVERGENCE (Solo v1): the reference (control.ts:392-416) flips EVERY PAUSED row to
            // WAITING_ACTION due now. A step-level-paused screen (submit.ts:197-203 `pause` on a
            // WAITING_USER row) would then vanish from waitingSteps() and never be completable or
            // stoppable in v1 (no action server). A non-proxy row with no action instance goes back
            // to WAITING_USER, with no wake.
            ctx.updateRow(row.id) { copy(state = StepState.WAITING_USER, updatedAt = now, wakeAt = null, startedAt = startedAt) }
            continue
        }
        ctx.updateRow(row.id) { copy(state = StepState.WAITING_ACTION, updatedAt = now, wakeAt = now, startedAt = startedAt) }
        ctx.deps.wakeStored.set(true)
    }

    // Gates, property waits and repeating scripts never flip to PAUSED (their claims are
    // status-gated); resume re-arms each due now.
    for (row in ctx.rows()) {
        if (row.state != StepState.WAITING_GATE && row.state != StepState.WAITING_PROPERTIES && row.state != StepState.WAITING_SCRIPT) continue
        ctx.updateRow(row.id) { copy(wakeAt = now, updatedAt = now) }
        ctx.deps.wakeStored.set(true)
    }

    val inst = ctx.instanceRow()
    if (inst.status == "resuming") ctx.tx.updateInstance(inst.copy(status = InstanceStatus.RUNNING, updatedAt = now))

    drainDeferredWork(ctx)

    ctx.updateState {
        copy(pausingSince = null, pauseUndeliveredWarned = emptyList(), pauseUnreachableWarned = emptyList(), pauseRefused = emptyList())
    }
    ctx.persist()
}

/**
 * transition.ts `settleStoppedIfDrained`: once no row is WAITING_ACTION / PAUSED / EXECUTING the
 * halt is drained and handed to [afterHaltDrained]. Returns whether the halt finished (settled, or
 * handed over to the cleanup — the instance left 'stopping' either way).
 */
internal fun settleStoppedIfDrained(ctx: WorkflowContext): Boolean {
    if (ctx.root.rows().any { it.state in STOP_ACTIVE_STEP_STATES }) return false
    if (afterHaltDrained(ctx.root, STOP)) return true
    return ctx.instanceRow().status != "stopping"
}

/**
 * `runStopping` (C.1.7), repeated until drained. Returns whether the pass did observable work (a
 * resolution, a cancellation or a settle); a pass with nothing new reports false so the loop idles.
 */
internal fun runStopping(ctx: WorkflowContext): Boolean {
    var didWork = false
    val now = ctx.now()

    // 1. An already-deferred failure is resolved with no TRY/CATCH ("stop means no new logic").
    val deferred = ctx.state.deferredFailures.mapNotNull { it as? JsonObject }
    ctx.updateState { copy(deferredFailures = JsonArray(emptyList())) }
    for (f in deferred) {
        val oid = f.s("stepOid") ?: continue
        val row = ctx.row(oid) ?: continue
        val message = f.s("message")
        ctx.contextForNode(row.nodeOid).recordTrace(oid, TraceState.ERRORED, null, message)
        ctx.updateRow(row.id) { copy(state = StepState.ERRORED, error = message, completedAt = now, updatedAt = now, wakeAt = null) }
        didWork = true
    }

    // DIVERGENCE (Solo v1): the reference (control.ts:480-483, 529-541) cancels a parked WAIT ALL
    // only when the root has an OPERATOR_STOP row; without one the join is left EXECUTING and the
    // Stop stays 'stopping' forever (abort is its escape hatch). In v1 no live action can ever feed a
    // parked join once the stop drain has cancelled its other branches, so the drain always cancels
    // it (run 'stopped', wake_at cleared) and the run settles. A run must never hang on a phone.
    val cancelParkedJoins = true

    for (row in ctx.rows().sortedWith(compareBy({ it.createdAt }, { it.seq }))) {
        if (cancelParkedJoins && row.state == StepState.EXECUTING && row.actionInstanceId == null) {
            ctx.contextForNode(row.nodeOid).recordStepRun(row.stepOid, "stopped")
            ctx.updateRow(row.id) { copy(state = StepState.CANCELLED, wakeAt = null, updatedAt = now) }
            didWork = true
            continue
        }
        if (row.state == StepState.READY || row.state == StepState.WAITING_USER || row.state == StepState.WAITING_GATE ||
            row.state == StepState.WAITING_PROPERTIES || row.state == StepState.WAITING_SCRIPT
        ) {
            // A stopped active step ends its run here; a READY one never started.
            if (row.state != StepState.READY) ctx.contextForNode(row.nodeOid).recordStepRun(row.stepOid, "stopped")
            ctx.updateRow(row.id) { copy(state = StepState.CANCELLED, wakeAt = null, updatedAt = now) }
            didWork = true
            continue
        }
        if (row.state == StepState.WAITING_ACTION || row.state == StepState.PAUSED) {
            if (isStepPausedScreen(row)) {
                // DIVERGENCE (Solo v1): the reference (control.ts:592-640) only disposes of PAUSED /
                // WAITING_ACTION rows of ACTION PROXY / WORKFLOW PROXY type, so a step-level-paused
                // screen (submit.ts:197-203) keeps a Stop in 'stopping' forever. It is cancelled here
                // exactly like the WAITING_USER row it was (run 'stopped', wake_at cleared).
                ctx.contextForNode(row.nodeOid).recordStepRun(row.stepOid, "stopped")
                ctx.updateRow(row.id) { copy(state = StepState.CANCELLED, wakeAt = null, updatedAt = now) }
                didWork = true
                continue
            }
            if (row.stepType == StepType.ACTION_PROXY.wire && row.actionInstanceId == null) {
                // Never invoked: no live action anywhere — cancel it outright (wake_at kept, as in the reference).
                ctx.contextForNode(row.nodeOid).recordStepRun(row.stepOid, "stopped")
                ctx.updateRow(row.id) { copy(state = StepState.CANCELLED, updatedAt = now) }
                didWork = true
                continue
            }
            if (row.stepType == StepType.WORKFLOW_PROXY.wire && row.actionInstanceId == null) {
                // A proxy park whose child subtree has drained can never complete: cancel it.
                val childOid = (ctx.root.state.childActive[row.stepOid] as? JsonPrimitive)?.contentOrNull
                val childLive = childOid != null && ctx.rows().any { it.nodeOid == childOid && it.state in STOP_ACTIVE_STEP_STATES }
                if (!childLive) {
                    ctx.contextForNode(row.nodeOid).recordStepRun(row.stepOid, "stopped")
                    ctx.updateRow(row.id) { copy(state = StepState.CANCELLED, updatedAt = now) }
                    ctx.root.updateState { copy(childActive = childActive.without(row.stepOid)) }
                    didWork = true
                }
                continue
            }
            // A live action (STOP once per drain) — v1 has none.
        }
    }

    if (settleStoppedIfDrained(ctx)) didWork = true
    ctx.persist()
    return didWork
}

/**
 * A PAUSED / WAITING_ACTION row that is no proxy step and has no action instance: in v1 only a
 * screen paused by the step-level `pause` action (and, after a reference-style resume, re-parked).
 */
private fun isStepPausedScreen(row: com.trajectorypro.solo.engine.store.StepRow): Boolean =
    (row.state == StepState.PAUSED || row.state == StepState.WAITING_ACTION) && row.actionInstanceId == null &&
        row.stepType != StepType.ACTION_PROXY.wire && row.stepType != StepType.WORKFLOW_PROXY.wire

/** C4: the Stop cleanup that was running ends, escalated, before the abort halt. */
private fun endStopCleanupForAbort(ctx: WorkflowContext) {
    val oc = ctx.operatorCleanup!!
    ctx.recordTrace(null, TraceState.OPERATOR, null, "Operator Stop cleanup ended: escalated to Operator Abort")
    ctx.updateState { copy(activeCatches = activeCatches.without(oc.catchOid)) }
}

/** Today's per-row abort: ABORTED trace + row (an action's ABORT + DELETE would follow after commit). */
private fun abortRowNow(ctx: WorkflowContext, rowId: String, stepOid: String, nodeOid: String) {
    ctx.contextForNode(nodeOid).recordTrace(stepOid, TraceState.ABORTED)
    val now = ctx.now()
    ctx.updateRow(rowId) { copy(state = StepState.ABORTED, completedAt = now, updatedAt = now, wakeAt = null) }
}

/**
 * `beginConfirmedAbort` (§5.2, C11): READY rows are cancelled and every active row without a live
 * action is ABORTED now. In v1 no row has a live action, so nothing waits for confirmation and the
 * halt is drained in this same pass.
 */
private fun beginConfirmedAbort(ctx: WorkflowContext): Boolean {
    val root = ctx.root
    val prev = root.operatorCleanup
    if (prev?.kind == STOP && prev.phase == "cleanup") endStopCleanupForAbort(ctx)

    for (row in ctx.rows().sortedWith(compareBy({ it.createdAt }, { it.seq }))) {
        if (row.state == StepState.READY) {
            ctx.updateRow(row.id) { copy(state = StepState.CANCELLED, updatedAt = ctx.now()) }
            continue
        }
        if (row.state !in ACTIVE_ROW_STATES) continue
        abortRowNow(ctx, row.id, row.stepOid, row.nodeOid)
    }

    val opRow = operatorRowFor(root.spec, ABORT)!!
    val catchStep = root.spec.steps.firstOrNull { it.canonical() == StepType.CATCH.wire && it.catchId == opRow.catchId }
    root.operatorCleanup = OperatorCleanup(
        kind = ABORT, phase = "halting", catchOid = catchStep?.oid ?: "",
        haltStartedAt = isoMs(ctx.now()), cleanupStartedAt = null,
        inheritedHolds = emptyList(), inheritedUse = emptyMap(), abortPending = emptyList(),
        pendingAborts = prev?.pendingAborts ?: JsonArray(emptyList()),
    )
    afterHaltDrained(root, ABORT) // abortPending is always empty in v1
    ctx.persist()
    return true
}

/**
 * `continueConfirmedAbort`: rows that reached a terminal leave `abortPending`; once empty (or the
 * confirm limit passed) the rest are ABORTED and the cleanup starts. Reachable in v1 only from an
 * engine_state written elsewhere (v1's own halt never leaves a row pending).
 */
private fun continueConfirmedAbort(ctx: WorkflowContext): Boolean {
    val root = ctx.root
    val oc = root.operatorCleanup!!
    val byId = ctx.rows().associateBy { it.id }
    val pending = oc.abortPending.filter { id -> byId[id]?.let { it.state in ACTIVE_ROW_STATES } == true }
    val before = oc.abortPending.size
    root.operatorCleanup = oc.copy(abortPending = pending)
    val timedOut = ctx.now() - Instant.parse(oc.haltStartedAt).toEpochMilli() >= OPERATOR_ABORT_CONFIRM_TIMEOUT_MS
    if (pending.isNotEmpty() && !timedOut) {
        ctx.persist() // also rotates updated_at
        return pending.size != before
    }
    for (id in pending) byId[id]?.let { abortRowNow(ctx, it.id, it.stepOid, it.nodeOid) }
    root.operatorCleanup = root.operatorCleanup!!.copy(abortPending = emptyList())
    afterHaltDrained(root, ABORT)
    ctx.persist()
    return true
}

/**
 * `runAborting` (C.1.8). With a root OPERATOR_ABORT row on a started runtime the abort is a
 * confirmed halt followed by the cleanup network; otherwise one pass: READY cancelled, every active
 * row ABORTED, settle `aborted` from `aborting`. [skip] is the row's `cleanup_skip`.
 */
internal fun runAborting(ctx: WorkflowContext, skip: String?): Boolean {
    val rows = ctx.rows().sortedWith(compareBy({ it.createdAt }, { it.seq }))
    val oc = ctx.operatorCleanup
    if (oc?.kind == ABORT && oc.phase == "halting" && skip != ABORT) return continueConfirmedAbort(ctx)
    if (wantsConfirmedAbort(ctx.root, skip, rows.isNotEmpty())) return beginConfirmedAbort(ctx)
    // C4: Abort while a Stop cleanup runs, with no OPERATOR_ABORT row — the stop cleanup ends here.
    if (oc?.kind == STOP && oc.phase == "cleanup") endStopCleanupForAbort(ctx)

    for (row in rows) {
        if (row.state == StepState.READY) {
            ctx.updateRow(row.id) { copy(state = StepState.CANCELLED, updatedAt = ctx.now()) }
            continue
        }
        if (row.state !in ACTIVE_ROW_STATES) continue // already terminal — untouched
        abortRowNow(ctx, row.id, row.stepOid, row.nodeOid)
    }

    // C4 "Abort now (skip cleanup)" while the Operator Abort cleanup ran.
    if (oc?.kind == ABORT && oc.phase == "cleanup" && skip == ABORT) {
        ctx.recordTrace(null, TraceState.OPERATOR, null, "Operator Abort cleanup ended: skipped by operator")
        ctx.updateState { copy(activeCatches = activeCatches.without(oc.catchOid)) }
    }

    settleTerminal(ctx, InstanceStatus.ABORTED, InstanceStatus.ABORTED, from = "aborting")
    ctx.persist()
    return true
}

/**
 * The dispatch of one claimed transitional instance (`runControlPass`'s transaction body). Resets
 * `controlPassAttempts` (sticks only if the pass succeeds — a throw rolls it back). Returns whether
 * the pass did observable work.
 */
internal fun runControlPassOn(ctx: WorkflowContext): Boolean {
    ctx.updateState { copy(controlPassAttempts = 0) }
    val row = ctx.instanceRow()
    return when (row.status) {
        "pausing" -> runPausing(ctx)
        "resuming" -> { runResuming(ctx); true }
        "stopping" -> runStopping(ctx)
        "aborting" -> runAborting(ctx, row.cleanupSkip)
        else -> false
    }
}
