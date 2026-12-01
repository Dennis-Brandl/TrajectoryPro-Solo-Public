package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.FormEvent
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.state.TimerPhase
import com.trajectorypro.solo.formkit.testkit.FakeFormClock
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TimerBlockTest {
    @get:Rule
    val rule = createComposeRule()

    private val clock = FakeFormClock()
    private val events = mutableListOf<FormEvent>()
    private lateinit var state: StepFormState

    private val timer =
        "{\"id\":\"t1\",\"type\":\"timer\",\"label\":\"Soak\",\"fieldName\":\"soak\",\"durationSeconds\":300,\"direction\":\"countdown\"}"
    private val input = "{\"id\":\"ks-input\",\"type\":\"textInput\",\"fieldName\":\"f\"}"

    private var width by mutableStateOf(600)

    /** The ticker is an endless delay loop, so the test drives virtual time by hand. */
    private fun show(doc: JsonObject) {
        rule.mainClock.autoAdvance = false
        state = StepFormState(
            "step-1", FormDocumentParser.parse(FormDocumentParser.accept(doc)!!), emptyMap(), clock,
            onEvent = { events += it },
        )
        rule.setContent { Forced(width.dp) { FormDocumentView(state, FormHost()) } }
        rule.mainClock.advanceTimeByFrame()
    }

    /** Moves the fake clock, then lets one virtual second pass so the ticker and the display sample it. */
    private fun pass(seconds: Long) {
        clock.advanceSeconds(seconds)
        rule.mainClock.advanceTimeBy(1000)
    }

    private fun display() = rule.onNodeWithTag("timer:t1")
    private fun stop() = rule.onAllNodesWithTag("timer-stop:t1")
    private fun soak() = (state.values.value["soak"] as? FieldValue.Text)?.v

    @Test
    fun countdownShowsFiveMinutesThenOneSecondLess() {
        show(Docs.oneRow(timer))
        display().assertTextEquals("05:00")
        pass(1)
        display().assertTextEquals("04:59")
    }

    @Test
    fun sleepingPastTheEndSettlesAtDuration() {
        show(Docs.oneRow(timer))
        pass(3600)
        display().assertTextEquals("00:00")
        stop().assertCountEquals(0)
        assertEquals("300", soak())
    }

    @Test
    fun stopFreezesAtElapsedAndEmitsInOrder() {
        show(Docs.oneRow(timer))
        clock.advanceSeconds(42)
        rule.onNodeWithTag("timer-stop:t1").performClick()
        rule.mainClock.advanceTimeByFrame()
        display().assertTextEquals("04:18")
        stop().assertCountEquals(0)
        assertEquals("42", soak())
        // Frozen: more time changes nothing.
        pass(30)
        display().assertTextEquals("04:18")
        assertEquals(
            listOf(
                FormEvent.TimerState("soak", TimerPhase.RUNNING, 0),
                FormEvent.TimerState("soak", TimerPhase.STOPPED, 42),
                FormEvent.Validation(true, emptyList()),
                FormEvent.FieldChange("soak", FieldValue.Text("42")),
                FormEvent.Validation(true, emptyList()),
            ),
            events,
        )
    }

    @Test
    fun rotationKeepsTheCountdownAndTheTypedValue() {
        width = 380
        show(Docs.oneRow(timer, input))
        rule.onNodeWithTag("control:ks-input").performTextInput("hello")
        pass(10)
        display().assertTextEquals("04:50")
        for (w in listOf(1440, 380)) {
            width = w
            rule.mainClock.advanceTimeByFrame()
            rule.mainClock.advanceTimeByFrame()
            display().assertTextEquals("04:50")
        }
        pass(5)
        display().assertTextEquals("04:45")
        assertEquals("hello", (state.values.value["f"] as FieldValue.Text).v)
        assertEquals(1, events.count { it is FormEvent.TimerState && it.state == TimerPhase.RUNNING })
    }

    @Test
    fun aTimerHiddenOnPhoneStillSettles() {
        width = 380
        val hidden = timer.dropLast(1) + ",\"layout\":{\"visible\":{\"base\":true,\"phone\":false}}}"
        show(Docs.oneRow(hidden))
        rule.onAllNodesWithTag("timer:t1").assertCountEquals(0)
        pass(301)
        assertTrue(state.settledTimers.value.contains("soak"))
        assertEquals("300", soak())
    }
}
