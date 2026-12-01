package com.trajectorypro.solo.formkit.state

import com.trajectorypro.solo.formkit.model.ButtonJob

enum class TimerPhase(val key: String) { RUNNING("running"), STOPPED("stopped"), ELAPSED("elapsed") }

/**
 * The events the form reports to its host (spec V.1; `complete` and `decision` belong to the host's
 * own chrome and are not here). [Signature] carries no credentials, ever.
 */
sealed interface FormEvent {
    data class FieldChange(val fieldName: String, val value: FieldValue) : FormEvent
    data class TimerState(val fieldName: String, val state: TimerPhase, val elapsedSeconds: Int) : FormEvent
    data class Signature(val blockId: String) : FormEvent
    data class Job(val blockId: String, val job: ButtonJob) : FormEvent
    data class Action(val blockId: String, val outputValue: String) : FormEvent
    data class Validation(val ok: Boolean, val missing: List<String>) : FormEvent
}
