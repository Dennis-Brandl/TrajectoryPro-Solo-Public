package com.trajectorypro.solo.formkit.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.buttons.ButtonBarStyle
import com.trajectorypro.solo.formkit.buttons.JobState
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.ui.blocks.ButtonLookKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StepButtonBarTest {
    @get:Rule
    val rule = createComposeRule()

    private val pressed = mutableListOf<ButtonJob>()
    private var backs = 0
    private var stops = 0

    private fun continueJobs(enabled: Boolean = true) = mapOf(ButtonJob.CONTINUE to JobState(enabled, "Continue"))
    private fun yesNoJobs(enabled: Boolean = true) = mapOf(
        ButtonJob.YES to JobState(enabled, "Yes"),
        ButtonJob.NO to JobState(enabled, "No"),
    )

    private fun show(
        kind: StepKind = StepKind.CONTINUE,
        jobs: Map<ButtonJob, JobState> = continueJobs(),
        style: ButtonBarStyle? = null,
        signed: Boolean = false,
        width: Dp = 768.dp,
        compact: Boolean? = null,
        dark: Boolean = false,
    ) {
        rule.setContent {
            FormTheme(dark = dark) {
                Forced(width, 200.dp) {
                    StepButtonBar(
                        kind, jobs, style, signed, null, { pressed += it },
                        BarAction(true) { backs++ }, BarAction(true) { stops++ }, compact,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun fill(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().config[ButtonLookKey].fill

    @Test
    fun continueLabel() {
        show()
        rule.onNodeWithText("Continue").assertExists()
    }

    @Test
    fun signedContinueLabel() {
        show(signed = true)
        rule.onNodeWithText("Sign & Continue").assertExists()
    }

    @Test
    fun yesNoLabelsAndNoIsNeverSigned() {
        show(StepKind.YESNO, yesNoJobs(), signed = true)
        rule.onNodeWithText("Sign & Yes").assertExists()
        rule.onNodeWithText("No").assertExists()
        rule.onAllNodesWithText("Sign & No").assertCountEquals(0)
    }

    @Test
    fun plainYesNoLabels() {
        show(StepKind.YESNO, yesNoJobs())
        rule.onNodeWithText("Yes").assertExists()
        rule.onNodeWithText("No").assertExists()
        rule.onAllNodesWithText("Continue").assertCountEquals(0)
    }

    @Test
    fun unreadableYesColourFallsBackToAccent() {
        show(StepKind.YESNO, yesNoJobs(), style = ButtonBarStyle(null, null, "#ffff00", "#16a34a"))
        assertEquals(FormColors.Light.accent, fill(StepBarTags.job(ButtonJob.YES)))
        assertEquals(Color(0xFF16A34A), fill(StepBarTags.job(ButtonJob.NO)))
    }

    @Test
    fun readableContinueColourIsUsed() {
        show(style = ButtonBarStyle(null, "#16a34a", null, null))
        assertEquals(Color(0xFF16A34A), fill(StepBarTags.job(ButtonJob.CONTINUE)))
    }

    @Test
    fun disabledButtonDropsTheAuthoredColour() {
        show(jobs = continueJobs(false), style = ButtonBarStyle(null, "#16a34a", null, null))
        assertEquals(FormColors.Light.surface, fill(StepBarTags.job(ButtonJob.CONTINUE)))
    }

    @Test
    fun barBackgroundIsOpaqueSurfaceInBothModes() {
        show()
        val light = rule.onNodeWithTag(StepBarTags.BAR).fetchSemanticsNode().config[StepBarSurfaceKey]
        assertEquals(FormColors.Light.surface, light)
        assertEquals(1f, light.alpha, 0f)
    }

    @Test
    fun darkBarBackgroundIsTheDarkSurface() {
        show(dark = true)
        assertEquals(FormColors.Dark.surface, rule.onNodeWithTag(StepBarTags.BAR).fetchSemanticsNode().config[StepBarSurfaceKey])
    }

    @Test
    fun backAndStopAreHiddenOnANarrowRowAndShownOnAWideOne() {
        show(width = 380.dp, compact = null)
        rule.onAllNodesWithText("Back").assertCountEquals(0)
        rule.onAllNodesWithText("Stop").assertCountEquals(0)
    }

    @Test
    fun backAndStopAppearExactlyOnceAtTablet() {
        show(width = 768.dp, compact = null)
        rule.onAllNodesWithText("Back").assertCountEquals(1)
        rule.onAllNodesWithText("Stop").assertCountEquals(1)
        rule.onNodeWithTag(StepBarTags.BACK).performClick()
        rule.onNodeWithTag(StepBarTags.STOP).performClick()
        assertEquals(1, backs)
        assertEquals(1, stops)
    }

    @Test
    fun hostCompactHidesBackAndStopOnAWideRow() {
        show(width = 768.dp, compact = true)
        rule.onAllNodesWithText("Back").assertCountEquals(0)
        rule.onAllNodesWithText("Stop").assertCountEquals(0)
    }

    @Test
    fun hostNotCompactShowsBackAndStopOnANarrowRow() {
        show(width = 380.dp, compact = false)
        rule.onAllNodesWithText("Back").assertCountEquals(1)
        rule.onAllNodesWithText("Stop").assertCountEquals(1)
    }

    @Test
    fun stopOutlineIsTheMutedTextColour() {
        show()
        val look = rule.onNodeWithTag(StepBarTags.STOP).fetchSemanticsNode().config[ButtonLookKey]
        assertEquals(FormColors.Light.textMuted, look.outline)
        assertEquals(Color.Transparent, look.fill)
    }

    @Test
    fun backAndStopAreAtLeast44Dp() {
        show()
        for (tag in listOf(StepBarTags.BACK, StepBarTags.STOP)) {
            val b = rule.onNodeWithTag(tag).layoutBounds()
            assertTrue("$tag height ${b.bottom - b.top}", b.bottom - b.top >= 44.dp)
            assertTrue("$tag width ${b.right - b.left}", b.right - b.left >= 44.dp)
        }
    }

    @Test
    fun anEnabledButtonCallsOnJobDirectly() {
        show()
        rule.onNodeWithTag(StepBarTags.job(ButtonJob.CONTINUE)).assertIsEnabled().performClick()
        assertEquals(listOf(ButtonJob.CONTINUE), pressed)
    }

    @Test
    fun aDisabledContinueDoesNothing() {
        show(jobs = continueJobs(false))
        rule.onNodeWithTag(StepBarTags.job(ButtonJob.CONTINUE)).assertIsNotEnabled().performClick()
        assertTrue(pressed.isEmpty())
    }
}
