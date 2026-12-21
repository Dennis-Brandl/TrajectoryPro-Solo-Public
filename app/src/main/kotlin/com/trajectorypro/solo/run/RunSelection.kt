package com.trajectorypro.solo.run

import com.trajectorypro.solo.engine.core.ActiveStep
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.engine.core.WhereItem
import com.trajectorypro.solo.engine.core.isUserWaiting
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.formkit.buttons.ButtonBarStyle
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.ui.ImageResolver

/** What the run screen shows (design call P14). */
sealed interface RunUi {
    data object Loading : RunUi

    /** The first read failed: `Could not load this screen.` ([RunCopy.LOAD_FAILED]). */
    data object Failed : RunUi

    /**
     * A waiting user step. [form] is the one [StepFormState] of this activation (kept across re-reads and rotation);
     * submit, Back and Stop always use the latest [view]. [locked]: an answer is in flight, or the step or run is
     * paused ([paused] says which banner to show). [signed]: the form has an e-signature block (Yes/Continue sign).
     * [signatureError] goes to `FormHost.signatureError` (while [signBlocked], the reason the device cannot sign). [others]: every other waiting user step of every live run.
     * [masterName] and [status] are the run's (the top bar's subtitle and its ⋯ menu).
     */
    data class Step(
        val view: StepView,
        val form: StepFormState,
        val kind: StepKind,
        val bar: ButtonBarStyle?,
        val resolver: ImageResolver,
        val locked: Boolean,
        val others: List<SwitchTarget>,
        val runtimeLabel: String,
        val paused: Boolean,
        val signed: Boolean,
        val signatureError: String?,
        val masterName: String = "",
        val status: String? = null,
        /** `FormHost.signatureHint` (`Signs as {name} with this device's screen lock.`), null without a name or a signature. */
        val signatureHint: String? = null,
        /** No signer name or no screen lock: the signing buttons are disabled ([stepJobs]); No stays. */
        val signBlocked: Boolean = false,
        /** The signature was collected by a tap on the block; the button submits without asking again. */
        val signatureHeld: Boolean = false,
        /**
         * The waiting steps before and after this one in switcher order, wrapping round: a swipe right / left or the
         * switcher's arrows open them (phone pass). Null with no other waiting step.
         */
        val previous: SwitchTarget? = null,
        val next: SwitchTarget? = null,
        /** Every waiting user step in switcher order, this one included (the switcher's list). */
        val waiting: List<SwitchTarget> = emptyList(),
    ) : RunUi

    /** No user step; [steps] are the run's timed gates and repeating scripts, each with `Continue now` (P15). */
    data class Waiting(val steps: List<ActiveStep>) : RunUi

    /** No user step and nothing to continue: `Working…`. */
    data object Working : RunUi

    /** No user step; the run's steps are queued for [resources] (`Waiting for …`, phone pass). */
    data class ResourceWait(val resources: List<String>) : RunUi

    /** The run ended: its [finalState] and the History record ([historyId], null while it is not written). */
    data class Finished(val finalState: String, val historyId: String?) : RunUi

    /** The run is unknown (deleted, or swept with no history). */
    data object Gone : RunUi
}

/** "Where you are" ([RunViewModel.whereYouAre]): `Loading steps…`, the list, or `Steps are unavailable right now.` */
sealed interface WhereLoad {
    data object Loading : WhereLoad
    data class Loaded(val items: List<WhereItem>) : WhereLoad
    data object Unavailable : WhereLoad
}

/** The workflow diagram while it shows ([RunViewModel.diagram]). */
sealed interface DiagramLoad {
    data object Loading : DiagramLoad
    data class Loaded(val diagram: com.trajectorypro.solo.engine.core.WorkflowDiagram) : DiagramLoad
    data object Unavailable : DiagramLoad
}

/** The run's frozen runtime label and its workflow's name ([RunViewModel.title]). */
data class RunTitle(val runtimeLabel: String, val masterName: String)

/**
 * A switcher entry, drawn `{stepName} · {runtimeLabel}`. A null [stepRowId] is a run with no waiting user step (its
 * Waiting / Working screen); [stepName] is then the state word ([RunCopy.SWITCH_WAITING] / [RunCopy.SWITCH_WORKING]).
 */
data class SwitchTarget(val instanceId: String, val stepRowId: String?, val stepName: String, val runtimeLabel: String)

/** The switcher of a state screen ([RunViewModel.places]): every place, and the ones a swipe right / left opens. */
data class SwitchPlaces(
    val waiting: List<SwitchTarget> = emptyList(),
    val previous: SwitchTarget? = null,
    val next: SwitchTarget? = null,
)

/** One step activation (design call V.5 / P4): the row and its `startedAt`. */
internal data class Activation(val instanceId: String, val stepRowId: String, val startedAt: Long?)

internal val StepView.activation: Activation get() = Activation(instanceId, stepRowId, startedAt)

internal val TERMINAL_STATUSES = setOf("completed", "aborted", "errored", "stopped")

/** Run statuses that lock the step's buttons (Pilot disables them; the engine would accept and defer routing). */
internal val PAUSED_STATUSES = setOf("paused", "pausing", "resuming")

internal fun kindOf(type: StepType): StepKind = if (type == StepType.YES_NO) StepKind.YESNO else StepKind.CONTINUE

/**
 * The user steps to try, best first (P14): [requested] when it still waits; else the oldest waiting one (the
 * engine lists active steps oldest `startedAt` first), or the newest after a Back ([preferNewest]: the step Back
 * just re-activated). Then the rest in order, as fallbacks for a step whose view is already gone.
 */
