package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.store.StepRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

// Port of the repeating-SCRIPT parts of core/step-handlers.ts (timing helpers, spec 2026-10-13 §6),
// core/repeating-script.ts (claim side) and transition.ts activateRepeatingScript (C.4.4, D.3.4).
// Time is UTC epoch milliseconds; a fractional second count truncates toward zero like `new Date(ms)`.

const val SCRIPT_DEFAULT_CYCLE_SECONDS = 5.0

/** The step's `repeat` object, or null for a one-shot SCRIPT (D.3.4: non-null, non-array object). */
internal fun scriptRepeat(step: MasterWorkflowStep): JsonObject? =
    (step.raw["script_config"] as? JsonObject)?.get("repeat") as? JsonObject

private fun JsonObject.number(key: String): Double? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.doubleOrNull

internal fun scriptCycleSeconds(step: MasterWorkflowStep): Double {
    val c = scriptRepeat(step)?.number("cycle_seconds")
    return if (c != null && c >= 1) c else SCRIPT_DEFAULT_CYCLE_SECONDS
}

/** started_at + time_limit_seconds; null when there is no limit (or no start). */
internal fun scriptLimitDeadline(step: MasterWorkflowStep, startedAt: Long?): Long? {
    val limit = scriptRepeat(step)?.number("time_limit_seconds")
    if (limit == null || startedAt == null) return null
    return startedAt + (limit * 1000).toLong()
}

internal fun scriptExpired(step: MasterWorkflowStep, now: Long, startedAt: Long?): Boolean {
    val deadline = scriptLimitDeadline(step, startedAt)
    return deadline != null && now >= deadline
}

/** §6.2: the next run is one cycle away, but never later than the time limit. */
internal fun nextScriptWake(step: MasterWorkflowStep, now: Long, startedAt: Long?): Long {
    val cycle = now + (scriptCycleSeconds(step) * 1000).toLong()
    val deadline = scriptLimitDeadline(step, startedAt)
    return if (deadline != null && deadline < cycle) deadline else cycle
}

internal fun scriptOnTimeLimit(step: MasterWorkflowStep): String =
    if ((scriptRepeat(step)?.get("on_time_limit") as? JsonPrimitive)?.takeIf { it.isString }?.content == "complete") "complete" else "error"

/** The step's activation input snapshot as script inputs (undefined values dropped). */
internal fun activationInputs(ctx: WorkflowContext, stepOid: String): LinkedHashMap<String, String> {
    val inputs = LinkedHashMap<String, String>()
    ((ctx.state.stepSnapshots[stepOid] as? JsonObject)?.get("inputParameters") as? JsonObject)
        ?.forEach { (k, v) -> inputs[k] = JsValues.stringOf(v) }
    return inputs
}

private fun outputSpecIds(step: MasterWorkflowStep): List<String>? =
    step.outputParameterSpecifications?.takeIf { it.isNotEmpty() }?.map { it.id }

private fun pendingJson(outputs: Map<String, String?>): JsonObject =
    JsonObject(outputs.mapValues { (_, v) -> if (v == null) JsonNull else JsonPrimitive(v) })

internal fun pendingOutputs(saved: JsonObject?): Map<String, String?> {
    val p = saved?.get("pendingOutputs") as? JsonObject ?: return emptyMap()
    return p.mapValues { (_, v) -> if (v is JsonNull) null else JsValues.stringOf(v) }
}

/** `engine_state.scriptRuns[oid]` = `{state, pendingOutputs}`; a state that serialised to undefined restarts at `{}`. */
private fun saveScriptRun(ctx: WorkflowContext, stepOid: String, stateJson: String?, outputs: Map<String, String?>) {
    val state: JsonElement = stateJson?.let { Json.parseToJsonElement(it) } ?: JsonObject(emptyMap())
    val entry = JsonObject(linkedMapOf("state" to state, "pendingOutputs" to pendingJson(outputs)))
    ctx.updateState { copy(scriptRuns = scriptRuns.with(stepOid, entry)) }
}

/**
 * transition.ts `activateRepeatingScript` (§6.5): the first run happens in the activation
 * transaction. Done on the first run -> commit and complete (one-shot shape, no EXECUTING row).
 * Otherwise keep state + pending outputs, trace EXECUTING once and park WAITING_SCRIPT with
 * `started_at = now` (the time limit's anchor) and `wake_at` on the next cycle.
 */
