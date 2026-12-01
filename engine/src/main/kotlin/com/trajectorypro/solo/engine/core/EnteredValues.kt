package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One form field of a step: what History calls it and whether its value is hidden. */
private class Field(val label: String, val secret: Boolean)

private const val MASK = "••••••"
private val NOT_SHOWN = setOf("esignature", "button", "timer")

/**
 * The step's form fields by `fieldName`, in form order: every object under the step's `form_layout_config` or
 * `form_document` with a string `fieldName` (v1 elements and v2 blocks alike; the first one met wins).
 */
private fun fieldsOf(step: MasterWorkflowStep?): Map<String, Field> {
    val out = LinkedHashMap<String, Field>()
    fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    fun walk(e: JsonElement?) {
        when (e) {
            is JsonObject -> {
                val name = str(e, "fieldName")
                if (!name.isNullOrEmpty() && name !in out) {
                    val type = str(e, "type").orEmpty()
                    if (type !in NOT_SHOWN) {
                        val label = str(e, "label")?.takeIf { it.isNotBlank() } ?: name
                        out[name] = Field(label, str(e, "inputMode") == "password" || str(e, "inputType") == "password")
                    }
                }
                e.values.forEach(::walk)
            }
            is JsonArray -> e.forEach(::walk)
            else -> Unit
        }
    }
    step?.raw?.let { walk(it["form_layout_config"]); walk(it["form_document"]) }
    return out
}

/** A submitted value as text: a list joined with commas; null when nothing was entered. */
private fun text(v: JsonElement): String? = when (v) {
    is JsonNull -> null
    is JsonPrimitive -> when {
        !v.isString && v.content == "true" -> "Yes"
        !v.isString && v.content == "false" -> "No"
        else -> v.content.takeIf { it.isNotEmpty() }
    }
    is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.content }
        .filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }?.joinToString(", ")
    is JsonObject -> v.toString()
}

/**
 * What the operator entered on [step]'s form, for History: `{label: text}` in form order, bound to an output
 * parameter or not. A password shows as dots; an empty field, a signature, a timer and a field the form does not
 * define are left out. Null when nothing is left.
 */
internal fun enteredValues(step: MasterWorkflowStep?, values: Map<String, JsonElement>): JsonObject? {
    val out = LinkedHashMap<String, JsonElement>()
    for ((name, field) in fieldsOf(step)) {
        val t = values[name]?.let(::text) ?: continue
        val key = if (field.label in out) "${field.label} ($name)" else field.label
        out[key] = JsonPrimitive(if (field.secret) MASK else t)
    }
    return out.takeIf { it.isNotEmpty() }?.let(::JsonObject)
}
