package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.FormElement
import com.trajectorypro.solo.engine.spec.InputParameter
import com.trajectorypro.solo.engine.spec.OutputParameter
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Parameter resolution (spec C.6.3-C.6.5), the pure halves of the reference `PropertyStore`
 * methods in `core/properties.ts`. [PropertyStore] owns the state and delegates here.
 */
object Parameters {
    /**
     * properties.ts `initializeStartingParameters` (C.6.3). A caller-supplied value (by spec id)
     * beats the spec default; a `value_type: "property"` default is resolved through [resolveKey].
     * Each resolved value is also handed to [put] immediately (reference: `store.set(spec.id, ..)`
     * inside the loop), so a later spec's property default can see an earlier starting parameter.
     */
    fun startingParams(
        specs: List<InputParameter>?,
        values: Map<String, String>?,
        resolveKey: (String) -> String,
        put: (String, String) -> Unit,
    ): LinkedHashMap<String, String> {
        val result = LinkedHashMap<String, String>()
        if (specs == null) return result
        for (spec in specs) {
            val resolved = if (values != null && spec.id in values) {
                values.getValue(spec.id)
            } else if (spec.valueType == "property") {
                resolveKey(spec.defaultValue)
            } else {
                spec.defaultValue
            }
            result[spec.id] = resolved
            put(spec.id, resolved)
        }
        return result
    }

    /**
     * properties.ts `resolveInputParameters` (C.6.4). Null [specs] = a step with no input specs has
     * NO inputs. A value of `null` in the result is JavaScript `undefined` (an input spec without
     * `default_value`, non-property type).
     */
    fun resolveInputParameters(specs: List<InputParameter>?, resolveKey: (String) -> String): LinkedHashMap<String, String?> {
        val result = LinkedHashMap<String, String?>()
        if (specs == null) return result
        for (spec in specs) {
            val default = rawDefault(spec)
            result[spec.id] = if (spec.valueType == "property") resolveKey(default ?: "undefined") else default
        }
        return result
    }

    /** `default_value` absent -> undefined (the spec model defaults it to "", so read the raw JSON). */
    private fun rawDefault(spec: InputParameter): String? {
        val raw = spec.raw["default_value"] as? JsonPrimitive
        return when {
            raw == null && spec.raw.isNotEmpty() -> null
            raw == null -> spec.defaultValue
            raw is JsonNull -> null
            raw.isString -> raw.content
            else -> JsValues.stringOf(raw)
        }
    }

    /**
     * properties.ts `captureFormOutputs` (C.6.5). For each element with `outputParameter` + `fieldName`
     * and a present form value: key = the matching output spec's non-empty `target`, else the
     * `outputParameter` itself; the value is `String(value)` (arrays JSON-stringified, via
     * [JsValues.stringOf]) written through [write] (the store's tier-routing `set`).
     */
    fun applyOutputs(
        elements: List<FormElement>,
        formValues: Map<String, JsonElement>,
        outputSpecs: List<OutputParameter>?,
        write: (String, String) -> Unit,
    ) {
        for (el in elements) {
            val outputParameter = el.outputParameter
            if (outputParameter.isNullOrEmpty()) continue
            val fieldName = el.fieldName ?: continue
            val value = formValues[fieldName] ?: continue
            val spec = outputSpecs?.firstOrNull { it.id == outputParameter }
            val key = spec?.target?.takeIf { it.isNotEmpty() } ?: outputParameter
            write(key, JsValues.stringOf(value))
        }
    }
}
