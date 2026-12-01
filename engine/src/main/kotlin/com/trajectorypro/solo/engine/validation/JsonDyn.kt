package com.trajectorypro.solo.engine.validation

import com.trajectorypro.solo.engine.js.JsValues
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The reference validator works on untyped JS values. These helpers reproduce the few JS
// semantics it relies on (String(x), truthiness, typeof) over kotlinx JsonElement.

internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.arr(): JsonArray? = this as? JsonArray

/** Property of an object, or null when `this` is not an object or the key is absent. */
internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)

/** JS `typeof x === 'string'` -> the string, else null. */
internal fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** JS `typeof x === 'number'` -> the number, else null. */
internal fun JsonElement?.num(): Double? =
    (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.content?.toDoubleOrNull()

/** True when the key is present (even with a null value) — JS `key in obj`. */
internal fun JsonElement?.has(key: String): Boolean = (this as? JsonObject)?.containsKey(key) == true

/** JS `x ?? y` view of an object property: null/absent/JsonNull all become Kotlin null. */
internal fun JsonElement?.orNullish(): JsonElement? = if (this == null || this is JsonNull) null else this

internal fun formatJsNumber(d: Double): String = JsValues.numberToString(d)

/** JS `String(x)` for a JSON value; `null` Kotlin value stands for `undefined`. */
internal fun jsStr(e: JsonElement?): String = when (e) {
    null -> "undefined"
    is JsonNull -> "null"
    is JsonPrimitive -> if (e.isString) e.content else e.content.toDoubleOrNull()?.let { formatJsNumber(it) } ?: e.content
    is JsonArray -> e.joinToString(",") { if (it is JsonNull) "" else jsStr(it) }
    is JsonObject -> "[object Object]"
}

/** JS truthiness. */
internal fun jsTruthy(e: JsonElement?): Boolean = when (e) {
    null, is JsonNull -> false
    is JsonPrimitive -> when {
        e.isString -> e.content.isNotEmpty()
        e.content == "false" -> false
        else -> e.content.toDoubleOrNull()?.let { it != 0.0 && !it.isNaN() } ?: true
    }
    else -> true
}

/** Elements of an array, or empty for anything else. */
internal fun JsonElement?.items(): List<JsonElement> = (this as? JsonArray) ?: emptyList()

/** JS `step_type` normalisation: String(x) then `_` -> space. */
internal fun normalizeStepType(t: JsonElement?): String = jsStr(t).replace('_', ' ')
