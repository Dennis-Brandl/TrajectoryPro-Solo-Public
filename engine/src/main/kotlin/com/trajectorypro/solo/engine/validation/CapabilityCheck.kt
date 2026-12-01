package com.trajectorypro.solo.engine.validation

import com.trajectorypro.solo.engine.spec.ChildWorkflowExport
import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.StepType

/** Result of [CapabilityCheck.check]: can Mission Solo v1 run this workflow? */
sealed interface Capability {
    object Supported : Capability
    /** The workflow needs features that arrive in v2 (environment actions). */
    data class NeedsV2(val reasons: List<String>) : Capability
}

/**
 * The v1 "Needs v2" check (design 5.3): v1 has no ACTION PROXY execution and no Action-Property
 * reads, so a spec, or any `children[]` descendant, with an `ACTION PROXY` step or any step with
 * action-property bindings (step-level, or a GATE's `gate_config`) is NeedsV2. One reason per
 * offending step; a step that is both an ACTION PROXY and has bindings yields both reasons.
 */
object CapabilityCheck {
    fun check(spec: MasterWorkflowSpecification): Capability {
        val reasons = ArrayList<String>()
        collect(spec.steps, spec.children, reasons)
        return if (reasons.isEmpty()) Capability.Supported else Capability.NeedsV2(reasons)
    }

    private fun collect(steps: List<MasterWorkflowStep>, children: List<ChildWorkflowExport>?, reasons: MutableList<String>) {
        for (step in steps) {
            if (step.type == StepType.ACTION_PROXY) {
                reasons += "Step '${step.localId}' uses an environment action"
            }
            val hasBindings = !step.actionPropertyBindings.isNullOrEmpty() ||
                !step.gateConfig?.actionPropertyBindings.isNullOrEmpty()
            if (hasBindings) {
                reasons += "Step '${step.localId}' reads action properties"
            }
        }
        for (child in children.orEmpty()) collect(child.steps, child.children, reasons)
    }
}
