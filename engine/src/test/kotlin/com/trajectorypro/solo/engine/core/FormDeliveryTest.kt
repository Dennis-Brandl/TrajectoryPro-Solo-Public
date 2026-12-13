package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/** Port of mission-control-db/src/runtime/substitute-params.test.ts plus the X.3 end-to-end case. */
internal class FormDeliveryTest : EngineTestBase() {
    private fun doc(blocks: String): JsonObject =
        Json.parseToJsonElement("""{"version":2,"sections":[{"id":"sec1","role":"content","rows":[{"id":"r1","blocks":$blocks}]}]}""") as JsonObject

    private fun blocks(d: JsonElement?): List<JsonObject> =
        (((((d as JsonObject)["sections"] as JsonArray)[0] as JsonObject)["rows"] as JsonArray)[0] as JsonObject)["blocks"].let { (it as JsonArray).map { b -> b as JsonObject } }

    private fun str(b: JsonObject, k: String) = (b[k] as JsonPrimitive).content
    private fun p(vararg kv: Pair<String, String?>) = linkedMapOf(*kv)
    private fun json(s: String) = Json.parseToJsonElement(s)

    @Test
    fun substitutesKnownTokensInTextAndHeaderBlocksLeavesUnknownVerbatim() {
        val out = FormDelivery.substitute(
            doc("""[{"id":"b1","type":"text","content":"Batch {{Batch}} for {{Missing}}"},{"id":"b2","type":"header","content":"<strong>{{Batch}}</strong>"}]"""),
            p("Batch" to "B-42"), null,
        )
        assertEquals("Batch B-42 for {{Missing}}", str(blocks(out)[0], "content"))
        assertEquals("<strong>B-42</strong>", str(blocks(out)[1], "content"))
    }

    @Test
    fun htmlEscapesSubstitutedValues() {
        val out = FormDelivery.substitute(doc("""[{"id":"b1","type":"text","content":"v: {{P}}"}]"""), p("P" to "<b>&\"'x"), null)
        assertEquals("v: &lt;b&gt;&amp;&quot;&#39;x", str(blocks(out)[0], "content"))
    }

    @Test
    fun aValueContainingATokenIsNotRescanned() {
        val out = FormDelivery.substitute(doc("""[{"id":"b1","type":"text","content":"{{A}}"}]"""), p("A" to "{{B}}", "B" to "nope"), null)
        assertEquals("{{B}}", str(blocks(out)[0], "content"))
    }

    @Test
    fun neverTouchesNonTextBlocksAndDoesNotMutateItsInput() {
        val input = doc("""[{"id":"b1","type":"textInput","fieldName":"f","label":"{{Batch}}"},{"id":"b2","type":"text","content":"{{Batch}}"}]""")
        val out = FormDelivery.substitute(input, p("Batch" to "B-42"), null)
        assertEquals("{{Batch}}", str(blocks(out)[0], "label"))
        assertEquals("B-42", str(blocks(out)[1], "content"))
        assertEquals("{{Batch}}", str(blocks(input)[1], "content"))
    }

    @Test
    fun degradesToIdentityOnMalformedShapes() {
        assertNull(FormDelivery.substitute(null, p("A" to "x"), null))
        assertEquals(JsonNull, FormDelivery.substitute(JsonNull, p("A" to "x"), null))
        val s = JsonPrimitive("s")
        assertSame(s, FormDelivery.substitute(s, p("A" to "x"), null))
        val noSections = json("""{"version":2}""")
        assertSame(noSections, FormDelivery.substitute(noSections, p("A" to "x"), null))
        val odd = json("""{"sections":[{"rows":"nope"},null,{"rows":[{"blocks":"nope"},null]}]}""")
        assertEquals(odd, FormDelivery.substitute(odd, p("A" to "x"), null))
    }

    @Test
    fun aNullInputValueRendersAsTheTextNullAsInTheReference() {
        val out = FormDelivery.substitute(doc("""[{"id":"b1","type":"text","content":"n: {{N}}"}]"""), p("N" to null), null)
        assertEquals("n: null", str(blocks(out)[0], "content"))
    }

    private val structured = """[{"name":"Redder","value":"Redder"},{"name":"Greener","value":"Greener"},{"name":"Blueer","value":"Blueer"}]"""
    private val items = json("""[{"label":"Redder","value":"Redder"},{"label":"Greener","value":"Greener"},{"label":"Blueer","value":"Blueer"}]""")

    @Test
    fun fillsDropdownAndComboListsFromAStructuredValueProperty() {
        val input = doc("""[
            {"id":"d","type":"textInput","inputMode":"dropdown","listItems":[],"listSource":{"mode":"input","value":"DropdownList"}},
            {"id":"c","type":"textInput","inputMode":"combobox","listItems":[],"listSource":{"mode":"input","value":"DropdownList"}}]""")
        val out = FormDelivery.substitute(input, p("DropdownList" to structured), null)
        assertEquals(items, blocks(out)[0]["listItems"])
        assertEquals(items, blocks(out)[1]["listItems"])
        assertEquals(JsonArray(emptyList()), blocks(input)[0]["listItems"])
    }

    @Test
    fun replacesCheckboxAndRadioOptionsWithTheBoundList() {
        val out = FormDelivery.substitute(
            doc("""[{"id":"k","type":"checkbox","options":[{"label":"Option 1","value":"option_1"}],"listSource":{"mode":"input","value":"L"}},
                {"id":"r","type":"radio","options":[],"listSource":{"mode":"input","value":"L"}}]"""),
            p("L" to structured), null,
        )
        assertEquals(items, blocks(out)[0]["options"])
        assertEquals(items, blocks(out)[1]["options"])
    }

