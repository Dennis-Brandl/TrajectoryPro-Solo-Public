package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.store.ControlEventRow
import com.trajectorypro.solo.engine.store.HistoryRow
import com.trajectorypro.solo.engine.store.SignatureRow
import com.trajectorypro.solo.engine.store.StepRunRow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The operator app's read models (Plan 5 Task 1). Every one is a plain value read through
// EngineStore.read (committed state, no instance lock); the app re-reads on every change.

/**
 * A step row that is still in play: READY, EXECUTING, any WAITING_* or PAUSED ([MissionEngine.activeSteps]).
 * [stepName] is the step's `local_id`, else its oid. [state] is the raw [StepState] string. With [startedAt],
 * [stepRowId] is the activation token submit / back / stop-from-step take.
 */
data class ActiveStep(
    val stepRowId: String,
    val stepOid: String,
    val stepName: String,
    val stepType: StepType,
    val state: String,
    val contextPath: String,
    val startedAt: Long?,
    val wakeAt: Long?,
)

/**
 * The one definition of "this step waits for the user" (the Running badge, the run-screen switcher and design
 * call P14 all use it): a USER_INTERACTION or YES_NO row in WAITING_USER or PAUSED.
 */
val ActiveStep.isUserWaiting: Boolean
    get() = (stepType == StepType.USER_INTERACTION || stepType == StepType.YES_NO) &&
        (state == StepState.WAITING_USER || state == StepState.PAUSED)

/**
 * A non-terminal run with its [activeSteps] ([MissionEngine.liveRuns]). [hasStopCleanup] / [hasAbortCleanup]: the
 * root spec has an `OPERATOR_STOP` / `OPERATOR_ABORT` workflow try row (Stop now / Abort now availability).
 */
data class LiveRun(
    val instanceId: String,
    val runtimeLabel: String,
    val masterOid: String,
    val masterName: String,
    val masterVersion: String,
    val masterState: String,
    val status: String,
    val queuedAt: Long?,
    val startedAt: Long?,
    val scheduleLabel: String?,
    val hasStopCleanup: Boolean,
    val hasAbortCleanup: Boolean,
    val activeSteps: List<ActiveStep>,
)

/**
 * What the run screen draws for one waiting user step ([MissionEngine.stepView]); the fields follow
 * mission-control-db `inbox.ts` `toTask`.
 * - [formDocument]: [deliveredForm] (null when the step has no `form_document`).
 * - [yesLabel] / [noLabel]: `yes_no_config.yes_label` / `no_label`.
 * - [continueLabel]: the step's `Button` UI parameter, else a legacy form's continue-button label (`continueLabelOf`).
 * - [buttonBar]: the raw `button_bar` JSON (FormKit `barStyleOf` decides fixed vs legacy).
 * - [allowStop]: fixed bar && `allow_stop`. [backAvailable]: fixed bar && `allow_back` && `engine_state.backFrom[stepOid]` is a string.
 * - [prefill]: `engine_state.backPrefill[stepOid]` (the values submitted there before a Back).
 * - [workflowPath]: the sub-workflow names from the root down to the step's workflow ([] at the root).
 * - [paused]: the row is PAUSED (step-level pause); [startedAt] with [stepRowId] is the activation token.
 */
data class StepView(
    val instanceId: String,
    val stepRowId: String,
    val stepOid: String,
    val stepName: String,
    val stepType: StepType,
    val startedAt: Long?,
    val paused: Boolean,
    val formDocument: JsonElement?,
    val yesLabel: String?,
    val noLabel: String?,
    val continueLabel: String?,
    val buttonBar: JsonElement?,
    val allowStop: Boolean,
    val backAvailable: Boolean,
    val prefill: JsonObject?,
    val workflowPath: List<String>,
)

/**
 * [MissionEngine.history]'s filters (design call P12): a null set means any; [limit] newest rows at most.
 * Text search and categories are applied by the app on the summaries.
 */
data class HistoryQuery(
    val finalStates: Set<String>? = null,
    val masterOids: Set<String>? = null,
    val limit: Int = 500,
)

/**
 * One finished run for the History record ([MissionEngine.historyRecord]): the history [row] plus its step runs
 * (by start, then finish), signatures (by `signedAt`) and control events (by `atMs`; Stop / Abort `reason` included).
 */
data class HistoryRecord(
    val row: HistoryRow,
    val stepRuns: List<StepRunRow>,
    val signatures: List<SignatureRow>,
    val controlEvents: List<ControlEventRow>,
)

/**
 * How a run ended ([MissionEngine.runEnding]), read from its runtime_history row: what the scheduler's
 * chain triggers need (Plan 6). [startingParams] are the values the run was created with; [outputs] map
 * each history output entry's `name` to its `value`. A null JSON column reads as an empty map.
 * [startedAt] is the history row's `startedAt` (null for a run that never started a step).
 */
data class RunEnding(
    val finalState: String,
    val startingParams: Map<String, String>,
    val outputs: Map<String, String>,
    val finishedAt: Long,
    val runtimeLabel: String,
    val startedAt: Long?,
) {
    internal companion object {
        /** R18: a missing or JSON-null value is "" (the reference's history `asValues`: null -> ""), else `String(v)`. */
        private fun valueText(v: JsonElement?): String = if (v == null || v is JsonNull) "" else JsValues.stringOf(v)

        fun of(h: HistoryRow): RunEnding {
            val outputs = LinkedHashMap<String, String>()
            h.outputs?.forEach { e ->
                val o = e as? JsonObject ?: return@forEach
                val name = (o["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@forEach
                outputs[name] = valueText(o["value"])
            }
            return RunEnding(
                finalState = h.finalState,
                startingParams = h.startingParams?.mapValues { valueText(it.value) } ?: emptyMap(),
                outputs = outputs,
                finishedAt = h.finishedAt,
                runtimeLabel = h.runtimeLabel,
                startedAt = h.startedAt,
            )
        }
    }
}
