package com.trajectorypro.solo.run

import com.trajectorypro.solo.engine.core.INSTANCE_BUSY
import com.trajectorypro.solo.engine.core.SignatureCodes

/** The run screen's words (Global Constraints shared copy table, verbatim; Pilot TaskScreen.tsx). */
object RunCopy {
    const val STEP_CHANGED = "This step changed — refreshing."
    const val GENERIC = "Something went wrong — try again."
    const val BUSY = "The workflow is busy — try again."
    const val PAUSED = "Paused — actions are disabled until this step resumes."
    const val BACK_GONE = "Back isn't available on this step any more."
    const val STOP_GONE = "Stop isn't available on this step any more."
    const val ALREADY_STOPPING = "This workflow is already stopping or has finished."
    const val STOP_CONFIRM = "Stop workflow"
    const val STOP_CANCEL = "Cancel"
    const val LOAD_FAILED = "Could not load this screen."
    const val WORKING = "Working…"

    /** A run with no user step whose steps are queued for [resources]. */
    fun waitingFor(resources: List<String>): String = "Waiting for " + resources.joinToString(", ")
    const val CONTINUE_NOW = "Continue now"
    const val VIEW_IN_HISTORY = "View in History"
    const val GONE = "This run is no longer available."
    const val LOADING = "Loading…"
    const val STOP_MENU = "Stop workflow…"
    const val WHERE_YOU_ARE = "Where you are"
    /** The ⋯ item that leaves the run for the Available tab (the run goes on). */
    const val HOME = "Home"
    const val YOU_ARE_HERE = "You are here"

    /** The waiting-step switcher (second phone pass). */
    const val SWITCH_PREVIOUS = "Previous step or workflow"
    const val SWITCH_NEXT = "Next step or workflow"
    /** A run with no waiting user step, in the switcher: `Waiting · {runtimeLabel}` / `Working · {runtimeLabel}`. */
    const val SWITCH_WAITING = "Waiting"
    const val SWITCH_WORKING = "Working"
    const val SWITCH_PAUSED = "Paused"
    /** The words of a step that reads its action's properties, short enough for a diagram box. */
    const val DIAGRAM_READING = "Reading properties"
    fun switcherPosition(index: Int, count: Int): String = "$index of $count"
    fun switcherDescription(label: String, index: Int, count: Int): String = "$label, $index of $count. Show all steps and workflows"

    /** The workflow diagram (phone pass). */
    const val DIAGRAM = "Diagram"
    const val DIAGRAM_CLOSE = "Back to the step"
    const val DIAGRAM_FAILED = "The diagram is unavailable right now."
    const val DIAGRAM_HINT = "Swipe up to return to the step"
    /** The same two on the diagram opened from a waiting or working run (no step is on screen). */
    const val DIAGRAM_CLOSE_RUN = "Back to the run"
    const val DIAGRAM_HINT_RUN = "Swipe up to return to the run"
    const val DIAGRAM_PULL = "Pull down to see the diagram"
    const val DIAGRAM_RELEASE = "Release to see the diagram"
    fun diagramTitle(runtimeLabel: String, workflowName: String?): String =
        listOfNotNull(workflowName?.takeIf { it.isNotBlank() }, runtimeLabel.takeIf { it.isNotBlank() }).joinToString(" · ").ifEmpty { DIAGRAM }
    const val WHERE_LOADING = "Loading steps…"
    const val WHERE_FAILED = "Steps are unavailable right now."
    const val REASON = "Reason (optional)"
    const val CONFIRM = "Confirm"
    const val OPENING = "Opening…"
    /** The state screens' title before the run's label is known (or for a run that is gone). */
    const val RUN_FALLBACK_TITLE = "Run"

    /** The Finished screen; [statusWord] is the Global Constraints word of the final state. */
    fun finished(statusWord: String): String = "This run has finished: $statusWord"

    /** The "Where you are" sheet / panel title (Pilot WhereYouAre.tsx). */
    fun whereTitle(runtimeLabel: String): String = "Where you are in $runtimeLabel"

    /** The Stop-from-step question. */
    fun stopQuestion(runtimeLabel: String): String = "Stop the whole workflow «$runtimeLabel»? Its cleanup steps will run."

    /** The toast after a successful Continue now (Pilot ContinueNowControl). */
    fun continued(stepName: String): String = "Continued: $stepName"

    /** `FormHost.signatureHint` on a signature step (P7, P8). */
    fun signatureHint(signerName: String): String = "Tap here to sign as $signerName with this device's screen lock."

    /** `FormHost.signatureHint` once the tap collected the signature. */
    fun signedHint(signerName: String): String = "Signed as $signerName."

    /**
     * The copy under the signature block (`FormHost.signatureError`) for a refused or rejected signature [code]
     * (`SignatureCodes` and the local [SIGNATURE_NO_NAME]); any other code is the generic copy.
     */
    fun signatureCopy(code: String): String = SIGNATURE_COPY[code] ?: GENERIC

    private val SIGNATURE_COPY = mapOf(
        SignatureCodes.REQUIRED to "Sign to continue",
        SignatureCodes.CANCELLED to "The signature was cancelled.",
        SignatureCodes.NO_DEVICE_LOCK to "Set a screen lock on this device to sign.",
        SignatureCodes.LOCKOUT to "Too many attempts. Try again later.",
        SignatureCodes.UNAVAILABLE to "Signing isn't available on this device right now.",
        SIGNATURE_NO_NAME to "Add your name in Settings before signing.",
    )
}

/** What the run screen does with a rejected answer (submit, Back or Stop-from-step). */
sealed interface Rejection {
    val copy: String

    /** Toast [copy]; keep the step and its typed values. */
    data class Stay(override val copy: String) : Rejection

    /** Toast [copy] and re-read: the step moved on under the operator (design call P4). */
    data class Reload(override val copy: String) : Rejection

    /** Show [copy] under the signature block (`FormHost.signatureError`); keep the step and values. */
    data class Signature(override val copy: String) : Rejection
}

private const val STEP_NOT_WAITING = "STEP_NOT_WAITING"
private const val STEP_NOT_FOUND = "STEP_NOT_FOUND"
private const val BACK_NOT_ALLOWED = "BACK_NOT_ALLOWED"
private const val STOP_NOT_ALLOWED = "STOP_NOT_ALLOWED"
private const val RUNTIME_INVALID_STATE = "RUNTIME_INVALID_STATE"

/** The codes every answer shares: changed, busy (after the gateway's retries), else generic (`NOT_RUNNING`, `ENGINE_ERROR`, …). */
private fun common(code: String): Rejection = when (code) {
    STEP_NOT_WAITING, STEP_NOT_FOUND -> Rejection.Reload(RunCopy.STEP_CHANGED)
    INSTANCE_BUSY -> Rejection.Stay(RunCopy.BUSY)
    else -> Rejection.Stay(RunCopy.GENERIC)
}

/** A rejected submit (Continue, Yes, No). */
fun submitRejection(code: String): Rejection =
    if (code.startsWith("SIGNATURE_")) Rejection.Signature(RunCopy.signatureCopy(code)) else common(code)

/** A rejected Back. */
fun backRejection(code: String): Rejection =
    if (code == BACK_NOT_ALLOWED) Rejection.Stay(RunCopy.BACK_GONE) else common(code)

/** A rejected Stop-from-step. */
fun stopRejection(code: String): Rejection = when (code) {
    STOP_NOT_ALLOWED -> Rejection.Stay(RunCopy.STOP_GONE)
    RUNTIME_INVALID_STATE -> Rejection.Stay(RunCopy.ALREADY_STOPPING)
    else -> common(code)
}
