package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.buttons.ButtonBarStyle
import com.trajectorypro.solo.formkit.buttons.JobState
import com.trajectorypro.solo.formkit.buttons.prepareStepDocument
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.testkit.Corpus
import com.trajectorypro.solo.formkit.testkit.FakeFormClock
import com.trajectorypro.solo.formkit.ui.Docs.withTallContent
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StepFormTest {
    @get:Rule
    val rule = createComposeRule()

    private val pressed = mutableListOf<ButtonJob>()
    private val bar = ButtonBarStyle(null, null, null, null)
    private var jobsState by mutableStateOf<Map<ButtonJob, JobState>>(emptyMap())
    private var kindState by mutableStateOf(StepKind.CONTINUE)
    private var lockedState by mutableStateOf(false)
    private lateinit var formState: StepFormState

    private fun edge(name: String): JsonObject = Corpus.all().first { it.first == "corpus/edge/$name.json" }.second

    private fun show(
        raw: JsonObject,
        kind: StepKind = StepKind.CONTINUE,
        fixed: Boolean,
        width: Dp = 380.dp,
        height: Dp = 640.dp,
        jobs: Map<ButtonJob, JobState> = emptyMap(),
    ) {
        jobsState = jobs
        kindState = kind
        val state = StepFormState("step-1", prepareStepDocument(raw, kind, fixed), emptyMap(), FakeFormClock())
        formState = state
        rule.setContent {
            FormTheme(dark = false) {
                Forced(width, height) {
                    StepForm(
                        state, kindState, if (fixed) bar else null,
                        FormHost(jobs = jobsState, onJob = { pressed += it }),
                        BarAction(true) {}, BarAction(true) {}, null,
                        locked = lockedState,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun bounds(tag: String) = rule.onNodeWithTag(tag).layoutBounds()

    private fun assertBarAtBottom(label: String) {
        val root = bounds(STEP_FORM_TAG)
        val b = bounds(StepBarTags.BAR)
        assertEquals("$label: bar bottom", root.bottom.value, b.bottom.value, 0.5f)
    }

    @Test
    fun longFormKeepsTheRowAtTheBottomBeforeAndAfterScrolling() {
        show(Docs.kitchenSink(), fixed = true)
        assertBarAtBottom("before scroll")
        rule.onNodeWithTag(FormTags.block("ks-esig")).performScrollTo()
        rule.waitForIdle()
        assertBarAtBottom("after scroll")
        // The last block ends above the row, never under it.
        assertTrue(bounds(FormTags.block("ks-esig")).bottom <= bounds(StepBarTags.BAR).top + 0.5.dp)
        // ks-footer held only a button: stripping removed it.
        rule.onAllNodesWithTag(FormTags.section("ks-footer")).assertCountEquals(0)
        rule.onAllNodesWithText("Retry scan").assertCountEquals(0)
        rule.onNodeWithText("Continue").assertExists()
    }

    @Test
    fun aFooterWithTextFlowsAboveTheRow() {
        show(edge("edge-strip").withTallContent(), fixed = true)
        rule.onAllNodesWithText("Footnote").assertCountEquals(1)
        // The footer scrolls with the content: it starts below the visible region.
        val barTop = bounds(StepBarTags.BAR).top
        assertTrue("footnote starts at ${bounds(FormTags.block("ft1")).top}", bounds(FormTags.block("ft1")).top > barTop)
        rule.onNodeWithTag(FormTags.block("ft1")).performScrollTo()
        rule.waitForIdle()
        assertTrue(bounds(FormTags.block("ft1")).bottom <= bounds(StepBarTags.BAR).top + 0.5.dp)
        assertBarAtBottom("footer scrolled in")
        // The all-button footer is gone; the mixed one stays, its button stripped.
        rule.onAllNodesWithTag(FormTags.section("f-buttons")).assertCountEquals(0)
        rule.onAllNodesWithTag(FormTags.block("fb3")).assertCountEquals(0)
    }

    @Test
    fun aShortFormHasTheRowAtTheBottomEdge() {
        val doc = Docs.json(
            """{"version":2,"sections":[{"id":"s","role":"content","rows":[
              {"id":"r1","blocks":[{"id":"l1","type":"text","content":"Line one"}]},
              {"id":"r2","blocks":[{"id":"l2","type":"text","content":"Line two"}]}]}]}""",
        )
        show(doc, fixed = true, height = 800.dp)
        assertBarAtBottom("short form")
        assertTrue(bounds(FormTags.block("l2")).bottom < bounds(StepBarTags.BAR).top - 100.dp)
        assertEquals(800f, bounds(StepBarTags.BAR).bottom.value, 0.5f)
    }

    @Test
    fun aLegacyStepKeepsTheConvertedButtonStickyWhileScrolling() {
        // The job-less ks-button of the kitchen sink becomes the Continue job (K.4 step 1): nothing is added.
        show(Docs.kitchenSink(), fixed = false)
        rule.onAllNodesWithTag("button:pilot-step-button-3").assertCountEquals(0)
        val root = bounds(STEP_FORM_TAG)
        val before = bounds("button:ks-button")
        assertTrue("inside the box", before.bottom <= root.bottom && before.top >= root.top)
        rule.onNodeWithTag(FormTags.block("ks-esig")).performScrollTo()
        rule.waitForIdle()
        val after = bounds("button:ks-button")
        assertEquals(before.top.value, after.top.value, 0.5f)
        assertEquals(before.bottom.value, after.bottom.value, 0.5f)
        rule.onNodeWithText("Retry scan").assertExists()
        rule.onAllNodesWithTag(StepBarTags.BAR).assertCountEquals(0)
    }

    @Test
    fun aLegacyStepWithoutButtonsGetsAnAddedContinueInTheStickyFooter() {
        show(Docs.oneRow("""{"id":"t","type":"text","content":"Read"}""").withTallContent(), fixed = false)
        val root = bounds(STEP_FORM_TAG)
        val b = bounds("button:pilot-step-button-3")
        assertTrue("sticky at the bottom", b.bottom <= root.bottom && b.top > root.top + 300.dp)
        rule.onNodeWithText("Continue").assertExists()
        rule.onNodeWithTag(FormTags.block("tall-40")).performScrollTo()
        rule.waitForIdle()
        assertEquals(b.top.value, bounds("button:pilot-step-button-3").top.value, 0.5f)
    }

    @Test
    fun aLegacyYesNoStepGetsAddedYesAndNoWhereNoneExist() {
        // edge-buttons-continue has no yes/no and no footer: both are added in a new footer (K.4 step 2).
        show(edge("edge-buttons-continue"), kind = StepKind.YESNO, fixed = false)
        rule.onNodeWithTag("button:pilot-step-button-3").assertExists()
        rule.onNodeWithTag("button:pilot-step-button-4").assertExists()
        rule.onNodeWithText("Yes").assertExists()
        rule.onNodeWithText("No").assertExists()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ctrlEnter() {
        rule.onNodeWithTag(STEP_FORM_TAG).performSemanticsAction(SemanticsActions.RequestFocus)
        rule.onNodeWithTag(STEP_FORM_TAG).performKeyInput {
            keyDown(Key.CtrlLeft)
            keyDown(Key.Enter)
            keyUp(Key.Enter)
            keyUp(Key.CtrlLeft)
        }
        rule.waitForIdle()
    }

    @Test
    fun ctrlEnterPressesAnEnabledContinue() {
        show(Docs.kitchenSink(), fixed = true, jobs = mapOf(ButtonJob.CONTINUE to JobState(true, "Continue")))
        ctrlEnter()
        assertEquals(listOf(ButtonJob.CONTINUE), pressed)
    }


    @Test
    fun ctrlEnterDoesNothingOnADisabledContinue() {
        show(Docs.kitchenSink(), fixed = true, jobs = mapOf(ButtonJob.CONTINUE to JobState(false, "Continue")))
        ctrlEnter()
        assertTrue(pressed.isEmpty())
        // Control: the same key path fires as soon as Continue is enabled, so the empty list means "refused".
        jobsState = mapOf(ButtonJob.CONTINUE to JobState(true, "Continue"))
        rule.waitForIdle()
        ctrlEnter()
        assertEquals(listOf(ButtonJob.CONTINUE), pressed)
    }

    @Test
    fun ctrlEnterNeverPressesYesOrNo() {
        val all = mapOf(
            ButtonJob.YES to JobState(true, "Yes"),
            ButtonJob.NO to JobState(true, "No"),
            ButtonJob.CONTINUE to JobState(true, "Continue"),
        )
        show(edge("edge-buttons-yesno"), kind = StepKind.YESNO, fixed = true, jobs = all)
        ctrlEnter()
        assertTrue(pressed.isEmpty())
        // Control: with every job enabled, the same key path fires as soon as the step is a Continue step.
        kindState = StepKind.CONTINUE
        rule.waitForIdle()
        ctrlEnter()
        assertEquals(listOf(ButtonJob.CONTINUE), pressed)
    }

    private fun requiredDoc() = Docs.oneRow(
        """{"id":"w","type":"textInput","fieldName":"weight","label":"Weight","required":true}""",
    )

    @Test
    fun theGateDrivesContinueWhenTheHostPassesNoJobs() {
        show(requiredDoc(), fixed = true)
        rule.onNodeWithText("Continue").assertIsNotEnabled()
        ctrlEnter()
        assertTrue("refused while required fields are empty", pressed.isEmpty())
        // Control: filling the field enables Continue and the same key path fires.
        rule.runOnIdle { formState.edit("weight", FieldValue.Text("12")) }
        rule.waitForIdle()
        rule.onNodeWithText("Continue").assertIsEnabled()
        ctrlEnter()
        assertEquals(listOf(ButtonJob.CONTINUE), pressed)
    }

    @Test
    fun lockedDisablesContinueEvenWhenTheGateIsOpen() {
        show(requiredDoc(), fixed = true)
        rule.runOnIdle { formState.edit("weight", FieldValue.Text("12")) }
        rule.waitForIdle()
        rule.onNodeWithText("Continue").assertIsEnabled()
        lockedState = true
        rule.waitForIdle()
        rule.onNodeWithText("Continue").assertIsNotEnabled()
        ctrlEnter()
        assertTrue(pressed.isEmpty())
    }

    @Test
    fun theLegacyInFormContinueFollowsTheSameGate() {
        show(requiredDoc(), fixed = false)
        rule.onNodeWithText("Continue").assertIsNotEnabled()
        rule.runOnIdle { formState.edit("weight", FieldValue.Text("12")) }
        rule.waitForIdle()
        rule.onNodeWithText("Continue").assertIsEnabled()
    }
}
