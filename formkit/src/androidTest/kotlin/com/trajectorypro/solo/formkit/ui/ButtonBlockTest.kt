package com.trajectorypro.solo.formkit.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.buttons.JobState
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.state.FormEvent
import com.trajectorypro.solo.formkit.ui.blocks.ButtonLookKey
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.testkit.FakeFormClock
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ButtonBlockTest {
    @get:Rule
    val rule = createComposeRule()

    private val events = mutableListOf<FormEvent>()
    private val jobs = mutableListOf<ButtonJob>()

    private fun button(extra: String = "", label: String = "Go") =
        "{\"id\":\"b1\",\"type\":\"button\",\"label\":\"$label\",\"outputValue\":\"go\"$extra}"

    private fun show(doc: JsonObject, host: FormHost = FormHost()) {
        val state = StepFormState(
            "step-1", FormDocumentParser.parse(FormDocumentParser.accept(doc)!!), emptyMap(), FakeFormClock(),
            onEvent = { events += it },
        )
        rule.setContent {
            FormTheme(dark = false) { Forced(600.dp) { FormDocumentView(state, host.copy(onJob = { jobs += it })) } }
        }
        rule.waitForIdle()
    }

    private fun states(enabled: Boolean = true) =
        mapOf(ButtonJob.CONTINUE to JobState(enabled, "Continue"), ButtonJob.YES to JobState(enabled, "Yes"))

    private fun look(tag: String = "button:b1") = rule.onNodeWithTag(tag).fetchSemanticsNode().config[ButtonLookKey]

    @Test
    fun jobLabelIsSignedWhenSigned() {
        show(Docs.oneRow(button(",\"job\":\"continue\"", label = "")), FormHost(jobs = states(), signed = true))
        rule.onNodeWithText("Sign & Continue").assertExists()
    }

    @Test
    fun disabledJobButtonEmitsNothing() {
        show(Docs.oneRow(button(",\"job\":\"continue\"")), FormHost(jobs = states(enabled = false)))
        rule.onNodeWithTag("button:b1").assertIsNotEnabled().performClick()
        assertTrue(events.none { it is FormEvent.Job })
        assertTrue(jobs.isEmpty())
    }

    @Test
    fun enabledJobButtonEmitsJobAndCallsHost() {
        show(Docs.oneRow(button(",\"job\":\"continue\"")), FormHost(jobs = states()))
        rule.onNodeWithTag("button:b1").assertIsEnabled().performClick()
        assertEquals(listOf<FormEvent>(FormEvent.Job("b1", ButtonJob.CONTINUE)), events.filterIsInstance<FormEvent.Job>())
        assertEquals(listOf(ButtonJob.CONTINUE), jobs)
    }

    @Test
    fun jobLessButtonIsDisabledUntilActionsAreEnabled() {
        show(Docs.oneRow(button()))
        rule.onNodeWithTag("button:b1").assertIsNotEnabled().performClick()
        assertTrue(events.none { it is FormEvent.Action })
    }

    @Test
    fun jobLessButtonEmitsActionWhenEnabled() {
        show(Docs.oneRow(button()), FormHost(actionsEnabled = true))
        rule.onNodeWithTag("button:b1").performClick()
        assertEquals(listOf<FormEvent>(FormEvent.Action("b1", "go")), events.filterIsInstance<FormEvent.Action>())
    }

    @Test
    fun unreadableAuthoredColourFallsBackToAccent() {
        show(Docs.oneRow(button(",\"color\":\"#ffff00\"")), FormHost(actionsEnabled = true))
        assertEquals(FormColors.Light.accent, look().fill)
    }

    @Test
    fun readableAuthoredColourReplacesTheBackground() {
        show(Docs.oneRow(button(",\"color\":\"#16a34a\"")), FormHost(actionsEnabled = true))
        assertEquals(Color(0xFF16A34A), look().fill)
    }

    @Test
    fun secondaryHasAnOutline() {
        show(Docs.oneRow(button(",\"emphasis\":\"secondary\"")), FormHost(actionsEnabled = true))
        assertEquals(FormColors.Light.border, look().outline)
        assertEquals(FormColors.Light.surface, look().fill)
    }

    @Test
    fun minimumSizeIs44Dp() {
        show(Docs.oneRow(button(label = "")), FormHost(actionsEnabled = true))
        val b = rule.onNodeWithTag("button:b1").layoutBounds()
        assertTrue("height ${b.bottom - b.top}", b.bottom - b.top >= 44.dp)
        assertTrue("width ${b.right - b.left}", b.right - b.left >= 44.dp)
    }

    @Test
    fun alignEndPlacesTheButtonAtTheRightEdge() {
        show(Docs.oneRow(button(",\"layout\":{\"align\":\"end\"}")), FormHost(actionsEnabled = true))
        val cell = rule.onNodeWithTag("block:b1").layoutBounds()
        val b = rule.onNodeWithTag("button:b1").layoutBounds()
        assertEquals(cell.right.value, b.right.value, 1f)
    }
}
