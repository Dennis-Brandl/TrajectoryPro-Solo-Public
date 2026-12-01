package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.store.StepRow
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

// Port of core/gate.ts (evaluateGateOnClaim, openGateOnClaim, completeGate), the gate timing
// helpers of core/step-handlers.ts and transition.ts activateGateStep / armGateStep /
// completeWaitingStep (spec 2026-08-29 §5, spec 2026-10-13 §3, C.4.7, D.3.5).
//
// v1 scope: no Action-Property fetch (a gate with bindings is refused as "Needs v2" before it can
// start) and no action client, so an open armed gate's STOP always takes the reference's
// "no client" branch (a single WARNING, then wait for natural completion).

const val GATE_DEFAULT_CYCLE_SECONDS = 5.0

enum class GateMode { CONDITION, TIMER, CONDITION_OR_TIMER }

internal fun gateCycleSeconds(step: MasterWorkflowStep): Double {
    val c = step.gateConfig?.cycleSeconds
    return if (c != null && c >= 1) c else GATE_DEFAULT_CYCLE_SECONDS
}

/** Spec 2026-10-13 §3.1: absent or unknown = condition. */
internal fun gateMode(step: MasterWorkflowStep): GateMode = when (step.gateConfig?.mode) {
    "timer" -> GateMode.TIMER
    "condition_or_timer" -> GateMode.CONDITION_OR_TIMER
    else -> GateMode.CONDITION
}

/** started_at + delay_seconds for a timed gate; null for a condition gate or when either input is missing. */
internal fun gateDeadline(step: MasterWorkflowStep, startedAt: Long?): Long? {
    if (gateMode(step) == GateMode.CONDITION) return null
    val d = step.gateConfig?.delaySeconds
    if (d == null || startedAt == null) return null
    return startedAt + (d * 1000).toLong()
}

/** A timed gate whose deadline has passed, or that has no computable deadline (never a wake-now loop). */
internal fun gateExpired(step: MasterWorkflowStep, now: Long, startedAt: Long?): Boolean {
    if (gateMode(step) == GateMode.CONDITION) return false
    val deadline = gateDeadline(step, startedAt)
    return deadline == null || now >= deadline
}

/** Spec §3.4: a timer sleeps to its deadline; condition_or_timer re-checks on its cycle, never past the deadline. */
internal fun nextGateWake(step: MasterWorkflowStep, now: Long, startedAt: Long?): Long {
    val deadline = gateDeadline(step, startedAt)
    if (gateMode(step) == GateMode.TIMER) return deadline ?: now
    val cycle = now + (gateCycleSeconds(step) * 1000).toLong()
    return if (deadline != null && deadline < cycle) deadline else cycle
}

/** Bound gates fetch Action Properties before evaluating; a timer never runs its script, so never fetches. */
internal fun gateUsesBindings(step: MasterWorkflowStep): Boolean =
    gateMode(step) != GateMode.TIMER && !step.gateConfig?.actionPropertyBindings.isNullOrEmpty()

private val DURATION_UNITS = listOf("wk" to 604_800L, "d" to 86_400L, "h" to 3_600L, "min" to 60L, "s" to 1L)

/** D.3.4 `formatDuration`: every non-zero unit, largest first (`2 h 10 min 20 s`); 0 -> `0 s`. */
fun formatDuration(seconds: Double): String {
    var rest = Math.floor(seconds).toLong().coerceAtLeast(0)
    val parts = ArrayList<String>()
    for ((unit, size) in DURATION_UNITS) {
        val n = rest / size
        rest -= n * size
        if (n > 0) parts.add("$n $unit")
    }
    return if (parts.isEmpty()) "0 s" else parts.joinToString(" ")
}

// ── completeWaitingStep (transition.ts) ──

/**
 * transition.ts `completeWaitingStep`: complete a waiting step that finished its own work (an open
 * gate, a done repeating script): COMPLETED + cascade + settle-if-complete (the processReadyStep
 * tail). [ctx] is the root context, [stepCtx] the context that owns the step. Returns true iff the
 * instance settled.
 */
internal fun completeWaitingStep(ctx: WorkflowContext, stepCtx: WorkflowContext, target: StepRow, nodeOid: String): Boolean {
    if (finishStep(stepCtx, target)) return true
    if (drainCascade(stepCtx, listOf(target.stepOid))) return true
    settleIfComplete(ctx, nodeOid)
    ctx.persist()
    return false
}

