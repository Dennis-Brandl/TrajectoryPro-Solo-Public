package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.ControlTestBase
import com.trajectorypro.solo.engine.ported.stepL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** A step run keeps what the operator entered on the form (History's "Entered:" line), bound or not. */
internal class EnteredValuesTest : ControlTestBase() {
    private fun block(id: String, type: String, field: String, label: String, extra: String = "") =
        """{"id":"$id","type":"$type","fieldName":"$field","label":"$label"$extra}"""

    // None of the fields is bound to an output parameter.
    private val form = """{"version":2,"sections":[{"id":"sec","role":"content","rows":[{"id":"r","blocks":[
        ${block("a", "textInput", "Text_1", "Any Text")},
        ${block("p", "textInput", "Text_2", "Password", ""","inputMode":"password"""")},
        ${block("c", "checkbox", "Check_1", "Colors")},
        ${block("y", "checkbox", "Check_2", "Agree")},
        ${block("e", "textInput", "Text_3", "Left Empty")}]}]}]}"""

    private val wf: JsonElement = spec(
        "wf-entered",
        listOf(step("s1", "START"), stepL("Enter", "A", "USER_INTERACTION", """"form_document":$form"""), step("e1", "END")),
        chain("s1", "A", "e1"),
    )

    private fun runOf(id: String) = store.transaction { stepRuns(id) }.single { it.stepOid == "A" }

    @Test
    fun theEnteredValuesAreKeptByLabelInFormOrderWithThePasswordHidden() {
        val id = start(wf)
        val a = row(id, "A")!!
        val values = mapOf(
            "Text_2" to JsonPrimitive("secret"), "Text_1" to JsonPrimitive("hello"),
            "Check_1" to JsonArray(listOf(JsonPrimitive("Red"), JsonPrimitive("Blue"))), "Check_2" to JsonPrimitive(true),
            "Text_3" to JsonPrimitive(""), "Unknown" to JsonPrimitive("x"),
        )
        accepted(engine.submit(id, "A", UserAction("submit", formValues = values), expectedStepRowId = a.id, expectedStartedAt = a.startedAt))
        pump()
        assertEquals(
            Json.parseToJsonElement("""{"Any Text":"hello","Password":"••••••","Colors":"Red, Blue","Agree":"Yes"}"""),
            runOf(id).formValues,
        )
    }

    @Test
    fun aSubmitWithoutValuesRecordsNone() {
        val id = start(wf)
        val a = row(id, "A")!!
        accepted(engine.submit(id, "A", UserAction("submit"), expectedStepRowId = a.id, expectedStartedAt = a.startedAt))
        pump()
        assertNull(runOf(id).formValues)
    }
}
