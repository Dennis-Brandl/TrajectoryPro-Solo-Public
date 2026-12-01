package com.trajectorypro.solo.formkit.state

import com.trajectorypro.solo.formkit.model.Block
import com.trajectorypro.solo.formkit.model.CheckboxBlock
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.RadioBlock
import com.trajectorypro.solo.formkit.model.TextInputBlock
import com.trajectorypro.solo.formkit.model.TextareaBlock
import com.trajectorypro.solo.formkit.model.TimerBlock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// FormValues <-> the engine's JSON values (spec H.4, H.6). The engine side is a plain
// `Map<String, JsonElement>` keyed by field name: what a submit sends, what Back prefills, what a
// draft stores.

/**
 * The submit body's `values` (spec H.6): [FieldValue.Text] a string (untrimmed, exactly as typed),
 * [FieldValue.Choices] an array of strings, [FieldValue.Num] a number (a whole number as an integer,
 * as JavaScript writes it).
 */
fun FormValues.toSubmitJson(): Map<String, JsonElement> {
    val out = LinkedHashMap<String, JsonElement>(size)
    for ((k, v) in this) {
        out[k] = when (v) {
            is FieldValue.Text -> JsonPrimitive(v.v)
            is FieldValue.Choices -> JsonArray(v.v.map { JsonPrimitive(it) })
            is FieldValue.Num -> numberJson(v.v)
        }
    }
    return out
}

private fun numberJson(d: Double): JsonPrimitive =
    if (d.isFinite() && d == Math.rint(d) && kotlin.math.abs(d) < 9.007199254740992E15 && !(d == 0.0 && 1.0 / d < 0)) {
        JsonPrimitive(d.toLong())
    } else {
        JsonPrimitive(d)
    }

/**
 * [json]'s values as [doc]'s field values (Back prefill, a restored draft), mapped by what each block DRAWS so a
 * value is never counted by the gate while invisible: a checkbox holds [FieldValue.Choices] (an array's elements,
 * or a scalar as its one choice); a text input (number inputs too), textarea, radio or timer holds
 * [FieldValue.Text] (a radio given an array takes its first element). Elements and scalars become their string
 * form. JSON `null`, unknown keys and the e-signature field (never a value) are dropped.
 */
fun formValuesOf(doc: FormDocument, json: JsonObject?): FormValues {
    if (json == null) return emptyMap()
    val fields = fieldBlocks(doc)
    val out = LinkedHashMap<String, FieldValue>()
    for ((k, v) in json) {
        val block = fields[k] ?: continue
        if (v is JsonNull) continue
        out[k] = when {
            block is CheckboxBlock -> FieldValue.Choices(if (v is JsonArray) v.filterNot { it is JsonNull }.map { stringForm(it) } else listOf(stringForm(v)))
            block is RadioBlock && v is JsonArray -> FieldValue.Text(v.firstOrNull { it !is JsonNull }?.let { stringForm(it) } ?: continue)
            else -> FieldValue.Text(stringForm(v))
        }
    }
    return out
}

/**
 * The typed values (spec H.11): every key of [values] whose value differs from [seed]'s. A cleared
 * default counts as typed (its empty value differs from the seed).
 */
fun typedValues(seed: FormValues, values: FormValues): FormValues = values.filter { (k, v) -> seed[k] != v }

private fun stringForm(e: JsonElement): String = if (e is JsonPrimitive) e.content else e.toString()

/** Field name -> its first input block in [doc]'s desktop rows (the rows every tier draws from). */
private fun fieldBlocks(doc: FormDocument): Map<String, Block> {
    val out = HashMap<String, Block>()
    for (section in doc.sections) for (row in section.rows) for (block in row.blocks) {
        val name = when (block) {
            is TextInputBlock -> block.fieldName
            is TextareaBlock -> block.fieldName
            is CheckboxBlock -> block.fieldName
            is RadioBlock -> block.fieldName
            is TimerBlock -> block.fieldName
            else -> null
        }
        if (!name.isNullOrEmpty()) out.putIfAbsent(name, block)
    }
    return out
}