// ── armed gates (engine_state.armedGates[gateOid] = {predecessorOid, open, stopSent}) ──

private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""

private fun armedEntry(ctx: WorkflowContext, gateOid: String): JsonObject? = ctx.root.state.armedGates[gateOid] as? JsonObject

private fun putArmed(ctx: WorkflowContext, gateOid: String, entry: JsonObject) =
    ctx.updateState { copy(armedGates = armedGates.with(gateOid, entry)) }

private fun JsonObject.withFlag(key: String, v: Boolean) = with(key, JsonPrimitive(v))

/**
 * transition.ts `armGateStep` (§5.3.1): materialize an armed gate's row at its predecessor's park.
 * Only called when the gate's `control_previous_action` is explicitly true. WAITING_GATE,
 * `wake_at = now`, EXECUTING trace, armedGates pairing. A TERMINAL row from a previous cycle resets
 * the same way; a LIVE row is left alone.
 */
internal fun armGateStep(ctx: WorkflowContext, predecessorOid: String, gateDef: MasterWorkflowStep) {
    val existing = ctx.row(gateDef.oid)
    if (existing != null && !StepState.isTerminal(existing.state)) return
    ctx.recordTrace(gateDef.oid, TraceState.EXECUTING)
    val now = ctx.now()
    if (existing != null) {
        ctx.updateState { copy(routingContext = routingContext.without(gateDef.oid)) }
        ctx.updateRow(existing.id) {
            copy(
                state = StepState.WAITING_GATE, completedAt = null, error = null, startedAt = now, updatedAt = now,
                wakeAt = now, actionInstanceId = null, actionServerUri = null, actionInvokedOid = null,
            )
        }
    } else {
        ctx.tx.upsertStep(StepRow(
            id = UUID.randomUUID().toString(), instanceId = ctx.id, stepOid = gateDef.oid,
            contextPath = contextPathOf(ctx.root.spec, ctx.spec.oid), state = StepState.WAITING_GATE,
            startedAt = now, wakeAt = now, stepParams = JsonObject(emptyMap()),
            nodeOid = ctx.spec.oid, stepType = "GATE", createdAt = now, updatedAt = now,
        ))
    }
    putArmed(ctx, gateDef.oid, JsonObject(linkedMapOf(
        "predecessorOid" to JsonPrimitive(predecessorOid), "open" to JsonPrimitive(false), "stopSent" to JsonPrimitive(false),
    )))
    ctx.deps.wakeStored.set(true)
}

/**
 * transition.ts `materializeAndActivate` WAITING_GATE branch (§5.3.4): the predecessor's terminal
 * routed into an existing gate row. An OPEN armed gate completes now (the BFS wave routes its
 * successors next); a closed armed gate deliberately holds progress.
 */
internal fun reachArmedGate(ctx: WorkflowContext, stepOid: String, row: StepRow, setBackTarget: Boolean, backTarget: String?): Activation {
    val armed = armedEntry(ctx, stepOid)
    if (armed == null || !armed.flag("open")) return Activation.NONE
    ctx.updateState { copy(armedGates = armedGates.without(stepOid)) }
    if (setBackTarget) ctx.updateState { copy(backFrom = backFrom.with(stepOid, backTarget.json())) }
    ctx.recordTrace(stepOid, TraceState.COMPLETED)
    ctx.updateRow(row.id) { copy(state = StepState.COMPLETED, completedAt = ctx.now(), updatedAt = ctx.now(), wakeAt = null) }
    return Activation(settled = false, completed = true)
}

/**
 * transition.ts `failStep` head (§5.3.4): a failing step clears its own scriptRuns/armedGates entry
 * and tears down any armed successor gate (entry removed, a live gate row CANCELLED).
 */
internal fun teardownGateScriptState(ctx: WorkflowContext, stepOid: String) {
    ctx.updateState { copy(armedGates = armedGates.without(stepOid), scriptRuns = scriptRuns.without(stepOid)) }
    for ((gateOid, entry) in ctx.root.state.armedGates.entries.toList()) {
        if ((entry as? JsonObject)?.text("predecessorOid") != stepOid) continue
        ctx.updateState { copy(armedGates = armedGates.without(gateOid)) }
        val gateRow = ctx.root.row(gateOid)
        if (gateRow != null && gateRow.state == StepState.WAITING_GATE) {
            ctx.root.recordStepRun(gateOid, "cancelled")
            ctx.updateRow(gateRow.id) { copy(state = StepState.CANCELLED, wakeAt = null, updatedAt = ctx.now()) }
        }
    }
}

