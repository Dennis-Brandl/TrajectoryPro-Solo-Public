package com.trajectorypro.solo.engine.spec

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

// Port of the *_config / form shapes in MissionEngine/src/spec/types.ts.
// Enum-like string fields stay `String?` on purpose: the validator (and conformance fixtures)
// must be able to see out-of-range values instead of failing at decode time.

@Serializable
data class YesNoConfig(
    @SerialName("yes_label") val yesLabel: String? = null,
    @SerialName("no_label") val noLabel: String? = null,
    @SerialName("yes_value") val yesValue: String? = null,
    @SerialName("no_value") val noValue: String? = null,
    /** 'yes' | 'no' | 'none' */
    @SerialName("default_selection") val defaultSelection: String? = null,
)

@Serializable
data class Select1Option(
    val id: String = "",
    val label: String = "",
    /** '==' | '!=' | '<' | '>' | '<=' | '>=' | 'Contains' | 'Not Contains' */
    val operator: String = "",
    val value: String = "",
    /** 'literal' | 'property' */
    @SerialName("value_type") val valueType: String = "literal",
    @SerialName("is_default") val isDefault: Boolean = false,
)

@Serializable
data class Select1Config(
    @SerialName("input_name") val inputName: String? = null,
    /** 'literal' | 'property' */
    @SerialName("input_value_type") val inputValueType: String? = null,
    val options: List<Select1Option>? = null,
)

@Serializable
data class ScriptRepeatConfig(
    @SerialName("cycle_seconds") val cycleSeconds: Double? = null,
    @SerialName("time_limit_seconds") val timeLimitSeconds: Double? = null,
    /** 'error' | 'complete' */
    @SerialName("on_time_limit") val onTimeLimit: String? = null,
)

@Serializable
data class ScriptConfig(
    val language: String? = null,
    val source: String? = null,
    val repeat: ScriptRepeatConfig? = null,
)

@Serializable
data class ActionPropertyBinding(
    @SerialName("parameter_id") val parameterId: String = "",
    @SerialName("environment_oid") val environmentOid: String? = null,
    @SerialName("environment_name") val environmentName: String? = null,
    val property: String = "",
)

const val GATE_MAX_DELAY_SECONDS: Long = 31_449_600L

@Serializable
data class GateConfig(
    @SerialName("cycle_seconds") val cycleSeconds: Double? = null,
    val language: String? = null,
    val source: String? = null,
    @SerialName("action_property_bindings") val actionPropertyBindings: List<ActionPropertyBinding>? = null,
    @SerialName("control_previous_action") val controlPreviousAction: Boolean? = null,
    /** 'condition' | 'timer' | 'condition_or_timer' */
    val mode: String? = null,
    @SerialName("delay_seconds") val delaySeconds: Double? = null,
)

@Serializable
data class ActionProxyConfig(
    @SerialName("action_oid") val actionOid: String = "",
    @SerialName("environment_oid") val environmentOid: String = "",
    @SerialName("timeout_ms") val timeoutMs: Double? = null,
    @SerialName("action_name") val actionName: String? = null,
    @SerialName("environment_name") val environmentName: String? = null,
)

@Serializable
data class TrySpecification(
    /** 'ERROR' | 'ABORT' | 'TIMEOUT' (step level); workflow level adds 'OPERATOR_STOP' | 'OPERATOR_ABORT'. */
    val mode: String = "",
    @SerialName("catch_id") val catchId: String = "",
    @SerialName("release_on_catch") val releaseOnCatch: Boolean? = null,
)

/** types.ts `WorkflowTrySpecification` — identical shape, wider `mode` domain. */
typealias WorkflowTrySpecification = TrySpecification

fun isOperatorMode(m: String): Boolean = m == "OPERATOR_STOP" || m == "OPERATOR_ABORT"

@Serializable
data class ReturnConfig(
    /** 'ABANDON' | 'RESTART' | 'GOTO' | 'RETRY' | 'COMPLETE' */
    val command: String = "",
    /** 'CLEAN' | 'KEEP' */
    @SerialName("restart_mode") val restartMode: String? = null,
    @SerialName("goto_step_oid") val gotoStepOid: String? = null,
)

@Serializable
data class ButtonBar(
    val format: String = "",
    val size: String? = null,
    val color: String? = null,
    @SerialName("yes_color") val yesColor: String? = null,
    @SerialName("no_color") val noColor: String? = null,
)

@Serializable
data class Point(val x: Double = 0.0, val y: Double = 0.0)

@Serializable
data class Viewport(val x: Double = 0.0, val y: Double = 0.0, val zoom: Double = 1.0)

// ── Form layout (legacy `form_layout_config`) ──

@Serializable
data class ParameterDefaultSource(val mode: String = "", val value: String = "")

@Serializable
data class ListItemSource(val mode: String = "", val value: String? = null)

@Serializable
data class ListItem(val label: String = "", val value: String = "")

@Serializable
data class FormContent(val content: String = "", val plainText: String = "")

/**
 * Flat union of the FormElement variants in types.ts (discriminated by [type]).
 * `options` entries are `string | {label,value}` so they stay raw JSON.
 */
@Serializable
data class FormElement(
    val type: String = "",
    val x: Double = 0.0,
    val y: Double = 0.0,
    val width: Double = 0.0,
    val height: Double = 0.0,
    val zIndex: Double? = null,
    val label: String? = null,
    val outputValue: String? = null,
    val deletable: Boolean? = null,
    val placeholder: String? = null,
    val fieldName: String? = null,
    val required: Boolean? = null,
    val outputParameter: String? = null,
    val defaultSource: ParameterDefaultSource? = null,
    val placeholderSource: ParameterDefaultSource? = null,
    val inputMode: String? = null,
    val listItems: List<ListItem>? = null,
    val listSource: ListItemSource? = null,
    val rows: Double? = null,
    val options: List<JsonElement>? = null,
    val fontSize: Double? = null,
    val content: FormContent? = null,
    val thickness: Double? = null,
    val color: String? = null,
    val durationSeconds: Double? = null,
    val direction: String? = null,
    val blockDone: Boolean? = null,
    val src: String? = null,
    val imageOid: String? = null,
    val posterUrl: String? = null,
)

@Serializable
data class FormLayoutExportEntry(
    val deviceType: String = "",
    val canvasWidth: Double = 0.0,
    val canvasHeight: Double = 0.0,
    val elements: List<FormElement> = emptyList(),
)
