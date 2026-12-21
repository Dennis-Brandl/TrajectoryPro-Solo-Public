package com.trajectorypro.solo.run

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.trajectorypro.solo.engine.core.INSTANCE_BUSY
import com.trajectorypro.solo.engine.core.SignatureCodes
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.isUserWaiting
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.state.toSubmitJson
import com.trajectorypro.solo.formkit.state.typedValues
import com.trajectorypro.solo.formkit.ui.DefaultImageResolver
import com.trajectorypro.solo.formkit.ui.ImageResolver
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.running.RunControl
import com.trajectorypro.solo.running.controlToast
import com.trajectorypro.solo.running.reasonToSend
import com.trajectorypro.solo.shell.Routes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * The run screen's session (design calls P3–P5, P8, P9, P14, P15): which step shows, its form state, and every
 * answer. The run comes from [savedState]'s route arguments (`instanceId`, `step`).
 *
 * - **Reads:** on every `changes` emission (and after every answer) the run is re-read, one read at a time, the
 *   newest request winning. The shown step's [StepView] is replaced each time, so an answer always carries the
 *   latest activation token; its [StepFormState] is kept while the activation is the same ([sameActivation]).
 * - **Answers:** one at a time. A press while [RunUi.Step.locked] does nothing; the lock is set before the press
 *   returns, so a double tap sends one submit. An answered activation is never shown or answered again.
 * - **Drafts / signatures:** through [drafts] and [signatures] (null = none / signing unavailable).
 *
 * Every method is called on the main thread.
 */
