package com.trajectorypro.solo.formkit.ui

import androidx.compose.foundation.clickable
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.FormEvent
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.testkit.FakeFormClock
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InputBlocksTest {
    @get:Rule
    val rule = createComposeRule()

    private val events = mutableListOf<FormEvent>()
    private lateinit var state: StepFormState

    private fun show(doc: JsonObject, host: FormHost = FormHost()) {
        state = StepFormState(
            "step-1", FormDocumentParser.parse(FormDocumentParser.accept(doc)!!), emptyMap(), FakeFormClock(),
            onEvent = { events += it },
        )
        rule.setContent { Forced(600.dp) { FormDocumentView(state, host) } }
        rule.waitForIdle()
    }

    private fun input(mode: String?, extra: String = ""): String {
        val m = if (mode != null) ",\"inputMode\":\"$mode\"" else ""
        return "{\"id\":\"i1\",\"type\":\"textInput\",\"fieldName\":\"f\",\"label\":\"Weight\"$m$extra}"
    }

    private val pumps =
        ",\"listItems\":[{\"label\":\"Pump A\",\"value\":\"pump-a\"},{\"label\":\"Pump B\",\"value\":\"pump-b\"}]"

    private fun control(id: String = "i1") = rule.onNodeWithTag("control:$id")

    private fun typeEach(node: SemanticsNodeInteraction, s: String) = s.forEach { node.performTextInput(it.toString()) }

    private fun text(name: String = "f") = (state.values.value[name] as? FieldValue.Text)?.v

    @Test
    fun numberRefusesLettersWithoutEvent() {
        show(Docs.oneRow(input("number")))
        typeEach(control(), "12")
        val before = events.size
        typeEach(control(), "a")
        assertEquals("12", text())
        assertEquals(before, events.size)
    }

    @Test
    fun decimalCommaStoresPoint() {
        show(Docs.oneRow(input("number")))
        typeEach(control(), "1,5")
        assertEquals("1.5", text())
    }

    private val other = """{"id":"i2","type":"textInput","fieldName":"g","label":"Other"}"""

    @Test
    fun lonelyMinusWaitsWhileTypingThenShowsErrorWithSemantics() {
        show(Docs.oneRow(input("number"), other))
        typeEach(control(), "-")
        assertEquals("-", text())
        // D10 (phone pass): still typing a number, so no error yet.
        rule.onAllNodesWithText("Enter a number").assertCountEquals(0)
        control().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        // Leaving the field with only a minus shows it.
        control("i2").performClick()
        rule.onNodeWithText("Enter a number").assertExists()
        assertEquals("Enter a number", control().fetchSemanticsNode().config[SemanticsProperties.Error])
    }

    @Test
    fun aNegativeDecimalShowsNoErrorAtAnyPointWhileTyped() {
        show(Docs.oneRow(input("number"), other))
        for (c in "-12.5") {
            control().performTextInput(c.toString())
            rule.onAllNodesWithText("Enter a number").assertCountEquals(0)
        }
        assertEquals("-12.5", text())
        control("i2").performClick()
        rule.onAllNodesWithText("Enter a number").assertCountEquals(0)
    }

    @Test
    fun theSignButtonTogglesAMinusAndKeepsTheFieldFocused() {
        show(Docs.oneRow(input("number")))
        rule.onNodeWithTag("sign:i1").performClick()
        assertEquals("-", text())
        control().assert(SemanticsMatcher.expectValue(SemanticsProperties.Focused, true))
        rule.onAllNodesWithText("Enter a number").assertCountEquals(0)
        typeEach(control(), "12")
        assertEquals("-12", text())
        rule.onNodeWithTag("sign:i1").performClick()
        assertEquals("12", text())
        assertEquals(
            "Change sign",
            rule.onNodeWithTag("sign:i1").fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single(),
        )
    }

    @Test
    fun onlyNumberFieldsGetTheSignButton() {
        show(Docs.oneRow(input("text")))
        rule.onAllNodes(androidx.compose.ui.test.hasTestTag("sign:i1")).assertCountEquals(0)
    }

    @Test
    fun blankNumberShowsNoError() {
        show(Docs.oneRow(input("number")))
        typeEach(control(), "  ")
        assertEquals("  ", text())
        rule.onAllNodesWithText("Enter a number").assertCountEquals(0)
        control().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
    }

    @Test
    fun eventsAreFieldChangeThenValidation() {
        show(Docs.oneRow(input("text")))
        events.clear()
        typeEach(control(), "x")
        assertEquals(2, events.size)
        assertTrue(events[0] is FormEvent.FieldChange)
        assertTrue(events[1] is FormEvent.Validation)
    }

    @Test
    fun dropdownListsSelectFirstAndStoresValue() {
        show(Docs.oneRow(input("dropdown", pumps)))
        rule.onAllNodesWithText("Select...").assertCountEquals(1)
        control().performClick()
        rule.waitForIdle()
        // The field itself and the menu's first entry both read "Select..."
        rule.onAllNodesWithText("Select...").assertCountEquals(2)
        rule.onNodeWithText("Pump A").performClick()
        rule.waitForIdle()
        assertEquals("pump-a", text())
        rule.onNodeWithText("Pump A").assertExists()
    }

    @Test
    fun dropdownPlaceholderReplacesSelect() {
        show(Docs.oneRow(input("dropdown", pumps + ",\"placeholder\":\"Pick one\"")))
        rule.onNodeWithText("Pick one").assertExists()
        rule.onAllNodesWithText("Select...").assertCountEquals(0)
    }

    @Test
    fun comboboxKeepsFreeText() {
        show(Docs.oneRow(input("combobox", pumps)))
        control().performTextInput("xyz")
        rule.waitForIdle()
        assertEquals("xyz", text())
    }

    @Test
    fun comboboxFiltersAndInsertsValue() {
        show(Docs.oneRow(input("combobox", pumps)))
        control().performTextInput("PUMP B")
        rule.waitForIdle()
        rule.onNodeWithText("Pump B").assertExists()
        rule.onAllNodesWithText("Pump A").assertCountEquals(0)
        rule.onNodeWithText("Pump B").performClick()
        rule.waitForIdle()
        assertEquals("pump-b", text())
    }

    @Test
    fun passwordMasksText() {
        show(Docs.oneRow(input("password")))
        control().performTextInput("secret")
        val cfg = control().fetchSemanticsNode().config
        assertTrue(cfg.contains(SemanticsProperties.Password))
        assertEquals("secret", text())
        assertTrue(cfg[SemanticsProperties.EditableText].text.none { it == 's' })
    }

    @Test
    fun theEyeButtonShowsAndHidesThePassword() {
        show(Docs.oneRow(input("password")))
        control().performTextInput("secret")
        fun shown() = control().fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        fun eye() = rule.onNodeWithTag("reveal:i1").fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertEquals("Show password", eye())
        rule.onNodeWithTag("reveal:i1").performClick()
        assertEquals("secret", shown())
        assertEquals("Hide password", eye())
        rule.onNodeWithTag("reveal:i1").performClick()
        assertTrue(shown().none { it == 's' })
        assertEquals("secret", text())
    }

    @Test
    fun onlyPasswordFieldsGetTheEyeButton() {
        show(Docs.oneRow(input("text")))
        rule.onAllNodes(androidx.compose.ui.test.hasTestTag("reveal:i1")).assertCountEquals(0)
    }

    @Test
    fun requiredInputLabelEndsWithRequired() {
        show(Docs.oneRow(input("text", ",\"required\":true")))
        val d = control().fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertEquals("Weight, required", d)
    }

    @Test
    fun fieldTrailingRendersForInputAndTextareaButNotDropdown() {
        val host = FormHost(fieldTrailing = { name, _ -> Text("voice:$name") })
        show(
            Docs.oneRow(
                input("text"),
                "{\"id\":\"t1\",\"type\":\"textarea\",\"fieldName\":\"g\",\"label\":\"Notes\"}",
                "{\"id\":\"d1\",\"type\":\"textInput\",\"fieldName\":\"h\",\"inputMode\":\"dropdown\"}",
            ),
            host,
        )
        rule.onNodeWithText("voice:f").assertExists()
        rule.onNodeWithText("voice:g").assertExists()
        rule.onAllNodesWithText("voice:h").assertCountEquals(0)
    }

    @Test
    fun voiceSlotInsertGoesThroughTheNumberFilter() {
        var pending = "1,5"
        val host = FormHost(fieldTrailing = { name, insert ->
            Text("voice:$name", Modifier.clickable { insert(pending) })
        })
        show(Docs.oneRow(input("number")), host)
        rule.onNodeWithText("voice:f").performClick()
        assertEquals("1.5", text())
        val before = events.size
        pending = "x"
        rule.onNodeWithText("voice:f").performClick()
        assertEquals("1.5", text())
        assertEquals(before, events.size)
    }

    @Test
    fun voiceSlotInsertAppendsToText() {
        val host = FormHost(fieldTrailing = { name, insert -> Text("voice:$name", Modifier.clickable { insert("abc") }) })
        show(Docs.oneRow(input("text")), host)
        typeEach(control(), "x")
        rule.onNodeWithText("voice:f").performClick()
        assertEquals("xabc", text())
    }

    @Test
    fun refusedNumberEditKeepsTheCaret() {
        show(Docs.oneRow(input("number")))
        typeEach(control(), "12")
        control().performTextInputSelection(TextRange(1))
        control().performTextInput("a")
        assertEquals("12", text())
        rule.waitForIdle()
        assertEquals(TextRange(1), control().fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        // An accepted edit still lands at the caret.
        control().performTextInput("5")
        assertEquals("152", text())
    }

    @Test
    fun textareaShowsRowsLines() {
        show(
            Docs.oneRow(
                "{\"id\":\"t1\",\"type\":\"textarea\",\"fieldName\":\"g\",\"rows\":2}",
                "{\"id\":\"t2\",\"type\":\"textarea\",\"fieldName\":\"k\",\"rows\":6}",
            ),
        )
        val h2 = rule.onNodeWithTag("control:t1").layoutBounds().let { it.bottom - it.top }
        val h6 = rule.onNodeWithTag("control:t2").layoutBounds().let { it.bottom - it.top }
        assertTrue("6 rows ($h6) taller than 2 rows ($h2)", h6 > h2 + 40.dp)
    }
}
