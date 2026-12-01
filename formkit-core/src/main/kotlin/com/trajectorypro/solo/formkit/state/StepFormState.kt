package com.trajectorypro.solo.formkit.state

import com.trajectorypro.solo.formkit.model.DefaultSourceMode
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.ParameterDefaultSource
import com.trajectorypro.solo.formkit.model.TextInputBlock
import com.trajectorypro.solo.formkit.model.TextareaBlock
import com.trajectorypro.solo.formkit.model.TimerBlock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How the e-signature block feeds the gate. */
sealed interface SignatureMode {
    /** Solo (D4): the phone's screen lock is checked on button press, so the gate sees a complete draft. */
    object DeviceLock : SignatureMode

    /** The host owns a credential draft (exact reference behaviour); `null` is no draft yet. */
    data class Draft(val draft: SignatureDraft?) : SignatureMode
}

/** The fixed draft DeviceLock feeds the gate. Never shown, stored or sent. */
private val DEVICE_LOCK_DRAFT = SignatureDraft("device-lock", "device-lock")

/**
 * Seed values for a newly entered step (spec H.4 layers 1 and 2): the static `defaultSource`
 * literal of every field in the desktop rows (property and input sources contribute nothing),
 * then [prefill] verbatim on top.
 */
fun seedValues(doc: FormDocument, prefill: FormValues?): FormValues {
    val seeded = LinkedHashMap<String, FieldValue>()
    fun literal(name: String, source: ParameterDefaultSource?) {
        if (name.isEmpty() || source == null || source.mode != DefaultSourceMode.STATIC) return
        seeded[name] = FieldValue.Text(source.value)
    }
    for (section in doc.sections) for (row in section.rows) for (block in row.blocks) {
        when (block) {
            is TextInputBlock -> literal(block.fieldName, block.defaultSource)
            is TextareaBlock -> literal(block.fieldName, block.defaultSource)
            is TimerBlock -> literal(block.fieldName, block.defaultSource)
            else -> {}
        }
    }
    if (prefill != null) seeded.putAll(prefill)
    return seeded
}

/**
 * The state of one step instance's form: values, wall-clock timers and the continuously derived
 * gate (design calls D3, D4, D5). Create one per step instance; it starts every timer of the
 * document's desktop rows at once, hidden ones included (spec P.1).
 *
 * **Thread contract:** the mutators ([edit], [setValues], [tick], [stopTimer]) are meant to be
 * called from one thread, the UI thread. They are `@Synchronized` so a stray second caller cannot
 * corrupt the state, but event order across threads is then up to the callers. [onEvent] runs on
 * the calling thread, inside the lock, so it must not block, and may call back into this state
 * (the lock is re-entrant). The `StateFlow`s are safe to collect from any thread.
 *
 * Events follow the reference renderer: [edit] emits `FieldChange` then `Validation`; a timer
 * settling emits `TimerState`, `Validation` (values as they were), `FieldChange` (the seconds as
 * text) and `Validation` again (values with the seconds).
 */
