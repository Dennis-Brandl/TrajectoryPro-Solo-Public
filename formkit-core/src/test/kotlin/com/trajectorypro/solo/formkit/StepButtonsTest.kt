package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.buttons.ButtonBarStyle
import com.trajectorypro.solo.formkit.buttons.StepButtons
import com.trajectorypro.solo.formkit.buttons.barStyleOf
import com.trajectorypro.solo.formkit.buttons.prepareStepDocument
import com.trajectorypro.solo.formkit.model.ButtonBlock
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.model.TypeToken
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class StepButtonsTest {
    private fun obj(s: String) = Json.parseToJsonElement(s) as JsonObject
    private fun ids(o: JsonObject, key: String) =
        (o[key] as JsonArray).map { ((it as JsonObject)["id"] as JsonPrimitive).content }
    private fun sections(o: JsonObject) = (o["sections"] as JsonArray).map { it as JsonObject }
    private fun buttons(o: JsonObject) = sections(o).flatMap { s ->
        (s["rows"] as JsonArray).flatMap { r ->
            ((r as JsonObject)["blocks"] as JsonArray).map { it as JsonObject }
                .filter { (it["type"] as JsonPrimitive).content == "button" }
        }
    }
    private val field = """{"id":"f","type":"textInput","fieldName":"name"}"""

    @Test
    fun `no form gives one centered Continue or Yes and No side by side`() {
        val c = StepButtons.withStepButtons(null, StepKind.CONTINUE)
        assertEquals(
            """{"version":2,"sections":[{"id":"pilot-step-button-1","role":"footer","rows":[{"id":"pilot-step-button-2","blocks":[{"id":"pilot-step-button-3","type":"button","layout":{"span":{"base":12},"align":"center"},"job":"continue","label":"","outputValue":"continue","emphasis":"primary"}]}]}]}""",
            c.toString(),
        )
        val yn = buttons(StepButtons.withStepButtons(null, StepKind.YESNO))
        assertEquals(listOf("yes", "no"), yn.map { (it["job"] as JsonPrimitive).content })
        assertEquals(listOf("""{"base":6}""", """{"base":6}"""), yn.map { (it["layout"] as JsonObject)["span"].toString() })
    }

    @Test
    fun `a form with no button gets Continue on a new row after its own bottom rows`() {
        val doc = obj(
            """{"version":2,"sections":[{"id":"c","role":"content","rows":[{"id":"r1","blocks":[$field]}]},
            {"id":"f","role":"footer","rows":[{"id":"r2","blocks":[{"id":"t","type":"text","content":"note"}]}]}]}""",
        )
        val out = StepButtons.withStepButtons(doc, StepKind.CONTINUE)
        assertEquals(listOf("r2", "pilot-step-button-1"), ids(sections(out)[1], "rows"))
        assertEquals(1, buttons(out).size)
    }

    @Test
    fun `an own button is the steps button and nothing is added`() {
        val own = obj("""{"version":2,"sections":[{"id":"c","role":"content","rows":[{"id":"r","blocks":[{"id":"b","type":"button","label":"Done","outputValue":"done"}]}]}]}""")
        val out = StepButtons.withStepButtons(own, StepKind.CONTINUE)
        val b = buttons(out).single()
        assertEquals("""{"id":"b","type":"button","label":"Done","outputValue":"continue","job":"continue"}""", b.toString())
        val withJob = obj("""{"version":2,"sections":[{"id":"c","role":"content","rows":[{"id":"r","blocks":[{"id":"b","type":"button","label":"","outputValue":"continue","job":"continue"}]}]}]}""")
        assertEquals(withJob, StepButtons.withStepButtons(withJob, StepKind.CONTINUE))
    }

    @Test
    fun `yesno maps true and false and leaves other buttons job-less, default labels blanked`() {
        val doc = obj(
            """{"version":2,"sections":[{"id":"c","rows":[{"id":"r","blocks":[
            {"id":"t","type":"button","label":"Yes","outputValue":"true"},
            {"id":"f","type":"button","label":"Nope","outputValue":"false"},
            {"id":"a","type":"button","label":"Approve","outputValue":"approve"}]}]}]}""",
        )
        val out = buttons(StepButtons.withStepButtons(doc, StepKind.YESNO))
        assertEquals(3, out.size)
        assertEquals("""{"id":"t","type":"button","label":"","outputValue":"true","job":"yes"}""", out[0].toString())
        assertEquals("""{"id":"f","type":"button","label":"Nope","outputValue":"false","job":"no"}""", out[1].toString())
        assertNull(out[2]["job"])
    }

    @Test
    fun `a button hidden on some screens gets a stand-in shown only there`() {
        val doc = obj(
            """{"version":2,"sections":[{"id":"c","role":"content","rows":[{"id":"r","blocks":[
            {"id":"b","type":"button","label":"","outputValue":"continue","job":"continue","layout":{"visible":{"base":true,"tablet":false}}}]}]}]}""",
        )
        val added = buttons(StepButtons.withStepButtons(doc, StepKind.CONTINUE)).filter { (it["id"] as JsonPrimitive).content != "b" }
        assertEquals(1, added.size)
        assertEquals(
            """{"span":{"base":12},"align":"center","visible":{"base":false,"tablet":true,"phone":true}}""",
            added[0]["layout"].toString(),
        )
    }

    @Test
    fun `same form gives the same ids`() {
        assertEquals(StepButtons.withStepButtons(null, StepKind.CONTINUE), StepButtons.withStepButtons(null, StepKind.CONTINUE))
    }

    @Test
    fun `existing footer gets the missing Yes and No as one new row`() {
        val doc = obj("""{"version":2,"sections":[{"id":"c","rows":[]},{"id":"foot","role":"footer","rows":[]}]}""")
        val out = StepButtons.withStepButtons(doc, StepKind.YESNO)
        assertEquals(2, sections(out).size)
        assertEquals(listOf("pilot-step-button-1"), ids(sections(out)[1], "rows"))
        assertEquals(2, buttons(out).size)
    }

    @Test
    fun `stripButtonBlocks removes buttons and emptied rows and footers without touching the input`() {
        val doc = obj(
            """{"version":2,"sections":[
            {"id":"body","rows":[{"id":"r1","blocks":[{"id":"t","type":"text","content":"hi"}]},{"id":"r2","blocks":[{"id":"mid","type":"button","job":"continue","label":"Go"}]}]},
            {"id":"foot","role":"footer","rows":[{"id":"r3","blocks":[{"id":"y","type":"button","job":"yes"},{"id":"n","type":"button","job":"no"}]}]}]}""",
        )
        val before = doc.toString()
        val out = StepButtons.stripButtonBlocks(doc)
        assertEquals(before, doc.toString())
        assertEquals(1, sections(out).size)
        assertEquals(listOf("r1"), ids(sections(out)[0], "rows"))
        val keep = StepButtons.stripButtonBlocks(obj("""{"sections":[{"id":"c","role":"content","rows":[{"id":"r","blocks":[{"id":"b","type":"button"}]}]}]}"""))
        assertEquals("""{"sections":[{"id":"c","role":"content","rows":[]}]}""", keep.toString())
    }

    @Test
    fun `barStyleOf is null unless fixed and maps snake_case`() {
        assertNull(barStyleOf(null))
        assertNull(barStyleOf(obj("{}")))
        assertNull(barStyleOf(JsonPrimitive("fixed")))
        assertEquals(ButtonBarStyle(null, null, null, null), barStyleOf(obj("""{"format":"fixed"}""")))
        assertEquals(
            ButtonBarStyle(TypeToken.LG, "#0a0", "#1", "#2"),
            barStyleOf(obj("""{"format":"fixed","size":"lg","color":"#0a0","yes_color":"#1","no_color":"#2"}""")),
        )
    }

    @Test
    fun `prepareStepDocument legacy adds buttons and fixed row strips them`() {
        val legacy = prepareStepDocument(null, StepKind.CONTINUE, false)
        val b = legacy.sections.single().rows.single().blocks.single() as ButtonBlock
        assertEquals(ButtonJob.CONTINUE, b.job)
        assertEquals("pilot-step-button-3", b.id)

        val raw = obj("""{"version":2,"sections":[{"id":"c","rows":[{"id":"r","blocks":[{"id":"b","type":"button","label":"Go","outputValue":"x"}]}]}]}""")
        assertEquals(0, prepareStepDocument(raw, StepKind.CONTINUE, true).sections.single().rows.size)
        assertEquals(0, prepareStepDocument(null, StepKind.YESNO, true).sections.size)
        assertEquals(0, prepareStepDocument(JsonPrimitive("junk"), StepKind.YESNO, true).sections.size)
        assertNotNull(prepareStepDocument(JsonPrimitive("junk"), StepKind.YESNO, false))
    }
 
    @Test
    fun `a content plus note form gains a footer and keeps its note`() {
        val doc = obj(
            """{"version":2,"sections":[{"id":"c","role":"content","rows":[{"id":"r1","blocks":[$field]}]},
            {"id":"n","role":"note","title":"T","rows":[{"id":"nr","blocks":[{"id":"nt","type":"text","content":"y"}]}]}]}""",
        )
        val out = StepButtons.withStepButtons(doc, StepKind.CONTINUE)
        val roles = sections(out).map { (it["role"] as JsonPrimitive).content }
        assertEquals(listOf("content", "note", "footer"), roles)
        assertEquals(1, buttons(out).size)
        assertEquals("T", (sections(out)[1]["title"] as JsonPrimitive).content)
    }
}