// ── activation ──

/**
 * transition.ts `activateGateStep` (§5.2): trace EXECUTING once (the park convention). No bindings
 * -> evaluate inline; TRUE completes the step, FALSE parks WAITING_GATE with `wake_at = now + cycle`.
 * A timer / condition_or_timer gate anchors its deadline at `started_at + delay_seconds`; a pure
 * timer never runs its script. A gate WITH bindings parks due now (first evaluation by due work).
 */
internal fun activateGateStep(ctx: WorkflowContext, target: StepRow, stepDef: MasterWorkflowStep): Activation {
    ctx.recordTrace(target.stepOid, TraceState.EXECUTING)
    val mode = gateMode(stepDef)
    val hasBindings = gateUsesBindings(stepDef)
    if (mode != GateMode.TIMER && !hasBindings) {
        when (val r = ctx.deps.scripts.runGate(stepDef.gateConfig?.source ?: "", activationInputs(ctx, target.stepOid))) {
            is ScriptResult.Failed -> return Activation(failStep(ctx, target, "ERROR", r.message), completed = false)
            is ScriptResult.Ok -> if (r.value) {
                if (mode == GateMode.CONDITION_OR_TIMER) ctx.recordTrace(target.stepOid, TraceState.OPENED, null, "condition")
                val settled = finishStep(ctx, target)
                return Activation(settled, !settled)
            }
        }
    }
    val now = ctx.now()
    val wakeAt = if (hasBindings) now else nextGateWake(stepDef, now, now)
    ctx.updateRow(target.id) { copy(state = StepState.WAITING_GATE, startedAt = now, updatedAt = now, wakeAt = wakeAt) }
    ctx.deps.wakeStored.set(true)
    return Activation.NONE
}

// ── due evaluation ──

private const val STOP_UNSUPPORTED_MESSAGE =
    "gate opened but the running action does not support STOP — waiting for natural completion"

/**
 * gate.ts `attemptGateStop`, v1: there is no action client, so the reference's "no dispatching
 * invoker" branch always applies. Say so once with a WARNING, burn the STOP marker (never
 * retried) and park the gate with no wake. (Seam: v2's ActionGateway adds the sent / unsupported /
 * retry branches.)
 */
private fun attemptGateStop(ctx: WorkflowContext, stepCtx: WorkflowContext, gateRow: StepRow, armed: JsonObject) {
    fun setGateWake(wakeAt: Long?) = ctx.updateRow(gateRow.id) { copy(wakeAt = wakeAt, updatedAt = ctx.now()) }
    if (armed.flag("stopSent")) { setGateWake(null); return }
    stepCtx.recordTrace(gateRow.stepOid, TraceState.WARNING, null, STOP_UNSUPPORTED_MESSAGE)
    putArmed(ctx, gateRow.stepOid, armed.withFlag("stopSent", true))
    setGateWake(null)
}

private fun predecessorLive(ctx: WorkflowContext, armed: JsonObject): StepRow? =
    ctx.row(armed.text("predecessorOid"))?.takeIf { !StepState.isTerminal(it.state) }

/**
 * gate.ts `evaluateGateOnClaim`: evaluate one due gate inside the claiming transaction. Timed gates
 * check their deadline FIRST: an expired gate opens without running its script, and a pure timer
 * never runs one. Returns true iff the instance settled.
 */
