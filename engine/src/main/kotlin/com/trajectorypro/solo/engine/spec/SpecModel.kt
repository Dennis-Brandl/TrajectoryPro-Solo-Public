package com.trajectorypro.solo.engine.spec

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// 1:1 port of MissionEngine/src/spec/types.ts (workflow document types), snake_case wire names
// kept via @SerialName. Required TS fields default to ""/empty so that invalid fixtures decode;
// the validator inspects `raw` for the real presence/type rules. The *_config classes live in
// SpecConfigs.kt.
//
// `raw`: every spec object carries the JsonObject it was decoded from. It is a @Transient var
// (never serialized) populated by SpecJson after decoding. The default is an empty object.

/** Implemented by every spec class that carries its source JSON. */
interface HasRaw {
    var raw: JsonObject
}

@Serializable
data class WorkflowConnection(
    @SerialName("from_step_id") val fromStepId: String = "",
    @SerialName("to_step_id") val toStepId: String = "",
    val condition: String? = null,
    @SerialName("connection_id") val connectionId: String? = null,
    @SerialName("source_handle_id") val sourceHandleId: String? = null,
    val waypoints: List<Point>? = null,
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

@Serializable
data class PropertyEntrySpecification(val name: String = "", val value: String = "") : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

/** types.ts `ParameterSpecification` (spec calls it InputParameter). */
@Serializable
data class InputParameter(
    val id: String = "",
    val oid: String? = null,
    val description: String? = null,
    @SerialName("default_value") val defaultValue: String = "",
    /** 'literal' | 'property' */
    @SerialName("value_type") val valueType: String? = null,
    @SerialName("json_schema") val jsonSchema: String? = null,
    val entries: List<PropertyEntrySpecification>? = null,
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

/** types.ts `OutputParameterSpecification`. */
@Serializable
data class OutputParameter(
    val id: String = "",
    val oid: String? = null,
    val description: String? = null,
    val target: String? = null,
    val entries: List<PropertyEntrySpecification>? = null,
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

/** types.ts `PropertySpecification`. */
@Serializable
data class ValueProperty(
    val name: String = "",
    val oid: String? = null,
    val entries: List<PropertyEntrySpecification> = emptyList(),
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

/** types.ts `ResourceCommandSpecification`. */
@Serializable
data class ResourceCommand(
    val oid: String? = null,
    /** 'Acquire' | 'Release' | 'Acquire Pool Amount' | 'Release Pool Amount' | 'Send' | 'Receive' | 'Synchronize' */
    @SerialName("command_type") val commandType: String = "",
    @SerialName("resource_name") val resourceName: String = "",
    /** 'workflow' | 'environment' */
    @SerialName("resource_source_type") val resourceSourceType: String? = null,
    @SerialName("resource_source_oid") val resourceSourceOid: String? = null,
    val amount: Double? = null,
    @SerialName("amount_property") val amountProperty: String? = null,
    /** Spec 2026-11-27, Synchronize only: partners that must arrive before all continue (≥ 2). Omitted = 2. */
    val partners: Double? = null,
    /** Synchronize only: property key the partner count is read from when the step first reaches the SYNC; wins over [partners]. */
    @SerialName("partners_property") val partnersProperty: String? = null,
    val target: String? = null,
    val source: String? = null,
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

/** types.ts `ResourcePropertySpecification`. */
@Serializable
data class ResourceProperty(
    val name: String = "",
    @SerialName("resource_type") val resourceType: String = "",
    /** 'workflow' | 'environment' */
    val scope: String? = null,
    @SerialName("use_limit") val useLimit: Double? = null,
    val description: String? = null,
    val names: List<String>? = null,
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

@Serializable
data class ActionServerSpecification(
    val name: String = "",
    val uri: String = "",
    val description: String? = null,
    @SerialName("connection_type") val connectionType: String = "",
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

@Serializable
data class IncludedAction(
    @SerialName("action_oid") val actionOid: String? = null,
    val oid: String? = null,
    @SerialName("action_name") val actionName: String = "",
    @SerialName("action_library") val actionLibrary: String? = null,
) {
    /** Roster oid spelling varies by producer: consumers read `action_oid ?: oid`. */
    val effectiveOid: String? get() = actionOid ?: oid
}

/** types.ts `MasterEnvironmentSpecification`. */
@Serializable
data class EnvironmentSpecification(
    @SerialName("local_id") val localId: String = "",
    val oid: String = "",
    val description: String? = null,
    val version: String = "",
    @SerialName("last_modified_date") val lastModifiedDate: String = "",
    @SerialName("library_name") val libraryName: String? = null,
    @SerialName("included_actions") val includedActions: List<IncludedAction>? = null,
    @SerialName("value_property_specifications") val valuePropertySpecifications: List<ValueProperty>? = null,
    @SerialName("action_property_specifications") val actionPropertySpecifications: List<ValueProperty>? = null,
    @SerialName("resource_property_specifications") val resourcePropertySpecifications: List<ResourceProperty>? = null,
    @SerialName("action_server_specifications") val actionServerSpecifications: List<ActionServerSpecification>? = null,
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

@Serializable
data class MasterWorkflowStep(
    @SerialName("local_id") val localId: String = "",
    val oid: String = "",
    val description: String? = null,
    val version: String = "",
    @SerialName("last_modified_date") val lastModifiedDate: String = "",
    /** Raw wire string; resolve with [canonicalStepType]. */
    @SerialName("step_type") val stepType: String = "",
    val position: Point? = null,
    @SerialName("input_parameter_specifications") val inputParameterSpecifications: List<InputParameter>? = null,
    @SerialName("output_parameter_specifications") val outputParameterSpecifications: List<OutputParameter>? = null,
    @SerialName("value_property_specifications") val valuePropertySpecifications: List<ValueProperty>? = null,
    @SerialName("resource_command_specifications") val resourceCommandSpecifications: List<ResourceCommand>? = null,
    /** `FormLayoutExportEntry[] | Record<string, unknown>`; kept as raw JSON (see FormLayoutExportEntry). */
    @SerialName("form_layout_config") val formLayoutConfig: JsonElement? = null,
    /** v2 FormDocument (schemaVersion 5.0 envelope) — treated structurally. */
    @SerialName("form_document") val formDocument: JsonObject? = null,
    @SerialName("yes_no_config") val yesNoConfig: YesNoConfig? = null,
    @SerialName("button_bar") val buttonBar: ButtonBar? = null,
    @SerialName("allow_back") val allowBack: Boolean? = null,
    @SerialName("allow_stop") val allowStop: Boolean? = null,
    @SerialName("script_config") val scriptConfig: ScriptConfig? = null,
    @SerialName("gate_config") val gateConfig: GateConfig? = null,
    @SerialName("action_property_bindings") val actionPropertyBindings: List<ActionPropertyBinding>? = null,
    @SerialName("select1_config") val select1Config: Select1Config? = null,
    @SerialName("action_proxy_config") val actionProxyConfig: ActionProxyConfig? = null,
    @SerialName("try_specifications") val trySpecifications: List<TrySpecification>? = null,
    @SerialName("catch_id") val catchId: String? = null,
    @SerialName("return_config") val returnConfig: ReturnConfig? = null,
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())

    /** Canonical step type, or null when [stepType] is not a valid literal. */
    val type: StepType? get() = canonicalStepType(stepType)
}

@Serializable
data class MasterWorkflowSpecification(
    @SerialName("local_id") val localId: String = "",
    val oid: String = "",
    val description: String? = null,
    val version: String = "",
    @SerialName("last_modified_date") val lastModifiedDate: String = "",
    val schemaVersion: String? = null,
    val state: String? = null,
    /** 'flowchart' | 'bpmn' | 'isa88' */
    @SerialName("display_style") val displayStyle: String? = null,
    val steps: List<MasterWorkflowStep> = emptyList(),
    val connections: List<WorkflowConnection> = emptyList(),
    @SerialName("try_specifications") val trySpecifications: List<WorkflowTrySpecification>? = null,
    @SerialName("starting_parameter_specifications") val startingParameterSpecifications: List<InputParameter>? = null,
    @SerialName("output_parameter_specifications") val outputParameterSpecifications: List<OutputParameter>? = null,
    @SerialName("value_property_specifications") val valuePropertySpecifications: List<ValueProperty>? = null,
    @SerialName("resource_command_specifications") val resourceCommandSpecifications: List<ResourceCommand>? = null,
    @SerialName("resource_property_specifications") val resourcePropertySpecifications: List<ResourceProperty>? = null,
    @SerialName("environment_specifications") val environmentSpecifications: List<EnvironmentSpecification>? = null,
    val children: List<ChildWorkflowExport>? = null,
    val viewport: Viewport? = null,
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}

/**
 * types.ts `ChildWorkflowExport` = MasterWorkflowSpecification + `parentChildSpecId`.
 * Kotlin has no structural extension of a data class, so the fields are repeated here.
 */
@Serializable
data class ChildWorkflowExport(
    @SerialName("local_id") val localId: String = "",
    val oid: String = "",
    val description: String? = null,
    val version: String = "",
    @SerialName("last_modified_date") val lastModifiedDate: String = "",
    val schemaVersion: String? = null,
    val state: String? = null,
    @SerialName("display_style") val displayStyle: String? = null,
    val steps: List<MasterWorkflowStep> = emptyList(),
    val connections: List<WorkflowConnection> = emptyList(),
    @SerialName("try_specifications") val trySpecifications: List<WorkflowTrySpecification>? = null,
    @SerialName("starting_parameter_specifications") val startingParameterSpecifications: List<InputParameter>? = null,
    @SerialName("output_parameter_specifications") val outputParameterSpecifications: List<OutputParameter>? = null,
    @SerialName("value_property_specifications") val valuePropertySpecifications: List<ValueProperty>? = null,
    @SerialName("resource_command_specifications") val resourceCommandSpecifications: List<ResourceCommand>? = null,
    @SerialName("resource_property_specifications") val resourcePropertySpecifications: List<ResourceProperty>? = null,
    @SerialName("environment_specifications") val environmentSpecifications: List<EnvironmentSpecification>? = null,
    val children: List<ChildWorkflowExport>? = null,
    val viewport: Viewport? = null,
    val parentChildSpecId: String? = null,
) : HasRaw {
    @Transient override var raw: JsonObject = JsonObject(emptyMap())
}
