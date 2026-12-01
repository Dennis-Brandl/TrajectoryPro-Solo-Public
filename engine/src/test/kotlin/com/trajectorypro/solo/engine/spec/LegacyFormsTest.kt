package com.trajectorypro.solo.engine.spec

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/** A 4.0 package's `form_layout_config` is read as a v2 `form_document` (FormKit's v1 -> v2 converter). */
class LegacyFormsTest {
    private fun resource(path: String): JsonObject =
        Json.parseToJsonElement(javaClass.classLoader!!.getResource(path)!!.readText()).jsonObject

    /** The 4.0 export of Test Of User Input Elements, and the 5.0 one Mission Designer converted from it. */
    private val v4 = resource("legacy/Test_Of_User_Input_Elements_v4.json")
    private val v5 = resource("samples/Test_Of_User_Input_Elements(1.0.0).WFmaster")

    private fun step(spec: JsonObject, name: String) = spec["steps"]!!.jsonArray.map { it.jsonObject }.first { it["local_id"]!!.jsonPrimitive.content == name }

    /** Each row as its blocks' (type, fieldName or label, span). Ids and later-added bindings differ by design. */
    private fun shape(doc: JsonObject, role: String): List<List<Triple<String, String, Int>>> =
        doc["sections"]!!.jsonArray.map { it.jsonObject }.filter { it["role"]!!.jsonPrimitive.content == role }
            .flatMap { it["rows"]!!.jsonArray }.map { row ->
                row.jsonObject["blocks"]!!.jsonArray.map { b ->
                    val o = b.jsonObject
                    Triple(
                        o["type"]!!.jsonPrimitive.content,
                        (o["fieldName"] ?: o["label"] ?: o["content"] ?: JsonPrimitive(""))!!.jsonPrimitive.content,
                        o["layout"]!!.jsonObject["span"]!!.jsonObject["base"]!!.jsonPrimitive.content.toInt(),
                    )
                }
            }

    /**
     * Every input the 5.0 export of the same workflow has is there, with the same type. (Its rows differ: that
     * export was laid out from another device's layout; FormKit's converter reads the desktop one.)
     */
    @Test
    fun theFourInputStepsKeepEveryInput() {
        fun inputs(doc: JsonObject) = shape(doc, "content").flatten().filter { it.first != "text" && it.first != "header" }
            .map { it.first to it.second }.sortedBy { it.second }
        for (name in listOf("Test of User Text Entry Types", "Test of Radio Buttons", "Test Of Checkboxes", "Test of Timers etc")) {
            val converted = LegacyForms.convert(step(v4, name)["form_layout_config"], "s")
            assertNotNull(converted, name)
            assertEquals(inputs(step(v5, name)["form_document"]!!.jsonObject), inputs(converted!!.document), name)
        }
    }

    @Test
    fun theRadioStepKeepsItsFieldsAndDropsTheDefaultContinue() {
        val doc = LegacyForms.convert(step(v4, "Test of Radio Buttons")["form_layout_config"], "radio")!!.document
        assertEquals(
            // The desktop layout stacks them, each 592 of 768 px wide: a full-width row each.
            listOf(listOf(Triple("radio", "Radio_052480", 12)), listOf(Triple("radio", "Radio_986880", 12)), listOf(Triple("checkbox", "Checkbox_270720", 12))),
            shape(doc, "content"),
        )
        assertEquals(emptyList<Any>(), shape(doc, "footer"))
        val first = doc["sections"]!!.jsonArray[0].jsonObject["rows"]!!.jsonArray[0].jsonObject["blocks"]!!.jsonArray[0].jsonObject
        assertEquals("radio-v1-1", first["id"]!!.jsonPrimitive.content)
        assertEquals("Color Select", first["label"]!!.jsonPrimitive.content)
        assertEquals(6, first["options"]!!.jsonArray.size)
    }

    @Test
    fun parsingA40SpecGivesEveryLayoutStepAFormDocument() {
        val spec = SpecJson.parseElement(v4)
        for (s in spec.steps) {
            if (s.formLayoutConfig != null) assertNotNull(s.formDocument, s.localId)
        }
        // A 5.0 spec is read as it is.
        assertSame(v5, LegacyForms.withConvertedForms(v5))
    }

    @Test
    fun aLockedYesNoPairBecomesTheStepsLabels() {
        fun button(label: String, value: String, x: Int) =
            """{"type":"button","label":"$label","outputValue":"$value","deletable":false,"x":$x,"y":500,"width":120,"height":48}"""
        val layout = """[{"deviceType":"desktop","canvasWidth":768,"canvasHeight":1024,"elements":[
            {"type":"text","content":"Ready?","x":40,"y":40,"width":600,"height":40},
            ${button("Go", "true", 40)}, ${button("Wait", "false", 200)}]}]"""
        val spec = Json.parseToJsonElement(
            """{"local_id":"w","oid":"w","steps":[{"local_id":"q","oid":"q","step_type":"YES_NO","form_layout_config":$layout}]}""",
        ).jsonObject
        val step = SpecJson.parseElement(spec).steps.single()
        assertEquals("Go", step.yesNoConfig?.yesLabel)
        assertEquals("Wait", step.yesNoConfig?.noLabel)
        assertEquals(listOf(listOf(Triple("text", "Ready?", 12))), shape(step.formDocument!!, "content"))
        assertEquals(emptyList<Any>(), shape(step.formDocument!!, "footer"))
    }

    @Test
    fun nothingToConvertGivesNull() {
        assertNull(LegacyForms.convert(null, "s"))
        assertNull(LegacyForms.convert(JsonArray(emptyList()), "s"))
        assertNull(LegacyForms.convert(Json.parseToJsonElement("""[{"deviceType":"phone","elements":[]}]"""), "s"))
    }
}
