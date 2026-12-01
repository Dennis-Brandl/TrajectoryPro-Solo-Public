package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.Select1Option
import com.trajectorypro.solo.engine.store.StepRow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Ports of step-handlers.ts handleSelect1 / commitScriptOutputs / one-shot executeScript and
// transition.ts snapshotScriptOutputs (C.4.4, D.3.3).

/**
 * step-handlers.ts `handleSelect1` (C.4.4): evaluate the options in order against the resolved input
 * value; the first match wins, else the default option, else no routing (every edge fires).
 * The step's resolved input parameters win over the property store (spec 2026-09-04 D9).
 */
internal fun handleSelect1(step: MasterWorkflowStep, props: PropertyStore): RoutingResult {
    val config = step.select1Config ?: return RoutingResult()
    val options = config.options ?: return RoutingResult()
    val inputs = props.getInputParameters()
    fun resolve(name: String): String = inputs[name] ?: props.get(name) ?: ""

    val inputName = config.inputName
    val inputValue = when {
        config.inputValueType == "property" && !inputName.isNullOrEmpty() -> resolve(inputName)
        !inputName.isNullOrEmpty() -> inputName
        else -> ""
    }
    var defaultOption: Select1Option? = null
    for (option in options) {
        if (option.isDefault) { defaultOption = option; continue }
        val compare = if (option.valueType == "property") resolve(option.value) else option.value
        if (evaluateOperator(inputValue, option.operator, compare)) return RoutingResult(connectionId = option.id)
    }
    return defaultOption?.let { RoutingResult(connectionId = it.id) } ?: RoutingResult()
}

/** step-handlers.ts `evaluateOperator`; `<`/`>` compare UTF-16 code units (JS and Kotlin agree, C.11.5). */
private fun evaluateOperator(input: String, operator: String, value: String): Boolean = when (operator) {
    "==" -> input == value
    "!=" -> input != value
    "<" -> input < value
    ">" -> input > value
    "<=" -> input <= value
    ">=" -> input >= value
    "Contains" -> input.contains(value)
    "Not Contains" -> !input.contains(value)
    else -> false
}

/**
 * step-handlers.ts `commitScriptOutputs` (D.3.3): with output specs, each spec whose id the script set
 * writes its target (`''` for a key left undefined); without specs, every key set to a value is
 * written directly as a dotted property.
 */
internal fun commitScriptOutputs(step: MasterWorkflowStep, props: PropertyStore, outputs: Map<String, String?>) {
    val specs = step.outputParameterSpecifications
    if (!specs.isNullOrEmpty()) {
        for (spec in specs) {
            val target = spec.target
            if (spec.id in outputs && !target.isNullOrEmpty()) props.set(target, outputs[spec.id] ?: "")
        }
        return
    }
    for ((key, v) in outputs) if (v != null) props.set(key, v)
}

/**
 * transition.ts `snapshotScriptOutputs`: after a successful script, copy the values written through
 * `output_parameter_specifications` (keyed by spec id, read back from the store) into the step's
 * snapshot `outputParameters`.
 */
internal fun snapshotScriptOutputs(ctx: WorkflowContext, stepOid: String, stepDef: MasterWorkflowStep) {
    val snapshot = ctx.state.stepSnapshots[stepOid] as? JsonObject ?: return
    val specs = stepDef.outputParameterSpecifications ?: return
    val out = LinkedHashMap<String, JsonElement>((snapshot["outputParameters"] as? JsonObject) ?: emptyMap())
    for (spec in specs) {
        val target = spec.target
        if (target.isNullOrEmpty()) continue
        ctx.props.get(target)?.let { out[spec.id] = JsonPrimitive(it) }
    }
    val updated = JsonObject(LinkedHashMap(snapshot).apply { put("outputParameters", JsonObject(out)) })
    ctx.updateState { copy(stepSnapshots = stepSnapshots.with(stepOid, updated)) }
}

/**
 * One-shot SCRIPT activation (C.4.4, D.3.3): run the source against the step's activation input
 * snapshot, then apply property writes and snapshot the outputs. Returns null on success, else the
 * error message for `failStep(ERROR, ..)`. An empty or absent source is a successful no-op.
 */
internal fun runOneShotScript(ctx: WorkflowContext, target: StepRow, stepDef: MasterWorkflowStep): String? {
    val source = stepDef.scriptConfig?.source
    if (!source.isNullOrEmpty()) {
        val inputs = activationInputs(ctx, target.stepOid)
        val specIds = stepDef.outputParameterSpecifications?.takeIf { it.isNotEmpty() }?.map { it.id }
        when (val r = ctx.deps.scripts.runOneShot(source, inputs, specIds)) {
            is ScriptResult.Failed -> return r.message
            is ScriptResult.Ok -> commitScriptOutputs(stepDef, ctx.props, r.value)
        }
    }
    snapshotScriptOutputs(ctx, target.stepOid, stepDef)
    return null
}
