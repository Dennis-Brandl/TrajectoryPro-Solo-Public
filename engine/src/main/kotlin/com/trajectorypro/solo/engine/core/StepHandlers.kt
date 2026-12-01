package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.FormElement
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.SpecJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

// Port of the screen parts of core/step-handlers.ts (getFormElements, handleUserAction) and of
// core/back-target.ts. Later tasks add here: handleSelect1 (Task 8), executeScript /
// commitScriptOutputs / repeating-script and gate helpers (Tasks 8, 10); activateCatchStep is in TryCatch.kt.

/** types.ts `RoutingResult` — stored per step in `engine_state.routingContext` (C.5). */
data class RoutingResult(
    val conditionValue: String? = null,
    val connectionId: String? = null,
    val sourceHandleId: String? = null,
    val excludeUnconditional: Boolean? = null,
) {
    fun toJson(): JsonObject = JsonObject(LinkedHashMap<String, JsonElement>().apply {
        conditionValue?.let { put("conditionValue", JsonPrimitive(it)) }
        connectionId?.let { put("connectionId", JsonPrimitive(it)) }
        sourceHandleId?.let { put("sourceHandleId", JsonPrimitive(it)) }
        excludeUnconditional?.let { put("excludeUnconditional", JsonPrimitive(it)) }
    })

    companion object {
        fun fromJson(e: JsonElement?): RoutingResult? {
            val o = e as? JsonObject ?: return null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return RoutingResult(s("conditionValue"), s("connectionId"), s("sourceHandleId"),
                (o["excludeUnconditional"] as? JsonPrimitive)?.booleanOrNull)
        }
    }
}

private fun decodeElements(a: JsonElement?): List<FormElement> =
    (a as? JsonArray)?.mapNotNull { e ->
        runCatching { SpecJson.json.decodeFromJsonElement(FormElement.serializer(), e) }.getOrNull()
    } ?: emptyList()

/**
 * step-handlers.ts `getFormElements` (C.6.5): `form_layout_config` when present (array -> FIRST
 * entry's elements; object with `elements`; anything else -> none), else the v2 `form_document`
 * blocks that carry a non-empty string `fieldName`.
 */
fun getFormElements(step: MasterWorkflowStep): List<FormElement> {
    val config = step.formLayoutConfig
    if (config != null && config !is kotlinx.serialization.json.JsonNull) {
        return when (config) {
            is JsonArray -> (config.firstOrNull() as? JsonObject)?.let { decodeElements(it["elements"]) } ?: emptyList()
            is JsonObject -> if ("elements" in config) decodeElements(config["elements"]) else emptyList()
            else -> emptyList()
        }
    }
    val sections = step.formDocument?.get("sections") as? JsonArray ?: return emptyList()
    val out = ArrayList<FormElement>()
    for (section in sections) {
        val rows = (section as? JsonObject)?.get("rows") as? JsonArray ?: continue
        for (row in rows) {
            val blocks = (row as? JsonObject)?.get("blocks") as? JsonArray ?: continue
            for (block in blocks) {
                val b = block as? JsonObject ?: continue
                fun str(k: String) = (b[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val fieldName = str("fieldName")?.takeIf { it.isNotEmpty() } ?: continue
                out.add(FormElement(
                    type = str("type")?.takeIf { it.isNotEmpty() } ?: "textInput",
                    fieldName = fieldName, label = str("label"), outputParameter = str("outputParameter"),
                ))
            }
        }
    }
    return out
}

/**
 * step-handlers.ts `handleUserAction` (C.4.3 step 10). The branch is chosen by `step_type` AS
 * WRITTEN (not canonicalized). [UserAction.formValues] null = not given; `{}` is given (truthy
 * in the reference) and simply captures nothing.
 */
internal fun handleUserAction(step: MasterWorkflowStep, action: UserAction, props: PropertyStore): RoutingResult {
    when (step.stepType) {
        "YES_NO" -> {
            action.formValues?.let { props.captureFormOutputs(getFormElements(step), it, step.outputParameterSpecifications) }
            return RoutingResult(
                conditionValue = action.buttonOutput, sourceHandleId = action.buttonOutput ?: "", excludeUnconditional = true,
            )
        }
        "USER_INTERACTION" -> {
            action.formValues?.let { props.captureFormOutputs(getFormElements(step), it, step.outputParameterSpecifications) }
            if (action.action == "button_press") return RoutingResult(conditionValue = action.buttonOutput)
            return RoutingResult()
        }
    }
    return RoutingResult()
}

// ── back-target.ts (fixed button row, C.7.1). Back itself is GoBack.kt. ──

private val SCREEN_TYPES = setOf("USER_INTERACTION", "YES_NO")
private val BREAK_TYPES = setOf("START", "PARALLEL", "WAIT ALL", "WAIT ANY", "WORKFLOW PROXY")

/** back-target.ts `carriedBackTarget`; [fromType] is the canonical wire string. */
internal fun carriedBackTarget(fromType: String, fromOid: String, fromCarry: String?, routedCount: Int): String? {
    if (routedCount > 1) return null
    if (fromType in BREAK_TYPES) return null
    if (fromType in SCREEN_TYPES) return fromOid
    return fromCarry
}

internal fun isScreenType(type: String): Boolean = type in SCREEN_TYPES
internal fun isJoinType(type: String): Boolean = type == "WAIT ALL" || type == "WAIT ANY"
