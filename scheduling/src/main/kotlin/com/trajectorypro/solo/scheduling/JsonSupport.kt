// Small JS-faithful JSON helpers shared by the recurrence and definition parsers (ports of the
// reference's `typeof` checks and `String(v)`).

package com.trajectorypro.solo.scheduling

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** A JSON number as the reference's JS number; null for anything else. */
internal fun num(v: JsonElement?): Double? {
    if (v !is JsonPrimitive || v.isString || v is JsonNull || v.booleanOrNull != null) return null
    return v.content.toDoubleOrNull()?.takeIf { it.isFinite() }
}

/** The text of a JSON string; null for anything else (the reference's `typeof v === 'string'`). */
internal fun str(v: JsonElement?): String? = (v as? JsonPrimitive)?.takeIf { it.isString }?.content

/** JavaScript's `String(v)`, for messages. */
internal fun jsString(v: JsonElement): String = when (v) {
    is JsonNull -> "null"
    is JsonPrimitive -> v.content
    is JsonObject -> "[object Object]"
    is JsonArray -> v.joinToString(",") { if (it is JsonNull) "" else jsString(it) }
}