class RunViewModel(
    private val gateway: RunGateway,
    private val library: LibraryGateway,
    private val drafts: Drafts?,
    private val signatures: SignatureFlow?,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val _ui = MutableStateFlow<RunUi>(RunUi.Loading)
    val ui: StateFlow<RunUi> = _ui

    private val _title = MutableStateFlow(RunTitle("", ""))

    /** The run's label and workflow name as last read (the state screens' title); empty until the first read finds them. */
    val title: StateFlow<RunTitle> = _title

    private val _places = MutableStateFlow(SwitchPlaces())

    /** The switcher of the Waiting / Working / resource-wait screens; empty on every other screen (a step has its own). */
    val places: StateFlow<SwitchPlaces> = _places

    /** The run on screen. */
    val shownInstanceId: String get() = instanceId

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** Toasts. "Step changed" ones are followed by a reload. */
    val notices: SharedFlow<String> = _notices

    private val instanceId: String get() = savedState.get<String>(Routes.ARG_INSTANCE_ID).orEmpty()
    private var requested: String?
        get() = savedState[Routes.ARG_STEP]
        set(v) { savedState[Routes.ARG_STEP] = v }

    private var slot: FormSlot? = null
    private val answered = HashSet<Activation>()
    private var inFlight = false
    private var controlInFlight = false
    private var status: String? = null
    private var signatureError: String? = null
    private var readiness = SignReadiness(null, null)
    private var followOn: Job? = null
    /** The follow-on window's end (uptime ms); a deadline, not the timer job's state, decides it. */
    private var followOnUntil = 0L
    private var preferNewest = false
    private var answeredAt = Long.MIN_VALUE / 2
    private var guardUntil = 0L
    private var resolver: Pair<String, ImageResolver>? = null
    private val reloads = Channel<Unit>(Channel.CONFLATED)

    init {
        viewModelScope.launch { for (u in reloads) reloadSafely() }
        viewModelScope.launch {
            orLogged(TAG, "change feed failed", Unit) { gateway.changes.collect { requestReload() } }
        }
        signatures?.let { sf ->
            viewModelScope.launch {
                orLogged(TAG, "signature readiness failed", Unit) {
                    sf.readiness.collect { readiness = it; republish() }
                }
            }
        }
        requestReload()
    }

    private fun requestReload() { reloads.trySend(Unit) }
    private fun notice(text: String) { _notices.tryEmit(text) }

    // ── reads ──

    private suspend fun reloadSafely() {
        try {
            reload()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "run read failed", e)
            if (_ui.value == RunUi.Loading) _ui.value = RunUi.Failed // a refresh failure keeps what is shown
        }
    }

    private suspend fun reload() {
        val id = instanceId
        val st = gateway.instanceStatus(id)
        if (st == null || st in TERMINAL_STATUSES) {
            val h = gateway.historyOfInstance(id)
            if (id != instanceId) return requestReload()
            h?.let { _title.value = RunTitle(it.runtimeLabel, it.masterName) }
            dropSlot()
            _places.value = SwitchPlaces()
            _ui.value = if (st == null && h == null) RunUi.Gone else RunUi.Finished(st ?: h!!.finalState, h?.id)
            return
        }
        val steps = gateway.activeSteps(id)
        val runs = gateway.liveRuns()
        runs.firstOrNull { it.instanceId == id }?.let { _title.value = RunTitle(it.runtimeLabel, it.masterName) }
        val waiting = steps.filter { it.isUserWaiting && Activation(id, it.stepRowId, it.startedAt) !in answered }
        for (pick in stepCandidates(waiting, requested, preferNewest)) {
            val view = gateway.stepView(id, pick.stepRowId) ?: continue
            if (id != instanceId) return requestReload()
            if (view.activation in answered) continue
            val images = resolverFor(id)
            if (id != instanceId) return requestReload()
            val s = slotFor(view)
            // No suspension from here to the publish. While a new form's draft loaded, the session may have moved on.
            if (id != instanceId || slot !== s || view.activation in answered) {
                if (slot === s && view.activation in answered) dropSlot()
                return requestReload()
            }
            requested = view.stepRowId
            preferNewest = false
            status = st
            followOn?.cancel()
            followOnUntil = 0L
            val live = runs.firstOrNull { it.instanceId == id }
            val waiting = waitingInOrder(runs, view.activation, id, answered)
            val (previous, next) = swipeNeighbours(waiting, id, view.stepRowId)
            _places.value = SwitchPlaces()
            _ui.value = RunUi.Step(
                view, s.form, s.kind, s.bar, images, locked(view), switchTargets(runs, view.activation, answered),
                live?.runtimeLabel.orEmpty(), paused(view), s.signatureField != null,
                shownSignatureError(s), live?.masterName.orEmpty(), st, signatureHint(s), signBlocked(s), s.signatureHeld,
                previous, next, waiting,
            )
            return
        }
        if (id != instanceId) return requestReload()
        dropSlot()
        status = st
        val screen = if (SystemClock.uptimeMillis() < followOnUntil) RunUi.Working else stateScreen(steps)
        // Nothing to do here and nothing timed: name the resources the run is queued for, if any.
        val waits = if (screen == RunUi.Working) orLogged(TAG, "resource waits read failed", emptyList()) { gateway.resourceWaits(id) } else emptyList()
        if (id != instanceId) return requestReload()
        // Queued for a resource, the run on screen says Waiting; the list alone cannot tell (no read per other run).
        val places = waitingInOrder(runs, null, id, answered).map {
            if (waits.isNotEmpty() && it.instanceId == id && it.stepRowId == null && it.stepName == RunCopy.SWITCH_WORKING) {
                it.copy(stepName = RunCopy.SWITCH_WAITING)
            } else it
        }
        val (previous, next) = swipeNeighbours(places, id, null)
        _places.value = SwitchPlaces(places, previous, next)
        _ui.value = if (waits.isNotEmpty()) RunUi.ResourceWait(waits) else screen
    }

    private fun paused(view: StepView) = view.paused || status in PAUSED_STATUSES
    private fun locked(view: StepView) = inFlight || paused(view) || SystemClock.uptimeMillis() < guardUntil

    /** Re-publish the shown step after the lock or the signature error changed. */
    private fun republish() {
        val shown = _ui.value as? RunUi.Step ?: return
        val s = slot ?: return
        if (s.form !== shown.form) return
        _ui.value = shown.copy(
            view = s.view, locked = locked(s.view), signatureError = shownSignatureError(s),
            signatureHint = signatureHint(s), signBlocked = signBlocked(s), signatureHeld = s.signatureHeld,
        )
    }

    /** The device cannot sign (no name, no screen lock): Continue / Yes are disabled on a signature step (P7). */
    private fun signBlocked(s: FormSlot) = s.signatureField != null && readiness.blocked != null

    /** While blocked, the reason; else the last refusal or rejection. */
    private fun shownSignatureError(s: FormSlot): String? =
        if (signBlocked(s)) RunCopy.signatureCopy(readiness.blocked!!) else signatureError

    private fun signatureHint(s: FormSlot): String? =
        readiness.signerName?.takeIf { s.signatureField != null && it.isNotBlank() }
            ?.let { if (s.signatureHeld) RunCopy.signedHint(it) else RunCopy.signatureHint(it) }

    private suspend fun resolverFor(id: String): ImageResolver {
        resolver?.let { (rid, r) -> if (rid == id) return r }
        val r = orLogged<ImageResolver>(TAG, "image resolver failed", DefaultImageResolver) {
            gateway.instanceSpec(id)?.let { library.imageResolverFor(it) } ?: DefaultImageResolver
        }
        resolver = id to r
        return r
    }

    /** The kept form for [view]'s activation, else a new one (the old one's draft saver stops). */
    private suspend fun slotFor(view: StepView): FormSlot {
        slot?.let { s ->
            if (sameActivation(s.activation, s.wasPaused, view)) {
                if (s.activation != view.activation) saveFormStart(view.activation, s.form) // the resume shift re-keys it
                s.activation = view.activation
                s.view = view
                s.wasPaused = view.paused
                return s
            }
        }
        dropSlot()
        val a = view.activation
        val draft = drafts?.let { d -> orLogged(TAG, "draft load failed", null) { d.load(view.stepRowId, view.startedAt) } }
        val s = newFormSlot(view, draft, decodeTimerStart(savedState[KEY_FORM_START], a))
        saveFormStart(a, s.form)
        signatureError = null
        s.saver = startSaver(s)
        slot = s
        // A form arriving while an answer is in flight (a re-read can see the next pass before the submit returns)
        // or right after one ignores presses for a moment.
        if (inFlight || SystemClock.uptimeMillis() - answeredAt < FOLLOW_ON_MS) armGuard()
        return s
    }

    /**
     * The arrival guard (Review Focus 2): the shown form ignores presses for [ARRIVAL_GUARD_MS], so the second tap of
     * a double tap cannot answer the next step or the next loop pass.
     */
    private fun armGuard() {
        guardUntil = SystemClock.uptimeMillis() + ARRIVAL_GUARD_MS
        republish()
        viewModelScope.launch { delay(ARRIVAL_GUARD_MS); republish() }
    }

    private fun dropSlot() {
        slot?.let { s ->
            s.saver?.cancel()
            releaseSignature(s) // a step that left the screen never keeps a signature for a later activation
        }
        slot = null
        signatureError = null
    }

    /** Typed values go to [drafts] about [DRAFT_DELAY_MS] after the last edit (P9); nothing typed deletes it. */
    @OptIn(FlowPreview::class)
    private fun startSaver(s: FormSlot): Job? = drafts?.let { d ->
        viewModelScope.launch {
            s.form.values.drop(1).debounce(DRAFT_DELAY_MS).collect { values ->
                val typed = typedValues(s.seed, values)
                val a = s.activation
                orLogged(TAG, "draft save failed", Unit) {
                    if (typed.isEmpty()) d.delete(a.stepRowId) else d.save(a.stepRowId, a.startedAt, typed.toSubmitJson())
                }
            }
        }
    }

    /**
     * The timers' start is kept in [savedState] for its activation (a [StepFormState] starts them at construction),
     * so a form re-created after process death keeps their wall-clock run ([startClock]).
     */
    private fun saveFormStart(a: Activation, form: StepFormState) {
        encodeTimerStart(a, form)?.let { savedState[KEY_FORM_START] = it }
    }

    // ── answers ──

    /** Continue / Yes / No (P5). */
    fun press(job: ButtonJob) {
        val s = beginAnswer() ?: return
        val enabled = stepJobs(s.kind, s.form.gate.value, s.signatureField, false, signBlocked(s))[job]?.enabled == true
        if (!enabled) return endAnswer()
        signatureError = null
        republish()
        viewModelScope.launch {
            try {
                answer(s, job)
            } finally {
                endAnswer()
            }
        }
    }

    /**
     * A tap on the e-signature block (phone pass): collect the signature now and hold it, so the step's button then
     * submits without asking again. The same holder rules as [answer] apply; signing never answers the step.
     */
    fun sign() {
        val s = beginAnswer() ?: return
        if (s.signatureField == null || s.signatureHeld || signBlocked(s)) return endAnswer()
        signatureError = null
        republish()
        viewModelScope.launch {
            try {
                collectSignature(s)
            } finally {
                endAnswer()
            }
        }
    }

    /** Asks [signatures] for [s]'s signature; false (with the copy under the block) when it was refused. */
    private suspend fun collectSignature(s: FormSlot): Boolean {
        val unavailable = SignResult.Refused(SignatureCodes.UNAVAILABLE)
        val signed = orLogged<SignResult>(TAG, "signature failed", unavailable) { signatures?.sign(s.view) ?: unavailable }
        if (signed is SignResult.Refused) {
            signatureError = RunCopy.signatureCopy(signed.code)
            return false
        }
        s.signatureHeld = true
        return true
    }

    /**
     * A signed press (P8) asks [signatures] once per activation: the signature waits in the holder, so the gateway's
     * busy retries (P3), a press after `The workflow is busy` and one after a failed call all reuse it. The holder
     * entry is released here, and only here: on `Accepted`, on any rejection other than `INSTANCE_BUSY`, and when
     * the step leaves the screen ([dropSlot]).
     */
    private suspend fun answer(s: FormSlot, job: ButtonJob) {
        val signing = s.signatureField != null && job != ButtonJob.NO
        if (signing && !s.signatureHeld && !collectSignature(s)) return
        val action = userActionFor(job, s.form.values.value, s.hasForm)
        val view = s.view // the latest read (the activation token may have moved with a resume)
        when (val out = call { gateway.submit(view, action) }) {
            null -> notice(RunCopy.GENERIC)
            SubmitOutcome.Accepted -> { releaseSignature(s); answered(s, followOn = true) }
            is SubmitOutcome.Rejected -> {
                if (out.code != INSTANCE_BUSY) releaseSignature(s)
                reject(submitRejection(out.code))
            }
        }
    }

    private fun releaseSignature(s: FormSlot) {
        if (!s.signatureHeld) return
        s.signatureHeld = false
        try {
            signatures?.release(s.view)
        } catch (e: Exception) {
            Log.e(TAG, "signature release failed", e)
        }
    }

    /** Back (fixed bar and `backAvailable`): success shows the re-activated earlier step with its prefill. */
    fun back() {
        val s = beginAnswer() ?: return
        if (s.bar == null || !s.view.backAvailable) return endAnswer()
        republish()
        viewModelScope.launch {
            try {
                val view = s.view
                when (val out = call { gateway.back(view) }) {
                    null -> notice(RunCopy.GENERIC)
                    SubmitOutcome.Accepted -> { preferNewest = true; answered(s, followOn = true) }
                    is SubmitOutcome.Rejected -> reject(backRejection(out.code))
                }
            } finally {
                endAnswer()
            }
        }
    }

    /** Stop the whole run from this step (fixed bar and `allowStop`), after the screen's question. */
    fun stopFromStep(reason: String?) {
        val s = beginAnswer() ?: return
        if (s.bar == null || !s.view.allowStop) return endAnswer()
        republish()
        viewModelScope.launch {
            try {
                val view = s.view
                when (val out = call { gateway.stopFromStep(view, reason?.let(::reasonToSend)) }) {
                    null -> notice(RunCopy.GENERIC)
                    SubmitOutcome.Accepted -> answered(s, followOn = false)
                    is SubmitOutcome.Rejected -> reject(stopRejection(out.code))
                }
            } finally {
                endAnswer()
            }
        }
    }

    /** The shown slot when an answer may start now (sets the lock), else null. */
    private fun beginAnswer(): FormSlot? {
        val shown = _ui.value as? RunUi.Step ?: return null
        val s = slot ?: return null
        if (inFlight || shown.locked || s.form !== shown.form || s.activation in answered || locked(s.view)) return null
        inFlight = true
        return s
    }

    private fun endAnswer() {
        inFlight = false
        republish()
    }

    private suspend fun call(block: suspend () -> SubmitOutcome): SubmitOutcome? = orLogged(TAG, "answer failed", null) { block() }

    private fun reject(r: Rejection) {
        when (r) {
            is Rejection.Stay -> notice(r.copy)
            is Rejection.Reload -> { notice(r.copy); requestReload() }
            is Rejection.Signature -> signatureError = r.copy
        }
    }

    /** [s] was answered: hide it at once, never show it again, drop its draft, then follow on (P14). */
    private suspend fun answered(s: FormSlot, followOn: Boolean) {
        answered += s.activation
        answeredAt = SystemClock.uptimeMillis()
        if (slot === s) {
            dropSlot()
            // The switcher stays through the gap before the next read.
            val shown = _ui.value as? RunUi.Step
            _places.value = if (shown != null && shown.view.activation == s.activation) {
                placesAfterAnswer(shown.waiting, s.activation.instanceId, s.activation.stepRowId)
            } else SwitchPlaces()
            _ui.value = RunUi.Working
        } else if (slot != null) {
            armGuard() // the next form was already read while this answer was in flight: guard it from now
        }
        val sameRun = s.activation.instanceId == instanceId // the operator may have switched runs meanwhile
        if (sameRun && requested == s.activation.stepRowId) requested = null
        if (followOn && sameRun) {
            this.followOn?.cancel()
            followOnUntil = SystemClock.uptimeMillis() + FOLLOW_ON_MS
            this.followOn = viewModelScope.launch { delay(FOLLOW_ON_MS + 50); requestReload() } // just past the deadline
        }
        requestReload()
        s.saver?.cancelAndJoin() // no save can land after the delete
        orLogged(TAG, "draft delete failed", Unit) { drafts?.delete(s.activation.stepRowId) }
    }

    // ── run controls ──

    /** A run control from the run screen; [reason] is the raw typed text (Stop and Abort only, P6). */
    fun control(verb: ControlVerb, reason: String?) {
        if (controlInFlight) return
        controlInFlight = true
        val id = instanceId
        viewModelScope.launch {
            try {
                val c = RunControl.entries.first { it.verb == verb }
                val label = (_ui.value as? RunUi.Step)?.runtimeLabel ?: runLabel(id)
                val r = if (c.takesReason) reason?.let(::reasonToSend) else null
                notice(call { gateway.control(id, verb, r) }?.let { controlToast(label, c, it) } ?: "${c.failName} failed")
                requestReload()
            } finally {
                controlInFlight = false
            }
        }
    }

    /** `Continue now` on a timed gate or a repeating script (P15): force-complete with an optional reason. */
    fun continueNow(stepRowId: String, reason: String?) {
        if (controlInFlight) return
        controlInFlight = true
        val id = instanceId
        val name = (_ui.value as? RunUi.Waiting)?.steps?.firstOrNull { it.stepRowId == stepRowId }?.stepName ?: stepRowId
        viewModelScope.launch {
            try {
                when (val out = call { gateway.forceComplete(id, stepRowId, reason?.let(::reasonToSend)) }) {
                    null -> notice(RunCopy.GENERIC)
                    SubmitOutcome.Accepted -> notice(RunCopy.continued(name))
                    is SubmitOutcome.Rejected -> notice(
                        if (out.code == INSTANCE_BUSY) RunCopy.BUSY else out.message.ifBlank { RunCopy.GENERIC },
                    )
                }
                requestReload()
            } finally {
                controlInFlight = false
            }
        }
    }

    /**
     * "Where you are" for [stepRowId] of this run (FormKit H.9): [WhereLoad.Loading], then the list, re-read on every
     * `changes` emission while collected (the screen collects it only while the sheet or panel shows). A failed read
     * is [WhereLoad.Unavailable]; it never touches the step.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun whereYouAre(stepRowId: String): Flow<WhereLoad> {
        val id = instanceId
        return gateway.changes.onStart { emit(Unit) }
            .mapLatest<Unit, WhereLoad> {
                orLogged(TAG, "where you are failed", WhereLoad.Unavailable) { WhereLoad.Loaded(gateway.whereYouAre(id, stepRowId)) }
            }
            .catch { e -> if (e is CancellationException) throw e; Log.e(TAG, "change feed failed", e); emit(WhereLoad.Unavailable) }
            .onStart { emit(WhereLoad.Loading) }
    }

    /** The workflow diagram for [stepRowId], re-read on every change while collected (only while it shows). */
    fun diagram(stepRowId: String): Flow<DiagramLoad> = diagramFlow { id -> gateway.diagram(id, stepRowId) }

    /**
     * The diagram for a run with no step on screen (waiting on gates or scripts, working, queued): the (sub-)workflow
     * holding the run's oldest active step, re-chosen on every change, or the top-level workflow with none. No step is
     * marked current; the screen marks the active ones by their state.
     */
    fun runDiagram(): Flow<DiagramLoad> = diagramFlow { id ->
        val row = diagramAnchor(gateway.activeSteps(id))
        gateway.diagram(id, row)?.let { d -> d.copy(nodes = d.nodes.map { it.copy(current = false) }) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun diagramFlow(read: suspend (instanceId: String) -> com.trajectorypro.solo.engine.core.WorkflowDiagram?): Flow<DiagramLoad> {
        val id = instanceId
        // A diagram that was read stays up when a later read finds none (the run is ending: the screen closes it).
        var last: DiagramLoad? = null
        return gateway.changes.onStart { emit(Unit) }
            .mapLatest<Unit, DiagramLoad> {
                val read = orLogged(TAG, "diagram failed", null) { read(id)?.let { DiagramLoad.Loaded(it) } }
                (read ?: last ?: DiagramLoad.Unavailable).also { if (read != null) last = read }
            }
            .catch { e -> if (e is CancellationException) throw e; Log.e(TAG, "change feed failed", e); emit(DiagramLoad.Unavailable) }
            .onStart { emit(DiagramLoad.Loading) }
    }

    private suspend fun runLabel(id: String): String =
        orLogged(TAG, "live runs failed", id) { gateway.liveRuns().firstOrNull { it.instanceId == id }?.runtimeLabel ?: id }

    /**
     * Show the waiting step [stepRowId] of THIS run (a switcher entry). A switcher entry of another run is not
     * handled here (no-op): the screen navigates to `Routes.run(instanceId, stepRowId)` for it, so the route stays
     * the source of the run.
     */
    fun select(stepRowId: String) {
        val target = (_ui.value as? RunUi.Step)?.others?.firstOrNull { it.stepRowId == stepRowId }
        if (target != null && target.instanceId != instanceId) return
        requested = stepRowId
        preferNewest = false
        requestReload()
    }

    override fun onCleared() {
        slot?.let(::releaseSignature)
    }

    class Factory(
        private val gateway: RunGateway,
        private val library: LibraryGateway,
        private val drafts: Drafts? = null,
        private val signatures: SignatureFlow? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            RunViewModel(gateway, library, drafts, signatures, extras.createSavedStateHandle()) as T
    }

    companion object {
        /** How long after an answer the same run's next user step is waited for before its state shows (P14). */
        const val FOLLOW_ON_MS = 3_000L
        const val DRAFT_DELAY_MS = 300L
        /** How long a form that arrives right after an answer ignores presses (a double tap's second tap). */
        const val ARRIVAL_GUARD_MS = 600L
        private const val KEY_FORM_START = "run.formStart"
        private const val TAG = "Run"
    }
}
