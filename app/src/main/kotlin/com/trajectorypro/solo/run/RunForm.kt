package com.trajectorypro.solo.run

import android.util.Log
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.formkit.buttons.ButtonBarStyle
import com.trajectorypro.solo.formkit.buttons.JobState
import com.trajectorypro.solo.formkit.buttons.buttonStates
import com.trajectorypro.solo.formkit.state.Gate
import com.trajectorypro.solo.formkit.buttons.barStyleOf
import com.trajectorypro.solo.formkit.buttons.prepareStepDocument
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.state.FormClock
import com.trajectorypro.solo.formkit.state.FormValues
import com.trajectorypro.solo.formkit.state.SignatureMode
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.state.formValuesOf
import com.trajectorypro.solo.formkit.state.seedValues
import com.trajectorypro.solo.formkit.state.toSubmitJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The shown step's one [form] and what it was built from; [view] is replaced by every re-read. */
internal class FormSlot(
    var activation: Activation,
    var view: StepView,
    var wasPaused: Boolean,
    val form: StepFormState,
    val kind: StepKind,
    val bar: ButtonBarStyle?,
    /** The step has a form document (H.3); without one Continue sends a plain `submit`. */
    val hasForm: Boolean,
    /** The first e-signature block's field: Continue and Yes sign. */
    val signatureField: String?,
    /** Literal defaults + Back prefill (H.4 layers 1–2): what "typed" is measured against. */
    val seed: FormValues,
) {
    var saver: Job? = null

    /** A device-lock signature for this activation waits in the holder (a busy or failed submit keeps it, P3/P8). */
    var signatureHeld: Boolean = false
}

/**
 * The step's answer buttons (FormKit H.5, `buttonStates`), with the signing jobs (Continue / Yes) also disabled while
 * the device cannot sign ([signBlocked]: no signer name or no screen lock, P7). No never signs, so it stays as H.5
 * says. The screen draws this table and [RunViewModel.press] obeys it.
 */
internal fun stepJobs(
    kind: StepKind, gate: Gate, signatureField: String?, locked: Boolean, signBlocked: Boolean,
    continueLabel: String? = null, yesLabel: String? = null, noLabel: String? = null,
): Map<ButtonJob, JobState> {
    val jobs = buttonStates(kind, gate, signatureField, locked, continueLabel, yesLabel, noLabel)
    if (signatureField == null || !signBlocked) return jobs
    return jobs.mapValues { (job, st) -> if (job == ButtonJob.NO) st else st.copy(enabled = false) }
}

/**
 * A new form for [view] (H.4, K.3): the document from `prepareStepDocument(formDocument, kind, fixedRow = bar != null)`,
 * seeded with `seedValues(doc, formValuesOf(doc, prefill) + draft)`, running [SignatureMode.DeviceLock] (no
 * signature ever in the values). [timerStart] restarts the timers from a saved start (see [startClock]).
 */
internal fun newFormSlot(view: StepView, draft: Map<String, JsonElement>?, timerStart: Long?): FormSlot {
    val kind = kindOf(view.stepType)
    val bar = barStyleOf(view.buttonBar)
    val doc = prepareStepDocument(view.formDocument, kind, fixedRow = bar != null)
    val prefill = formValuesOf(doc, view.prefill)
    val typed = draft?.let { formValuesOf(doc, JsonObject(it)) }.orEmpty()
    val form = StepFormState(
        "${view.stepRowId}@${view.startedAt}", doc, seedValues(doc, prefill + typed), startClock(timerStart), SignatureMode.DeviceLock,
    )
    val sigField = doc.sections.flatMap { it.rows }.flatMap { it.blocks }.filterIsInstance<ESignatureBlock>().firstOrNull()?.fieldName
    return FormSlot(
        view.activation, view, view.paused, form, kind, bar, FormDocumentParser.accept(view.formDocument) != null, sigField,
        seedValues(doc, prefill),
    )
}

/**
 * The wall clock, except that its first reading is [start] when given. A [StepFormState] reads its clock once in
 * its constructor to start the timers, so a form re-created after process death keeps the timers' original run.
 */
internal fun startClock(start: Long?): FormClock {
    var pending = start
    return FormClock {
        val p = pending
        if (p != null) {
            pending = null
            p
        } else {
            System.currentTimeMillis()
        }
    }
}

/** The saved timer start of [form] for [a] (`instance|row|startedAt|ms`), null without timers. */
internal fun encodeTimerStart(a: Activation, form: StepFormState): String? =
    form.timers.value.values.firstOrNull()?.startedAtMs?.let { "${a.instanceId}|${a.stepRowId}|${a.startedAt}|$it" }

/** The start [saved] holds for [a], else null. */
internal fun decodeTimerStart(saved: String?, a: Activation): Long? {
    val p = saved?.split('|') ?: return null
    return if (p.size == 4 && p[0] == a.instanceId && p[1] == a.stepRowId && p[2] == a.startedAt.toString()) p[3].toLongOrNull() else null
}

/** The submit for [job] (P5, H.6): Continue `submit` (+ values with a form), Yes / No with `buttonOutput`. */
internal fun userActionFor(job: ButtonJob, values: FormValues, hasForm: Boolean): UserAction {
    val json = if (hasForm) values.toSubmitJson() else null
    return when (job) {
        ButtonJob.CONTINUE -> UserAction("submit", formValues = json)
        ButtonJob.YES -> UserAction("submit", formValues = json, buttonOutput = "yes")
        ButtonJob.NO -> UserAction("submit", formValues = json, buttonOutput = "no")
    }
}

/** [block]'s result, or [fallback] after logging a failure (cancellation passes through). */
internal suspend fun <T> orLogged(tag: String, what: String, fallback: T, block: suspend () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.e(tag, what, e)
    fallback
}