internal fun evaluateGateOnClaim(ctx: WorkflowContext, row: StepRow, stepDef: MasterWorkflowStep): Boolean {
    val armed0 = armedEntry(ctx, row.stepOid)
    if (armed0 != null && armed0.flag("open")) {
        // An already-OPEN armed gate never re-evaluates its script; it only waits on its
        // predecessor's terminal (and, in v2, retries a pending STOP).
        if (!armed0.flag("stopSent")) {
            val pred = predecessorLive(ctx, armed0)
            if (pred != null) {
                attemptGateStop(ctx, ctx.contextForNode(row.nodeOid), row, armed0)
                ctx.persist()
                return false
            }
        }
        ctx.updateRow(row.id) { copy(wakeAt = null, updatedAt = ctx.now()) }
        return false
    }
    val stepCtx = ctx.contextForNode(row.nodeOid)
    val mode = gateMode(stepDef)
    val now = ctx.now()
    fun openWithCause(cause: String): Boolean {
        stepCtx.recordTrace(row.stepOid, TraceState.OPENED, null, cause)
        return openGateOnClaim(ctx, stepCtx, row)
    }
    if (gateExpired(stepDef, now, row.startedAt)) {
        return openWithCause("timer (${formatDuration(stepDef.gateConfig?.delaySeconds ?: 0.0)})")
    }
    if (mode == GateMode.TIMER) {
        // Woken early: sleep to the deadline again.
        val wake = ctx.now()
        ctx.updateRow(row.id) { copy(wakeAt = nextGateWake(stepDef, wake, row.startedAt), updatedAt = wake) }
        ctx.deps.wakeStored.set(true)
        return false
    }
    if (gateUsesBindings(stepDef)) {
        // v1 has no property fetch: the reference's no-client result (property-overlay.ts) is an evaluation error.
        val settled = failStep(stepCtx, row, "ERROR", "gate bindings require a dispatching action invoker")
        if (!settled) settleIfComplete(ctx, row.nodeOid)
        ctx.persist()
        return settled
    }
    // §5.5: EVERY evaluation re-resolves inputs from the live store.
    stepCtx.props.resolveInputParameters(stepDef.inputParameterSpecifications)
    val inputs = LinkedHashMap<String, String>()
    for ((k, v) in stepCtx.props.getInputParameters()) if (v != null) inputs[k] = v
    stepCtx.updateState {
        copy(stepSnapshots = stepSnapshots.with(row.stepOid, JsonObject(mapOf("inputParameters" to inputsJson(inputs)))))
    }
    when (val r = ctx.deps.scripts.runGate(stepDef.gateConfig?.source ?: "", inputs)) {
        is ScriptResult.Failed -> {
            val settled = failStep(stepCtx, row, "ERROR", r.message)
            if (!settled) settleIfComplete(ctx, row.nodeOid)
            ctx.persist()
            return settled
        }
        is ScriptResult.Ok -> {
            if (!r.value) {
                // Re-arm from the clock AFTER the run (the expiry check above keeps the pre-run `now`).
                val wake = ctx.now()
                ctx.updateRow(row.id) { copy(wakeAt = nextGateWake(stepDef, wake, row.startedAt), updatedAt = wake) }
                ctx.deps.wakeStored.set(true)
                ctx.persist() // the snapshot above changed engine_state
                return false
            }
        }
    }
    if (mode == GateMode.CONDITION_OR_TIMER) return openWithCause("condition")
    return openGateOnClaim(ctx, stepCtx, row)
}

/**
 * gate.ts `openGateOnClaim`: the single open path for a TRUE evaluation and an expired timer. An
 * ARMED gate whose predecessor is still live opens and STOPs it; every other gate completes and
 * cascades. Returns true iff the instance settled.
 */
internal fun openGateOnClaim(ctx: WorkflowContext, stepCtx: WorkflowContext, row: StepRow): Boolean {
    val armed = armedEntry(ctx, row.stepOid)
    if (armed != null) {
        val predRow = ctx.row(armed.text("predecessorOid"))
        if (predRow != null && !StepState.isTerminal(predRow.state)) {
            // §5.3.3: predecessor still live — OPEN the gate (stop cycling) and STOP it.
            val open = armed.withFlag("open", true)
            putArmed(ctx, row.stepOid, open)
            attemptGateStop(ctx, stepCtx, row, open)
            ctx.persist()
            return false
        }
        if (predRow != null && predRow.state == StepState.COMPLETED) {
            ctx.updateState { copy(armedGates = armedGates.without(row.stepOid)) }
            return completeWaitingStep(ctx, stepCtx, row, row.nodeOid)
        }
        // Defensive: predecessor missing or non-COMPLETED terminal — park open and wait.
        putArmed(ctx, row.stepOid, armed.withFlag("open", true))
        ctx.updateRow(row.id) { copy(wakeAt = null, updatedAt = ctx.now()) }
        ctx.persist()
        return false
    }
    return completeWaitingStep(ctx, stepCtx, row, row.nodeOid)
}
