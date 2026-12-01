package com.trajectorypro.solo.formkit.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import com.trajectorypro.solo.formkit.buttons.ButtonBarStyle
import com.trajectorypro.solo.formkit.buttons.buttonStates
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.state.StepFormState

/** Test tag of [StepForm]'s root. */
const val STEP_FORM_TAG = "stepform"

/**
 * A step's whole frame (spec K.5, L.3, H.12). Build [state] from `prepareStepDocument`.
 *
 * - **Fixed-row step** ([buttonBar] != null): the form scrolls above a [StepButtonBar] pinned to the
 *   bottom edge; the document's footer flows at the end of the scroll content (X.13).
 * - **Legacy step**: the form alone, its footer sticky below the scroll region.
 *
 * The host's job state, labels and `onJob` come from [host]. Ctrl+Enter or Meta+Enter presses
 * Continue when [kind] is Continue and that job is enabled; never Yes or No.
 *
 * When [host] carries no `jobs`, the job states come from `buttonStates` over the live gate
 * (`state.gate`), the host's `signed` and [locked] (submitting, offline or paused); a host that
 * passes `jobs` wins.
 */
@Composable
fun StepForm(
    state: StepFormState,
    kind: StepKind,
    buttonBar: ButtonBarStyle?,
    host: FormHost,
    back: BarAction?,
    stop: BarAction?,
    compact: Boolean?,
    modifier: Modifier = Modifier,
    locked: Boolean = false,
) {
    // Spec H.5: the gate drives the buttons unless the host supplies its own job states. The same
    // map reaches the bar, the in-form job buttons and Ctrl+Enter.
    val gate by state.gate.collectAsState()
    val signatureField = remember(state) {
        state.document.sections.flatMap { it.rows }.flatMap { it.blocks }
            .filterIsInstance<ESignatureBlock>().firstOrNull()?.fieldName
    }
    val effective = if (host.jobs.isNotEmpty()) {
        host
    } else {
        host.copy(
            jobs = buttonStates(
                kind, gate, signatureField.takeIf { host.signed }, locked,
                continueLabel = null, yesLabel = null, noLabel = null,
            ),
        )
    }
    val focus = remember { FocusRequester() }
    // A hardware keyboard works without a tap first; failing to take focus only loses the shortcut.
    LaunchedEffect(state) { runCatching { focus.requestFocus() } }
    Column(
        modifier
            .fillMaxSize()
            .focusRequester(focus)
            .onPreviewKeyEvent { event ->
                val press = event.type == KeyEventType.KeyDown &&
                    (event.key == Key.Enter || event.key == Key.NumPadEnter) &&
                    (event.isCtrlPressed || event.isMetaPressed)
                if (press && kind == StepKind.CONTINUE && effective.jobs[ButtonJob.CONTINUE]?.enabled == true) {
                    effective.onJob(ButtonJob.CONTINUE)
                    true
                } else {
                    false
                }
            }
            .focusable()
            .testTag(STEP_FORM_TAG),
    ) {
        if (buttonBar != null) {
            FormDocumentView(state, effective.copy(footerMode = FooterMode.FLOW), Modifier.weight(1f))
            StepButtonBar(
                kind = kind,
                jobs = effective.jobs,
                style = buttonBar,
                signed = effective.signed,
                guardSurface = effective.guardSurface,
                onJob = effective.onJob,
                back = back,
                stop = stop,
                compact = compact,
            )
        } else {
            FormDocumentView(state, effective.copy(footerMode = FooterMode.STICKY), Modifier.weight(1f))
        }
    }
}