    @Test
    fun acceptsAPlainJsonArrayOfStrings() {
        val out = FormDelivery.substitute(doc("""[{"id":"d","type":"textInput","listItems":[],"listSource":{"mode":"input","value":"L"}}]"""), p("L" to """["A","B"]"""), null)
        assertEquals(json("""[{"label":"A","value":"A"},{"label":"B","value":"B"}]"""), blocks(out)[0]["listItems"])
    }

    @Test
    fun leavesTheBlockAloneForAStaticSourceAMissingParameterOrANonList() {
        val x = """[{"label":"X","value":"X"}]"""
        val out = FormDelivery.substitute(
            doc("""[
              {"id":"s","type":"textInput","listItems":$x,"listSource":{"mode":"static"}},
              {"id":"m","type":"textInput","listItems":$x,"listSource":{"mode":"input","value":"Missing"}},
              {"id":"n","type":"textInput","listItems":$x,"listSource":{"mode":"input","value":"Plain"}}]"""),
            p("Plain" to "just text"), null,
        )
        for (b in blocks(out)) assertEquals(json(x), b["listItems"])
    }

    @Test
    fun appliesEngineResolvedDefaultsAndPlaceholdersByBlockId() {
        val input = doc("""[
            {"id":"a","type":"textInput","fieldName":"lot","defaultSource":{"mode":"property","value":"Batch.Lot"}},
            {"id":"b","type":"textInput","fieldName":"who","placeholder":"old","placeholderSource":{"mode":"input","value":"Op"}},
            {"id":"c","type":"textInput","fieldName":"x","defaultSource":{"mode":"property","value":"Unset"}}]""")
        val sources = json("""{"defaults":{"a":"L-7"},"placeholders":{"b":"Ada"}}""") as JsonObject
        val out = FormDelivery.substitute(input, emptyMap(), sources)
        val (a, b, c) = blocks(out)
        assertEquals(json("""{"mode":"static","value":"L-7"}"""), a["defaultSource"])
        assertEquals("Ada", str(b, "placeholder"))
        assertFalse(b.containsKey("placeholderSource"))
        assertEquals(json("""{"mode":"property","value":"Unset"}"""), c["defaultSource"])
        assertEquals(json("""{"mode":"property","value":"Batch.Lot"}"""), blocks(input)[0]["defaultSource"])
    }

    @Test
    fun anInputSourcedListKeepsOnlyTheFirstOptionOfEachValue() {
        val out = FormDelivery.substitute(
            doc("""[{"id":"r","type":"radio","options":[],"listSource":{"mode":"input","value":"L"}}]"""),
            p("L" to """["a","b","a",{"value":"b"},"c"]"""), null,
        )
        assertEquals(json("""[{"label":"a","value":"a"},{"label":"b","value":"b"},{"label":"c","value":"c"}]"""), blocks(out)[0]["options"])
    }

    // ── end to end: activation resolves the sources, deliveredForm applies them ──

    private val form = """{"version":2,"sections":[{"id":"s1","role":"content","rows":[{"id":"r1","blocks":[
        {"id":"a","type":"textInput","fieldName":"lot","defaultSource":{"mode":"property","value":"Batch.Lot"}},
        {"id":"b","type":"textInput","fieldName":"who","placeholder":"old","placeholderSource":{"mode":"input","value":"Operator"}},
        {"id":"t","type":"text","content":"Hello {{Operator}}"}]}]}]}"""

    @Test
    fun deliveredFormCarriesPropertyDefaultAndInputPlaceholder() {
        engine.harnessInitialProperties = mapOf("Batch.Lot" to "L-7")
        val spec = wf(
            "wf-form",
            listOf(
                step("s", "START"),
                step("ui", "USER_INTERACTION", """"input_parameter_specifications":[{"id":"Operator","value_type":"literal","default_value":"Ada"}],"form_document":$form"""),
                step("e", "END"),
            ),
            listOf(conn("s", "ui"), conn("ui", "e")),
        )
        val id = run(spec)
        val waiting = engine.waitingSteps(id).single()
        val out = engine.deliveredForm(id, waiting.stepRowId)
        val (a, b, t) = blocks(out)
        assertEquals(json("""{"mode":"static","value":"L-7"}"""), a["defaultSource"])
        assertEquals("Ada", str(b, "placeholder"))
        assertFalse(b.containsKey("placeholderSource"))
        assertEquals("Hello Ada", str(t, "content"))
        assertNull(engine.deliveredForm(id, "no-such-row"))
    }

    @Test
    fun aStepWithoutAFormDocumentDeliversNull() {
        val id = run(wf("wf-plain", listOf(step("s", "START"), step("ui", "USER_INTERACTION"), step("e", "END")), listOf(conn("s", "ui"), conn("ui", "e"))))
        assertNull(engine.deliveredForm(id, engine.waitingSteps(id).single().stepRowId))
    }
 
    @Test
    fun substitutesTokensInATextBlockInsideANoteSection() {
        val d = json("""{"version":2,"sections":[{"id":"n","role":"note","title":"T","rows":[{"id":"r","blocks":[{"id":"b","type":"text","content":"Part {{PartNo}}"}]}]}]}""")
        val out = FormDelivery.substitute(d, p("PartNo" to "P-7"), null) as JsonObject
        val b = ((((out["sections"] as JsonArray)[0] as JsonObject)["rows"] as JsonArray)[0] as JsonObject)["blocks"] as JsonArray
        assertEquals("Part P-7", str(b[0] as JsonObject, "content"))
    }
}
