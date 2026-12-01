package com.trajectorypro.solo.engine.testkit

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** A conformance fixture (schema: `test-fixture-schema.json` in the reference repo). */
@Serializable
data class Fixture(
    @SerialName("test_id") val testId: String,
    val name: String,
    val category: String,
    val tags: List<String> = emptyList(),
    val workflow: JsonElement,
    val setup: FixtureSetup? = null,
    @SerialName("user_actions") val userActions: List<FixtureUserAction> = emptyList(),
    val expected: FixtureExpected,
)

@Serializable
data class FixtureSetup(
    @SerialName("starting_parameters") val startingParameters: Map<String, JsonElement>? = null,
    @SerialName("initial_properties") val initialProperties: Map<String, JsonElement>? = null,
)

/** Test-side user action; Task 7 maps it to the engine's own `UserAction`. */
@Serializable
data class FixtureUserAction(
    @SerialName("step_oid") val stepOid: String,
    /** submit | button_press | yes | no | fail */
    val action: String,
    @SerialName("form_values") val formValues: Map<String, JsonElement>? = null,
    @SerialName("button_output") val buttonOutput: String? = null,
    @SerialName("failure_mode") val failureMode: String? = null,
    val error: String? = null,
)

@Serializable
data class FixtureTraceEntry(
    @SerialName("step_oid") val stepOid: String,
    val state: String,
    val order: Int? = null,
    @SerialName("after_action") val afterAction: Int? = null,
)

@Serializable
data class FixtureExpected(
    val valid: Boolean,
    @SerialName("error_code") val errorCode: String? = null,
    @SerialName("execution_trace") val executionTrace: List<FixtureTraceEntry>? = null,
    @SerialName("final_properties") val finalProperties: Map<String, JsonElement>? = null,
    @SerialName("workflow_state") val workflowState: String? = null,
)

internal val fixtureJson = Json { ignoreUnknownKeys = true }
