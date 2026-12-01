package com.trajectorypro.solo.formkit.buttons

import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.state.Gate

data class JobState(val enabled: Boolean, val label: String)

/**
 * Section H.5. [locked] = submitting || offline || paused. Labels are the host's, before signing:
 * continue = continueLabel || "Continue" (null or empty falls back); yes/no = label ?? default,
 * so an empty `yes_label` stays empty and the drawing code falls back to the default word.
 */
fun buttonStates(
    kind: StepKind,
    gate: Gate,
    esignatureField: String?,
    locked: Boolean,
    continueLabel: String?,
    yesLabel: String?,
    noLabel: String?,
): Map<ButtonJob, JobState> {
    val noGateOk = gate.ok || (esignatureField != null && gate.missing.all { it == esignatureField })
    val yesNo = kind == StepKind.YESNO
    return linkedMapOf(
        ButtonJob.CONTINUE to JobState(!yesNo && gate.ok && !locked, continueLabel?.takeIf { it.isNotEmpty() } ?: "Continue"),
        ButtonJob.YES to JobState(yesNo && gate.ok && !locked, yesLabel ?: "Yes"),
        ButtonJob.NO to JobState(yesNo && noGateOk && !locked, noLabel ?: "No"),
    )
}