class StepFormState(
    val stepInstanceId: String,
    val document: FormDocument,
    initialValues: FormValues,
    private val clock: FormClock,
    val signatureMode: SignatureMode = SignatureMode.DeviceLock,
    private val onEvent: (FormEvent) -> Unit = {},
) {
    private val timerBlocks: List<TimerBlock> = buildList {
        val seen = HashSet<String>()
        for (section in document.sections) for (row in section.rows) for (block in row.blocks) {
            if (block is TimerBlock && seen.add(block.id)) add(block)
        }
    }

    private val _values = MutableStateFlow(initialValues)
    private val _settled = MutableStateFlow<Set<String>>(emptySet())
    private val _timers = MutableStateFlow<Map<String, TimerRun>>(emptyMap())
    private val _gate = MutableStateFlow(Gate(true, emptyList()))

    /** Current field values. The signature draft is never in here. */
    val values: StateFlow<FormValues> get() = _values

    /** Field names of the timers that have elapsed or been stopped. */
    val settledTimers: StateFlow<Set<String>> get() = _settled

    /** Every timer's run by block id. Display with `timerDisplay(block, run, clock time)`. */
    val timers: StateFlow<Map<String, TimerRun>> get() = _timers

    /** The completion gate, recomputed on every change (D3). */
    val gate: StateFlow<Gate> get() = _gate

    init {
        _gate.value = currentGate()
        val now = clock.nowMs()
        _timers.value = timerBlocks.associate { it.id to TimerRun(now, null) }
        for (t in timerBlocks) emit(FormEvent.TimerState(t.fieldName, TimerPhase.RUNNING, 0))
    }

    /** The clock this state runs on, for display code that needs the current time. */
    fun nowMs(): Long = clock.nowMs()

    /** An operator edit: stores the value, emits `FieldChange` then `Validation`. */
    @Synchronized
    fun edit(fieldName: String, value: FieldValue) {
        _values.value = _values.value + (fieldName to value)
        _gate.value = currentGate()
        emit(FormEvent.FieldChange(fieldName, value))
        emitValidation()
    }

    /** Host edits replace all values. Emits nothing; the gate still follows. */
    @Synchronized
    fun setValues(values: FormValues) {
        _values.value = values
        _gate.value = currentGate()
    }

    /** Settles every running timer whose time is up, in document order. Call about once a second. */
    @Synchronized
    fun tick() {
        val now = clock.nowMs()
        for (t in timerBlocks) {
            val run = _timers.value[t.id] ?: continue
            if (run.settledSeconds != null) continue
            if (elapsedSeconds(run, t.durationSeconds, now) >= t.durationSeconds) {
                settle(t, run, t.durationSeconds, TimerPhase.ELAPSED)
            }
        }
    }

    /** The operator's Stop: settles a running timer at the seconds elapsed now. A settled timer is final. */
    @Synchronized
    fun stopTimer(blockId: String) {
        val t = timerBlocks.firstOrNull { it.id == blockId } ?: return
        val run = _timers.value[blockId] ?: return
        if (run.settledSeconds != null) return
        settle(t, run, elapsedSeconds(run, t.durationSeconds, clock.nowMs()), TimerPhase.STOPPED)
    }

    /** A job button was pressed: reports `Job` to the host's listener (spec V.1). */
    @Synchronized
    fun reportJob(blockId: String, job: com.trajectorypro.solo.formkit.model.ButtonJob) = emit(FormEvent.Job(blockId, job))

    /** A job-less button was pressed: reports `Action` with its authored output value (spec V.1). */
    @Synchronized
    fun reportAction(blockId: String, outputValue: String) = emit(FormEvent.Action(blockId, outputValue))

    private fun settle(t: TimerBlock, run: TimerRun, seconds: Int, phase: TimerPhase) {
        _timers.value = _timers.value + (t.id to run.copy(settledSeconds = seconds))
        emit(FormEvent.TimerState(t.fieldName, phase, seconds))
        _settled.value = _settled.value + t.fieldName
        _gate.value = currentGate()
        emitValidation()
        val value = FieldValue.Text(seconds.toString())
        _values.value = _values.value + (t.fieldName to value)
        _gate.value = currentGate()
        emit(FormEvent.FieldChange(t.fieldName, value))
        emitValidation()
    }

    private fun currentGate(): Gate {
        val draft = when (signatureMode) {
            SignatureMode.DeviceLock -> DEVICE_LOCK_DRAFT
            is SignatureMode.Draft -> signatureMode.draft
        }
        return computeValidation(document, _values.value, _settled.value, draft)
    }

    private fun emitValidation() {
        val g = _gate.value
        emit(FormEvent.Validation(g.ok, g.missing))
    }

    private fun emit(event: FormEvent) = onEvent(event)
}