internal fun stepCandidates(waiting: List<ActiveStep>, requested: String?, preferNewest: Boolean): List<ActiveStep> {
    val first = waiting.firstOrNull { it.stepRowId == requested }
        ?: if (preferNewest) waiting.maxByOrNull { it.startedAt ?: Long.MIN_VALUE } else waiting.firstOrNull()
    return if (first == null) emptyList() else listOf(first) + (waiting - first)
}

/** The run's state screen with no user step: its timed gates and repeating scripts (P15), else working. */
internal fun stateScreen(steps: List<ActiveStep>): RunUi {
    val timed = steps.filter {
        (it.stepType == StepType.GATE && it.state == StepState.WAITING_GATE) ||
            (it.stepType == StepType.SCRIPT && it.state == StepState.WAITING_SCRIPT)
    }
    return if (timed.isEmpty()) RunUi.Working else RunUi.Waiting(timed)
}

/**
 * The step row whose (sub-)workflow the run's diagram draws when no step is on screen: the oldest active step that
 * is not a sub-workflow call (a WORKFLOW PROXY row starts before its child's steps and stays active while they run,
 * so it would always draw the parent). Only calls active: the oldest of them. None active: null (the top level).
 */
internal fun diagramAnchor(steps: List<ActiveStep>): String? =
    (steps.firstOrNull { it.stepType != StepType.WORKFLOW_PROXY } ?: steps.firstOrNull())?.stepRowId

/**
 * Every place the switcher moves between, in its order (every live run, oldest first). A run gives its waiting user
 * steps ([shown] included, the other answered ones left out); a run with none gives one entry for its state screen,
 * named Paused, Waiting (a timed gate or a repeating script) or Working.
 * [shown] is null while the run on screen ([shownInstanceId]) shows its state screen.
 */
internal fun waitingInOrder(runs: List<LiveRun>, shown: Activation?, shownInstanceId: String, answered: Set<Activation>): List<SwitchTarget> =
    runs.flatMap { r ->
        val steps = r.activeSteps.filter { it.isUserWaiting }
            .filter {
                shown != null && r.instanceId == shownInstanceId && it.stepRowId == shown.stepRowId ||
                    Activation(r.instanceId, it.stepRowId, it.startedAt) !in answered
            }
            .map { SwitchTarget(r.instanceId, it.stepRowId, it.stepName, r.runtimeLabel) }
        steps.ifEmpty {
            val word = when {
                r.status in PAUSED_STATUSES -> RunCopy.SWITCH_PAUSED
                stateScreen(r.activeSteps) is RunUi.Waiting -> RunCopy.SWITCH_WAITING
                else -> RunCopy.SWITCH_WORKING
            }
            listOf(SwitchTarget(r.instanceId, null, word, r.runtimeLabel))
        }
    }

/**
 * The places of [waiting] just before and after the one on screen ([stepRowId] null: the run's state screen),
 * wrapping round (second phone pass: past the last comes the first, before the first the last). Null, null when it
 * is not among them or is the only one.
 */
internal fun swipeNeighbours(waiting: List<SwitchTarget>, instanceId: String, stepRowId: String?): Pair<SwitchTarget?, SwitchTarget?> {
    val i = waiting.indexOfFirst { it.instanceId == instanceId && it.stepRowId == stepRowId }
    if (i < 0 || waiting.size < 2) return null to null
    return waiting[(i - 1 + waiting.size) % waiting.size] to waiting[(i + 1) % waiting.size]
}

/** Every waiting user step of [runs] except [shown] and the answered ones. */
internal fun switchTargets(runs: List<LiveRun>, shown: Activation, answered: Set<Activation>): List<SwitchTarget> =
    runs.flatMap { r ->
        r.activeSteps.filter { it.isUserWaiting }
            .filterNot { r.instanceId == shown.instanceId && it.stepRowId == shown.stepRowId }
            .filterNot { Activation(r.instanceId, it.stepRowId, it.startedAt) in answered }
            .map { SwitchTarget(r.instanceId, it.stepRowId, it.stepName, r.runtimeLabel) }
    }

/**
 * Whether [view] is the same activation as the one a form was built for (V.5). The same row with the same
 * `startedAt` is; so is the same row whose `startedAt` moved while the last read saw it PAUSED ([wasPaused]):
 * the engine's resume pass shifts a paused row's `started_at` by the pause (Control.kt `runResuming`), and a
 * PAUSED row cannot be answered or re-activated (submit refuses it), so a moved start after a pause is the
 * resume shift. A moved start on a row that was not paused is a new activation (a loop pass): a fresh form.
 */
internal fun sameActivation(formRow: Activation, wasPaused: Boolean, view: StepView): Boolean =
    formRow.instanceId == view.instanceId && formRow.stepRowId == view.stepRowId &&
        (formRow.startedAt == view.startedAt || wasPaused)

/**
 * The state screen's switcher right after the step [stepRowId] of [instanceId] was answered, from the list the form
 * showed ([waiting]): the run's last waiting step gives way to its run entry, in place, so the switcher does not
 * drop out until the next read. Empty when the run has another step waiting (its form comes next) or nowhere else
 * to go.
 */
internal fun placesAfterAnswer(waiting: List<SwitchTarget>, instanceId: String, stepRowId: String): SwitchPlaces {
    val i = waiting.indexOfFirst { it.instanceId == instanceId && it.stepRowId == stepRowId }
    if (i < 0 || waiting.size < 2 || waiting.count { it.instanceId == instanceId } != 1) return SwitchPlaces()
    val places = waiting.toMutableList().also { it[i] = SwitchTarget(instanceId, null, RunCopy.SWITCH_WORKING, waiting[i].runtimeLabel) }
    val (previous, next) = swipeNeighbours(places, instanceId, null)
    return SwitchPlaces(places, previous, next)
}