internal fun activateRepeatingScript(ctx: WorkflowContext, target: StepRow, stepDef: MasterWorkflowStep): Activation {
    val inputs = activationInputs(ctx, target.stepOid)
    when (val r = ctx.deps.scripts.runRepeating(stepDef.scriptConfig?.source ?: "", inputs, outputSpecIds(stepDef), "")) {
        is ScriptResult.Failed -> return Activation(failStep(ctx, target, "ERROR", r.message), completed = false)
        is ScriptResult.Ok -> {
            val run = r.value
            if (run.done) {
                commitScriptOutputs(stepDef, ctx.props, run.outputs)
                snapshotScriptOutputs(ctx, target.stepOid, stepDef)
                val settled = finishStep(ctx, target)
                return Activation(settled, !settled)
            }
            saveScriptRun(ctx, target.stepOid, run.stateJson, run.outputs)
        }
    }
    ctx.recordTrace(target.stepOid, TraceState.EXECUTING)
    val now = ctx.now()
    ctx.updateRow(target.id) {
        copy(state = StepState.WAITING_SCRIPT, startedAt = now, updatedAt = now, wakeAt = nextScriptWake(stepDef, now, now))
    }
    ctx.deps.wakeStored.set(true)
    return Activation.NONE
}

/**
 * repeating-script.ts `completeRepeatingScript`: commit the outputs a repeating script produced
 * and complete the step; the single path for a true run and a time limit set to 'complete'.
 * Outputs never set stay unset. [ctx] is the root context. Returns true iff the instance settled.
 */
internal fun completeRepeatingScript(
    ctx: WorkflowContext, stepCtx: WorkflowContext, row: StepRow, stepDef: MasterWorkflowStep, outputs: Map<String, String?>,
): Boolean {
    commitScriptOutputs(stepDef, stepCtx.props, outputs)
    snapshotScriptOutputs(stepCtx, row.stepOid, stepDef)
    ctx.updateState { copy(scriptRuns = scriptRuns.without(row.stepOid)) }
    return completeWaitingStep(ctx, stepCtx, row, row.nodeOid)
}

private fun failRepeatingScript(ctx: WorkflowContext, stepCtx: WorkflowContext, row: StepRow, error: String?): Boolean {
    val settled = failStep(stepCtx, row, "ERROR", error)
    if (!settled) {
        settleIfComplete(ctx, row.nodeOid)
        ctx.persist()
    }
    return settled
}

/**
 * repeating-script.ts `evaluateScriptOnClaim` (§6.2/§6.3): one due run. The time limit is checked
 * FIRST: an expired script never runs again; 'error' fails the step, 'complete' completes it with
 * its pending outputs. Otherwise inputs are re-resolved, the script runs with its saved state,
 * and: true -> complete; anything else -> keep state + pending outputs and sleep to the next
 * cycle (never past the limit). Returns true iff the instance settled.
 */
internal fun evaluateScriptOnClaim(ctx: WorkflowContext, row: StepRow, stepDef: MasterWorkflowStep): Boolean {
    val stepCtx = ctx.contextForNode(row.nodeOid)
    val saved = ctx.state.scriptRuns[row.stepOid] as? JsonObject
    val now = ctx.now()
    if (scriptExpired(stepDef, now, row.startedAt)) {
        val limit = formatDuration(scriptRepeat(stepDef)?.number("time_limit_seconds") ?: 0.0)
        if (scriptOnTimeLimit(stepDef) == "complete") {
            stepCtx.recordTrace(row.stepOid, TraceState.WARNING, null, "Script time limit ($limit) reached — completed with its current outputs")
            return completeRepeatingScript(ctx, stepCtx, row, stepDef, pendingOutputs(saved))
        }
        return failRepeatingScript(ctx, stepCtx, row, "Script time limit ($limit) reached")
    }
    if (!stepDef.actionPropertyBindings.isNullOrEmpty()) {
        // v1 has no property fetch: the reference's no-client result (property-overlay.ts) is an evaluation error.
        return failRepeatingScript(ctx, stepCtx, row, "input bindings require a dispatching action invoker")
    }
    stepCtx.props.resolveInputParameters(stepDef.inputParameterSpecifications)
    val inputs = LinkedHashMap<String, String>()
    for ((k, v) in stepCtx.props.getInputParameters()) if (v != null) inputs[k] = v
    stepCtx.updateState {
        copy(stepSnapshots = stepSnapshots.with(row.stepOid, JsonObject(mapOf("inputParameters" to inputsJson(inputs)))))
    }
    val savedState = saved?.get("state")?.toString() ?: ""
    when (val r = ctx.deps.scripts.runRepeating(stepDef.scriptConfig?.source ?: "", inputs, outputSpecIds(stepDef), savedState)) {
        is ScriptResult.Failed -> return failRepeatingScript(ctx, stepCtx, row, r.message)
        is ScriptResult.Ok -> {
            val run = r.value
            if (run.done) return completeRepeatingScript(ctx, stepCtx, row, stepDef, run.outputs)
            saveScriptRun(ctx, row.stepOid, run.stateJson, run.outputs)
        }
    }
    // Re-arm from the clock AFTER the run (the expiry check above keeps the pre-run `now`).
    val wake = ctx.now()
    ctx.updateRow(row.id) { copy(wakeAt = nextScriptWake(stepDef, wake, row.startedAt), updatedAt = wake) }
    ctx.deps.wakeStored.set(true)
    ctx.persist()
    return false
}
