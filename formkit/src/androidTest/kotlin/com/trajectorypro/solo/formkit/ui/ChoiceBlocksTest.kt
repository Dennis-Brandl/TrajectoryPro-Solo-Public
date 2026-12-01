package com.trajectorypro.solo.formkit.ui

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.FormValues
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.testkit.FakeFormClock
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChoiceBlocksTest {
    @get:Rule
    val rule = createComposeRule()

    private lateinit var state: StepFormState

    private fun show(doc: JsonObject, initial: FormValues = emptyMap()) {
        state = StepFormState("step-1", FormDocumentParser.parse(FormDocumentParser.accept(doc)!!), initial, FakeFormClock())
        rule.setContent { Forced(600.dp) { FormDocumentView(state, FormHost()) } }
        rule.waitForIdle()
    }

    private fun opts(vararg pairs: Pair<String, String>) =
        pairs.joinToString(",", "[", "]") { "{\"label\":\"${it.first}\",\"value\":\"${it.second}\"}" }

    private fun checks(extra: String = "") =
        "{\"id\":\"c1\",\"type\":\"checkbox\",\"fieldName\":\"f\",\"label\":\"Parts\"," +
            "\"options\":${opts("Seals" to "seals", "Bolts" to "bolts")}$extra}"

    private fun option(i: Int, id: String = "c1") = rule.onNodeWithTag("option:$id:$i")

    private fun choices() = (state.values.value["f"] as? FieldValue.Choices)?.v

    private fun descriptions(n: SemanticsNode): List<String> =
        (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()) + n.children.flatMap(::descriptions)

    @Test
    fun tickingGivesOptionOrderAndUntickRemoves() {
        show(Docs.oneRow(checks()))
        option(1).performClick() // bolts first
        option(0).performClick() // then seals
        assertEquals(listOf("seals", "bolts"), choices())
        option(0).performClick()
        assertEquals(listOf("bolts"), choices())
    }

    @Test
    fun nonArrayValueReadsAsNothingTicked() {
        show(Docs.oneRow(checks()), mapOf("f" to FieldValue.Text("seals")))
        for (i in 0..1) {
            assertEquals(ToggleableState.Off, option(i).fetchSemanticsNode().config[SemanticsProperties.ToggleableState])
        }
    }

    @Test
    fun radioWithDuplicateValuesShowsBothSelected() {
        val radio = "{\"id\":\"r1\",\"type\":\"radio\",\"fieldName\":\"f\",\"label\":\"Pick\"," +
            "\"options\":${opts("One" to "x", "Uno" to "x", "Two" to "y")}}"
        show(Docs.oneRow(radio))
        option(0, "r1").performClick()
        rule.waitForIdle()
        assertEquals("x", (state.values.value["f"] as FieldValue.Text).v)
        val sel = { i: Int -> option(i, "r1").fetchSemanticsNode().config[SemanticsProperties.Selected] }
        assertTrue(sel(0))
        assertTrue(sel(1))
        assertFalse(sel(2))
    }

    @Test
    fun nonStringRadioValueReadsAsNothingChosen() {
        val radio = "{\"id\":\"r1\",\"type\":\"radio\",\"fieldName\":\"f\",\"options\":${opts("One" to "x")}}"
        show(Docs.oneRow(radio), mapOf("f" to FieldValue.Choices(listOf("x"))))
        assertFalse(option(0, "r1").fetchSemanticsNode().config[SemanticsProperties.Selected])
    }

    @Test
    fun eachOptionRowIsAtLeast44dpHigh() {
        show(Docs.oneRow(checks()))
        for (i in 0..1) {
            val b = option(i).layoutBounds()
            assertTrue("row $i is ${b.bottom - b.top}", b.bottom - b.top >= 44.dp)
        }
    }

    @Test
    fun unlabelledRequiredGroupIsNamedRequired() {
        show(Docs.oneRow("{\"id\":\"c1\",\"type\":\"checkbox\",\"fieldName\":\"f\",\"required\":true,\"options\":${opts("A" to "a")}}"))
        val names = descriptions(rule.onNodeWithTag("block:c1").fetchSemanticsNode())
        assertTrue(names.toString(), "Required" in names)
    }

    @Test
    fun labelledRequiredGroupNameHasRequiredInParens() {
        show(Docs.oneRow(checks(",\"required\":true")))
        val names = descriptions(rule.onNodeWithTag("block:c1").fetchSemanticsNode())
        assertTrue(names.toString(), "Parts (required)" in names)
    }
}
