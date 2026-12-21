package com.trajectorypro.solo.run

import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.AnimatedVisibility
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.ui.BarAction
import com.trajectorypro.solo.formkit.ui.FormHost
import com.trajectorypro.solo.formkit.ui.StepForm
import com.trajectorypro.solo.running.ControlConfirmDialog
import com.trajectorypro.solo.running.MAX_REASON_LENGTH
import com.trajectorypro.solo.running.RunControl
import com.trajectorypro.solo.voice.VoiceButton
import com.trajectorypro.solo.voice.VoiceMessage
import com.trajectorypro.solo.voice.rememberSpeechSource
import com.trajectorypro.solo.running.availableControls

/** Below this top-bar width Back sits in the top bar and Stop in ⋯ (FormKit X.11); otherwise both are in the fixed row. */
private val COMPACT_MAX_WIDTH = 600.dp

/** Below this height the step's header (top bar, banners, switcher) scrolls away with the form (I1, landscape). */
private val SHORT_MAX_HEIGHT = 480.dp

/** The form's cap (FormKit H.9), centred. */
private val FORM_MAX_WIDTH = 1088.dp

/**
 * The run screen (spec §7.3, FormKit H.9) over [vm]: the shown step's top bar, paused copy, switcher and form, or
 * the run's state (Waiting / Working / Finished / Gone).
 *
 * - [scriptsUnavailable]: the shared `Scripts can't run…` banner shows here too (workflows with script steps stop
 *   at those steps, so the run screen is where it matters).
 * - [onOpenRun]: a switcher entry of ANOTHER run (the caller navigates, replacing this run's route); a null step is
 *   a run with no waiting user step.
 * - [onHistory]: `View in History`. [onLeave]: back to Running (system Back when the step's Back is not offered).
 *
 * Back and Stop appear exactly once: `compact` (top bar narrower than 600 dp) puts Back in the top bar and Stop in
 * ⋯; otherwise both are in the fixed row. System Back performs the step's Back when it is shown and enabled, else
 * leaves; it never stops a run.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RunScreen(
    vm: RunViewModel,
    scriptsUnavailable: String?,
    onOpenRun: (instanceId: String, stepRowId: String?) -> Unit,
    onHistory: (historyId: String) -> Unit,
    onLeave: () -> Unit,
    onHome: (() -> Unit)? = null,
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(vm) { vm.notices.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() } }
    val title by vm.title.collectAsStateWithLifecycle()

    BoxWithConstraints(Modifier.fillMaxSize().testTag("screen:run")) {
        val compact = maxWidth < COMPACT_MAX_WIDTH
        val wide = maxWidth >= WHERE_PANEL_MIN_WIDTH
        val short = maxHeight < SHORT_MAX_HEIGHT
        when (val u = ui) {
            is RunUi.Step -> StepScreen(vm, u, compact, wide, short, scriptsUnavailable, onOpenRun, onLeave, onHome)
            else -> {
                BackHandler(onBack = onLeave)
                // A run that is still going (waiting on gates or scripts, working, queued) offers its diagram.
                val live = u is RunUi.Waiting || u == RunUi.Working || u is RunUi.ResourceWait
                var diagram by rememberSaveable { mutableStateOf(false) }
                // Loading comes first after a rotation: only a state that has no diagram takes it down.
                if (!live && u != RunUi.Loading) diagram = false
                Column(Modifier.fillMaxSize()) {
                    TopAppBar(
                        modifier = Modifier.testTag("appbar"),
                        navigationIcon = {
                            IconButton(onClick = onLeave, modifier = Modifier.testTag("topbar:leave")) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Running")
                            }
                        },
                        title = {
                            Column {
                                Text(
                                    title.runtimeLabel.ifEmpty { RunCopy.RUN_FALLBACK_TITLE },
                                    Modifier.testTag("run-title"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                if (title.masterName.isNotEmpty()) {
                                    Text(
                                        title.masterName,
                                        Modifier.testTag("run-subtitle"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        actions = { if (live) RunStateMenu(onDiagram = { diagram = true }) },
                    )
                    ScriptsBanner(scriptsUnavailable)
                    // The other runs and waiting steps: the same switcher and swipe as on a form.
                    val places by vm.places.collectAsStateWithLifecycle()
                    val open = { t: SwitchTarget -> openPlace(vm, t, onOpenRun) }
                    if (live) {
                        RunSwitcher(
                            places.waiting, vm.shownInstanceId, null, places.previous, places.next, open,
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                    // Pull down for the diagram, as on a form: the waiting list scrolls, the centred messages are dragged.
                    val pull = rememberPullToDiagram { diagram = true }
                    // A Continue-now reason is open: no swipe and no pull, so what was typed cannot be lost to one.
                    var reasonOpen by remember { mutableStateOf(false) }
                    if (u !is RunUi.Waiting) reasonOpen = false
                    // A pull left half done when the screen under it changed is over.
                    LaunchedEffect(u is RunUi.Waiting, live, reasonOpen) { pull.cancel() }
                    val pullable = when {
                        reasonOpen -> Modifier
                        u is RunUi.Waiting -> Modifier.nestedScroll(pull.connection)
                        live -> Modifier.pullToDiagramDrag(pull)
                        else -> Modifier
                    }
                    val swipeable = if (live) Modifier.testTag("state-swipe").stepSwipe(places.previous, places.next, !reasonOpen, open) else Modifier
                    Box(Modifier.weight(1f).fillMaxWidth().then(swipeable).then(pullable)) {
                        when (u) {
                            RunUi.Loading -> StateMessage(RunCopy.LOADING, "run-loading")
                            RunUi.Failed -> StateMessage(RunCopy.LOAD_FAILED, "run-failed")
                            RunUi.Working -> StateMessage(RunCopy.WORKING, "run-working")
                            is RunUi.ResourceWait -> StateMessage(RunCopy.waitingFor(u.resources), "run-resource-wait")
                            RunUi.Gone -> StateMessage(RunCopy.GONE, "run-gone")
                            is RunUi.Waiting -> WaitingState(u.steps, onAsking = { reasonOpen = it }) { row, reason -> vm.continueNow(row, reason) }
                            is RunUi.Finished -> FinishedState(u, onHistory)
                            is RunUi.Step -> Unit
                        }
                        if (live) PullToDiagramHint(pull)
                    }
                }
                AnimatedVisibility(diagram && live, enter = slideInVertically { -it }, exit = slideOutVertically { -it }) {
                    DiagramScreen(vm, null, title.runtimeLabel, onClose = { diagram = false })
                }
            }
        }
    }
}

/** Open a switcher entry: a step of the run on screen is selected in place; anything else is navigated to. */
private fun openPlace(vm: RunViewModel, t: SwitchTarget, onOpenRun: (String, String?) -> Unit) {
    val row = t.stepRowId
    if (t.instanceId == vm.shownInstanceId && row != null) vm.select(row) else onOpenRun(t.instanceId, row)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun StepScreen(
    vm: RunViewModel,
    u: RunUi.Step,
    compact: Boolean,
    wide: Boolean,
    short: Boolean,
    scriptsUnavailable: String?,
    onOpenRun: (String, String?) -> Unit,
    onLeave: () -> Unit,
    onHome: (() -> Unit)?,
) {
    val view = u.view
    val showBack = u.bar != null && view.backAvailable
    // The engine's allowStop already means "fixed bar && allow_stop"; without a row Stop could only live in ⋯.
    val showStop = view.allowStop
    val stopInMenu = showStop && (compact || u.bar == null)
    // Dialogs and the sheet survive rotation; they belong to the shown step row.
    var askStop by rememberSaveable(view.stepRowId) { mutableStateOf(false) }
    var askAbort by rememberSaveable { mutableStateOf(false) }
    var sheet by rememberSaveable(view.stepRowId) { mutableStateOf(false) }
    var panelHidden by rememberSaveable { mutableStateOf(false) }
    var diagram by rememberSaveable(view.stepRowId) { mutableStateOf(false) }

    BackHandler { if (showBack && !u.locked) vm.back() else onLeave() }

    // In a short window (landscape) the header scrolls away with the form, and is out while the keyboard is up,
    // so the form keeps a usable height (I1).
    val imeUp = WindowInsets.isImeVisible
    CollapsingHeader(
        collapsible = short,
        hidden = imeUp,
        resetKey = view.stepRowId,
        modifier = Modifier.fillMaxSize(),
        header = {
            Column {
                StepHeader(
                    vm, u, compact, showBack, stopInMenu, scriptsUnavailable, onOpenRun,
                    onWhere = { if (wide) panelHidden = !panelHidden else sheet = true },
                    onAbort = { askAbort = true },
                    onStop = { askStop = true },
                    onHome = onHome,
                    onDiagram = { diagram = true },
                )
            }
        },
    ) {
        Row(Modifier.fillMaxSize()) {
            val openTarget = { t: SwitchTarget -> openPlace(vm, t, onOpenRun) }
            val pull = rememberPullToDiagram { diagram = true }
            Box(
                Modifier.weight(1f).fillMaxSize().testTag("step-swipe")
                    .stepSwipe(u.previous, u.next, !u.locked, openTarget)
                    .nestedScroll(pull.connection),
                contentAlignment = Alignment.TopCenter,
            ) {
                PullToDiagramHint(pull)
                StepBody(vm, u, compact, showBack, showStop && u.bar != null, onStop = { askStop = true })
            }
            if (wide && !panelHidden) WhereYouArePanel(vm, view.stepRowId, u.runtimeLabel)
        }
    }

    if (sheet && !wide) WhereYouAreSheet(vm, view.stepRowId, u.runtimeLabel, onDismiss = { sheet = false })
    AnimatedVisibility(diagram, enter = slideInVertically { -it }, exit = slideOutVertically { -it }) {
        DiagramScreen(vm, view.stepRowId, u.runtimeLabel, onClose = { diagram = false })
    }
    if (askStop) {
        StopFromStepDialog(
            u.runtimeLabel,
            onConfirm = { reason -> askStop = false; vm.stopFromStep(reason) },
            onDismiss = { askStop = false },
        )
    }
    if (askAbort) {
        ControlConfirmDialog(
            RunControl.ABORT,
            onConfirm = { reason -> askAbort = false; vm.control(RunControl.ABORT.verb, reason) },
            onDismiss = { askAbort = false },
        )
    }
}

/** The step's top bar, the scripts and paused banners and the switcher. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StepHeader(
    vm: RunViewModel,
    u: RunUi.Step,
    compact: Boolean,
    showBack: Boolean,
    stopInMenu: Boolean,
    scriptsUnavailable: String?,
    onOpenRun: (String, String?) -> Unit,
    onWhere: () -> Unit,
    onAbort: () -> Unit,
    onStop: () -> Unit,
    onHome: (() -> Unit)?,
    onDiagram: () -> Unit,
) {
    val view = u.view
    TopAppBar(
        modifier = Modifier.testTag("appbar"),
        navigationIcon = {
            if (compact && showBack) {
                IconButton(onClick = vm::back, enabled = !u.locked, modifier = Modifier.testTag("topbar:back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
        },
        title = {
            // The workflow on top in the title font, the step under it (phone pass: the user asked for this order).
            Column {
                Text(subtitleOf(u), Modifier.testTag("run-subtitle"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    view.stepName,
                    Modifier.testTag("run-title"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        actions = {
            MoreMenu(
                status = u.status,
                stopInMenu = stopInMenu,
                locked = u.locked,
                onWhere = onWhere,
                onControl = { c ->
                    if (c == RunControl.ABORT) onAbort() else vm.control(c.verb, null)
                },
                onStop = onStop,
                onHome = onHome,
                onDiagram = onDiagram,
            )
        },
    )
    ScriptsBanner(scriptsUnavailable)
    if (u.paused) {
        Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
            Text(
                RunCopy.PAUSED,
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("paused-banner").semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
    RunSwitcher(
        u.waiting, view.instanceId, view.stepRowId, u.previous, u.next,
        onSelect = { t -> openPlace(vm, t, onOpenRun) },
        modifier = Modifier.padding(vertical = 2.dp),
    )
}

/** `{runtimeLabel} · {masterName}`, then ` › {workflowPath}` inside a sub-workflow. */
internal fun subtitleOf(u: RunUi.Step): String {
    val base = listOf(u.runtimeLabel, u.masterName).filter { it.isNotEmpty() }.joinToString(" · ")
    val path = u.view.workflowPath
    return if (path.isEmpty()) base else "$base › ${path.joinToString(" › ")}"
}

/** The form, capped at [FORM_MAX_WIDTH] and centred, with the step's labels on its buttons. */
@Composable
private fun StepBody(vm: RunViewModel, u: RunUi.Step, compact: Boolean, showBack: Boolean, showStop: Boolean, onStop: () -> Unit) {
    val view = u.view
    val speech = rememberSpeechSource()
    // The voice message shows above the form, never inside a field trailing slot (it would squeeze the input).
    var voiceMessage by remember { mutableStateOf<String?>(null) }
    val gate by u.form.gate.collectAsState()
    val signatureField = remember(u.form) {
        u.form.document.sections.flatMap { it.rows }.flatMap { it.blocks }.filterIsInstance<ESignatureBlock>().firstOrNull()?.fieldName
    }
    // The same enabled table as RunViewModel.press (H.5 + P7), plus the step's own labels.
    val jobs = stepJobs(
        u.kind, gate, signatureField.takeIf { u.signed }, u.locked, u.signBlocked, view.continueLabel, view.yesLabel, view.noLabel,
    )
    val host = FormHost(
        imageResolver = u.resolver,
        onJob = vm::press,
        jobs = jobs,
        // Once a tap collected the signature, the buttons read their plain labels (no second "Sign &").
        signed = u.signed && !u.signatureHeld,
        signatureHint = u.signatureHint,
        signatureError = u.signatureError,
        onSign = vm::sign.takeIf { u.signed && !u.signatureHeld && !u.signBlocked && !u.locked },
        signatureDone = u.signatureHeld,
        fieldTrailing = { _, insert -> VoiceButton(speech, insert, onMessage = { voiceMessage = it }) },
    )
    Column(Modifier.widthIn(max = FORM_MAX_WIDTH).fillMaxSize()) {
        voiceMessage?.let { VoiceMessage(it) }
        StepForm(
            state = u.form,
            kind = u.kind,
            buttonBar = u.bar,
            host = host,
            back = if (showBack) BarAction(!u.locked, vm::back) else null,
            stop = if (showStop) BarAction(!u.locked, onStop) else null,
            compact = compact,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            locked = u.locked,
        )
    }
}

@Composable
private fun MoreMenu(
    status: String?,
    stopInMenu: Boolean,
    locked: Boolean,
    onWhere: () -> Unit,
    onControl: (RunControl) -> Unit,
    onStop: () -> Unit,
    onHome: (() -> Unit)?,
    onDiagram: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val controls = availableControls(status.orEmpty(), hasStopCleanup = false, hasAbortCleanup = false)
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("run-menu")) {
            Icon(Icons.Default.MoreVert, contentDescription = "More actions")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            // Phone pass: a way out of a run whose step offers Back (system Back then goes to the earlier step).
            onHome?.let { home ->
                DropdownMenuItem(
                    text = { Text(RunCopy.HOME) },
                    onClick = { open = false; home() },
                    modifier = Modifier.testTag("menu:home"),
                )
            }
            DropdownMenuItem(
                text = { Text(RunCopy.WHERE_YOU_ARE) },
                onClick = { open = false; onWhere() },
                modifier = Modifier.testTag("menu:where"),
            )
            DropdownMenuItem(
                text = { Text(RunCopy.DIAGRAM) },
                onClick = { open = false; onDiagram() },
                modifier = Modifier.testTag("menu:diagram"),
            )
            if (RunControl.PAUSE in controls) {
                DropdownMenuItem(
                    text = { Text(RunControl.PAUSE.label) },
                    onClick = { open = false; onControl(RunControl.PAUSE) },
                    modifier = Modifier.testTag("menu:pause"),
                )
            }
            if (RunControl.RESUME in controls) {
                DropdownMenuItem(
                    text = { Text(RunControl.RESUME.label) },
                    onClick = { open = false; onControl(RunControl.RESUME) },
                    modifier = Modifier.testTag("menu:resume"),
                )
            }
            if (stopInMenu) {
                DropdownMenuItem(
                    text = { Text(RunCopy.STOP_MENU) },
                    onClick = { open = false; onStop() },
                    enabled = !locked,
                    modifier = Modifier.testTag("menu:stop"),
                )
            }
            if (RunControl.ABORT in controls) {
                DropdownMenuItem(
                    text = { Text(RunControl.ABORT.label) },
                    onClick = { open = false; onControl(RunControl.ABORT) },
                    modifier = Modifier.testTag("menu:abort"),
                )
            }
        }
    }
}

/** The ⋯ menu of a run with no step on screen (waiting, working, queued): the diagram. */
@Composable
private fun RunStateMenu(onDiagram: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("run-menu")) {
            Icon(Icons.Default.MoreVert, contentDescription = "More actions")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(RunCopy.DIAGRAM) },
                onClick = { open = false; onDiagram() },
                modifier = Modifier.testTag("menu:diagram"),
            )
        }
    }
}

/** The Stop-from-step question with `Reason (optional)` (P6: at most 500 characters; blank sends none). */
@Composable
private fun StopFromStepDialog(runtimeLabel: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var reason by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("stop-dialog"),
        text = {
            Column {
                Text(RunCopy.stopQuestion(runtimeLabel), Modifier.testTag("stop-question"))
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it.take(MAX_REASON_LENGTH) },
                    label = { Text(RunCopy.REASON) },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("reason"),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(reason) }, modifier = Modifier.testTag("confirm")) {
                Text(RunCopy.STOP_CONFIRM, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("cancel")) { Text(RunCopy.STOP_CANCEL) } },
    )
}

@Composable
private fun ScriptsBanner(reason: String?) {
    reason ?: return
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Text(
            com.trajectorypro.solo.shell.scriptsBannerText(reason),
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("scripts-banner"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}
