package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.model.Block
import com.trajectorypro.solo.formkit.model.CheckboxBlock
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.OptionEntry
import com.trajectorypro.solo.formkit.model.RadioBlock
import com.trajectorypro.solo.formkit.model.Row
import com.trajectorypro.solo.formkit.model.Section
import com.trajectorypro.solo.formkit.model.SectionRole
import com.trajectorypro.solo.formkit.model.TextInputBlock
import com.trajectorypro.solo.formkit.model.TextInputMode
import com.trajectorypro.solo.formkit.model.TextareaBlock
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.formValuesOf
import com.trajectorypro.solo.formkit.state.toSubmitJson
import com.trajectorypro.solo.formkit.state.typedValues
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ValuesJsonTest {
    private val opts = listOf(OptionEntry("A", "a"), OptionEntry("B", "b"))
    private fun doc(vararg blocks: Block) =
        FormDocument(listOf(Section("s", SectionRole.CONTENT, listOf(Row("r", null, blocks.toList())))))

    private val form = doc(
        TextInputBlock("t1", fieldName = "name"),
        TextInputBlock("t2", fieldName = "qty", inputMode = TextInputMode.NUMBER),
        TextareaBlock("t3", fieldName = "notes"),
        CheckboxBlock("c1", fieldName = "tools", options = opts),
        RadioBlock("r1", fieldName = "shift", options = opts),
        ESignatureBlock("e1", fieldName = "signedBy"),
    )

    @Test
    fun textStaysUntrimmed() {
        assertEquals(mapOf("name" to JsonPrimitive("  a ")), mapOf("name" to FieldValue.Text("  a ")).toSubmitJson())
    }

    @Test
    fun choicesBecomeAnArrayOfStrings() {
        val json = mapOf("tools" to FieldValue.Choices(listOf("a", "b"))).toSubmitJson()
        assertEquals(JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))), json["tools"])
        assertEquals(JsonArray(emptyList()), mapOf("tools" to FieldValue.Choices(emptyList())).toSubmitJson()["tools"])
    }

    @Test
    fun aNumberGoesOutAsANumberAndComesBackAsTheTextTheFieldDraws() {
        // A whole number is written as a JSON integer, as JavaScript would.
        assertEquals(JsonPrimitive(12L), mapOf("qty" to FieldValue.Num(12.0)).toSubmitJson()["qty"])
        assertEquals(JsonPrimitive(2.5), mapOf("qty" to FieldValue.Num(2.5)).toSubmitJson()["qty"])
        // A number input draws Text only: a JSON number prefill becomes the Text it shows (never an invisible Num).
        for ((n, shown) in listOf(12.0 to "12", 2.5 to "2.5", -3.0 to "-3")) {
            val json = JsonObject(mapOf("qty" to FieldValue.Num(n)).toSubmitJson())
            assertEquals(mapOf("qty" to FieldValue.Text(shown)), formValuesOf(form, json))
        }
        // Typed text round-trips exactly.
        val typed = mapOf("qty" to FieldValue.Text(" 07 "))
        assertEquals(typed, formValuesOf(form, JsonObject(typed.toSubmitJson())))
    }

    @Test
    fun formValuesOfDropsUnknownKeysAndMapsByWhatTheBlockDraws() {
        val json = buildJsonObject {
            put("name", "  Ann ")
            put("qty", 7)
            put("notes", 42)
            putJsonArray("tools") { add(JsonPrimitive("a")); add(JsonPrimitive("b")) }
            put("ghost", "x")
            put("signedBy", "Ann")
        }
        assertEquals(
            mapOf(
                "name" to FieldValue.Text("  Ann "),
                "qty" to FieldValue.Text("7"),
                "notes" to FieldValue.Text("42"),
                "tools" to FieldValue.Choices(listOf("a", "b")),
            ),
            formValuesOf(form, json),
        )
    }

    @Test
    fun aRadioGivenAnArrayTakesItsFirstElement() {
        val one = buildJsonObject { putJsonArray("shift") { add(JsonPrimitive("b")) } }
        assertEquals(mapOf("shift" to FieldValue.Text("b")), formValuesOf(form, one))
        val several = buildJsonObject { putJsonArray("shift") { add(JsonPrimitive("a")); add(JsonPrimitive("b")) } }
        assertEquals(mapOf("shift" to FieldValue.Text("a")), formValuesOf(form, several))
        val empty = buildJsonObject { putJsonArray("shift") {} }
        assertEquals(emptyMap<String, FieldValue>(), formValuesOf(form, empty))
        assertEquals(mapOf("shift" to FieldValue.Text("a")), formValuesOf(form, buildJsonObject { put("shift", "a") }))
    }

    @Test
    fun aCheckboxGivenAScalarHoldsItAsItsOneChoice() {
        assertEquals(mapOf("tools" to FieldValue.Choices(listOf("a"))), formValuesOf(form, buildJsonObject { put("tools", "a") }))
        assertEquals(mapOf("tools" to FieldValue.Choices(listOf("3"))), formValuesOf(form, buildJsonObject { put("tools", 3) }))
        val mixed = buildJsonObject { putJsonArray("tools") { add(JsonPrimitive(1)); add(JsonPrimitive("b")) } }
        assertEquals(mapOf("tools" to FieldValue.Choices(listOf("1", "b"))), formValuesOf(form, mixed))
    }

    @Test
    fun formValuesOfSkipsNulls() {
        val json = buildJsonObject {
            put("qty", "12")
            put("name", true)
            put("notes", JsonNull)
        }
        assertEquals(mapOf("qty" to FieldValue.Text("12"), "name" to FieldValue.Text("true")), formValuesOf(form, json))
        assertEquals(emptyMap<String, FieldValue>(), formValuesOf(form, null))
    }

    @Test
    fun typedValuesAreTheKeysThatDifferFromTheSeed() {
        val seed = mapOf("name" to FieldValue.Text("Ann"), "notes" to FieldValue.Text("x"))
        val now = mapOf("name" to FieldValue.Text("Ann"), "notes" to FieldValue.Text(""), "qty" to FieldValue.Text("3"))
        assertEquals(mapOf("notes" to FieldValue.Text(""), "qty" to FieldValue.Text("3")), typedValues(seed, now))
        assertEquals(emptyMap<String, FieldValue>(), typedValues(seed, seed))
    }
}
