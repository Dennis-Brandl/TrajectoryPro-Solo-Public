package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.WhereItem
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.ui.StepBarTags
import com.trajectorypro.solo.run.RunCopy
import com.trajectorypro.solo.shell.Routes
import com.trajectorypro.solo.shell.runRoute
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Plan 5 Task 8: the run screen over a [FakeRunGateway]. */
@RunWith(AndroidJUnit4::class)
class RunScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val runs = FakeRunGateway()
    private lateinit var nav: NavHostController

    /** The run route of [instance] in a nav graph whose start is a stand-in Running tab, drawn [width] wide. */
    private fun show(width: Dp, step: String? = null, instance: String = "i1") {
        compose.setContent {
            val n = rememberNavController().also { nav = it }
            Box(Modifier.fillMaxSize().wrapContentWidth(Alignment.Start, unbounded = true).requiredWidth(width)) {
                NavHost(n, startDestination = Routes.RUNNING) {
                    composable(Routes.RUNNING) { Text("Running") }
                    composable(Routes.HISTORY_DETAIL) { Text("History") }
                    runRoute(n, runs, StubLibrary(), onLeave = { n.popBackStack(Routes.RUNNING, inclusive = false) })
                }
            }
            LaunchedEffect(Unit) { n.navigate(Routes.run(instance, step)) }
        }
    }

    /** `i1` waits on `s1` ("Step s1"); `i2` waits on `t1` ("Step t1"). */
    private fun twoRuns(status: String = "running", paused: Boolean = false) {
        val s1 = stepView("i1", "s1", paused = paused)
        runs.liveRuns = listOf(
            liveRun("i1", status, activeStep("s1", state = if (paused) StepState.PAUSED else StepState.WAITING_USER)),
            liveRun("i2", "running", activeStep("t1")),
        )
        runs.stepViews["i1" to "s1"] = s1
        runs.stepViews["i2" to "t1"] = stepView("i2", "t1")
        runs.specs["i1"] = JsonObject(emptyMap())
        runs.specs["i2"] = JsonObject(emptyMap())
    }

    private fun tag(t: String): SemanticsNodeInteraction = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun merged(t: String): SemanticsNodeInteraction = compose.onNodeWithTag(t)
    private fun count(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun waitFor(t: String, ms: Long = 5_000) = compose.waitUntil(ms) { count(t) > 0 }
    private fun click(t: String) = tag(t).performSemanticsAction(SemanticsActions.OnClick)
    private fun descCount(d: String) = compose.onAllNodes(hasContentDescription(d), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun text(t: String): String =
        tag(t).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") { it.text }
    /** Back closes the sheet first (it never reaches the run screen's Back); the activity then tears down cleanly. */
    private fun closeSheet() {
        Espresso.pressBack()
        compose.waitUntil(5_000) { count("where-sheet") == 0 }
        assertTrue(runs.backs.isEmpty())
    }
    private fun openMenu() { waitFor("run-menu"); click("run-menu"); waitFor("menu:where") }

    @Test
    fun at400dpBackIsInTheTopBarAndStopInTheMenu() {
        twoRuns()
        show(400.dp)
        waitFor(StepBarTags.BAR)
        tag("run-title").assertTextEquals("Step s1")
        tag("run-subtitle").assertTextEquals("RW-i1 · Master")
        // The workflow line is on top, the step name under it.
        assertTrue(tag("run-subtitle").getBoundsInRoot().bottom <= tag("run-title").getBoundsInRoot().top)
        assertEquals(1, count("topbar:back"))
        assertEquals(1, descCount("Back"))
        assertEquals(0, count(StepBarTags.BACK))
        assertEquals(0, count(StepBarTags.STOP))
        openMenu()
        assertEquals(1, count("menu:stop"))
        merged("menu:stop").assertTextEquals("Stop workflow…")
        assertEquals(1, count("menu:where"))
        assertEquals(1, count("menu:pause"))
        assertEquals(1, count("menu:abort"))
    }

    @Test
    fun at900dpBackAndStopAreInTheRowOnly() {
        twoRuns()
        show(900.dp)
        waitFor(StepBarTags.BAR)
        assertEquals(1, count(StepBarTags.BACK))
        assertEquals(1, count(StepBarTags.STOP))
        assertEquals(0, count("topbar:back"))
        openMenu()
        assertEquals(0, count("menu:stop"))
        assertEquals(1, count("menu:where"))
    }

    /** `i1` waits on one `s1` built by [view]. */
    private fun oneStep(view: com.trajectorypro.solo.engine.core.StepView) {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("s1")))
        runs.stepViews["i1" to "s1"] = view
        runs.specs["i1"] = JsonObject(emptyMap())
    }

    private fun noStopAt(w: Dp) {
        oneStep(stepView("i1", "s1", allowStop = false))
        show(w)
        waitFor(StepBarTags.BAR)
        assertEquals(0, count(StepBarTags.STOP))
        openMenu()
        assertEquals(1, count("menu:where"))
        assertEquals(0, count("menu:stop"))
    }

    @Test fun withoutAllowStopThereIsNoStopAt400dp() = noStopAt(400.dp)

    @Test fun withoutAllowStopThereIsNoStopAt900dp() = noStopAt(900.dp)

    @Test
    fun withoutBackAvailableThereIsNoBackAt900dp() {
        oneStep(stepView("i1", "s1", backAvailable = false))
        show(900.dp)
        waitFor(StepBarTags.BAR)
        assertEquals(0, count(StepBarTags.BACK))
        assertEquals(0, count("topbar:back"))
        assertEquals(1, count(StepBarTags.STOP))
    }

    @Test
    fun aLegacyStepWithAllowStopOffersStopInTheMenuAtAnyWidth() {
        oneStep(stepView("i1", "s1").copy(buttonBar = null))
        show(900.dp)
        waitFor(com.trajectorypro.solo.formkit.ui.STEP_FORM_TAG)
        assertEquals(0, count(StepBarTags.BAR))
        assertEquals(0, count("topbar:back")) // Back is fixed-row only (engine rule)
        openMenu()
        assertEquals(1, count("menu:stop"))
    }

    @Test
    fun stopFromTheMenuAsksAndSendsTheCappedReason() {
        twoRuns()
        show(400.dp)
        waitFor(StepBarTags.BAR)
        openMenu()
        click("menu:stop")
        waitFor("stop-dialog")
        tag("stop-question").assertTextEquals(RunCopy.stopQuestion("RW-i1"))
        tag("reason").performTextInput("x".repeat(600))
        click("confirm")
        compose.waitUntil(5_000) { runs.stopsFromStep.isNotEmpty() }
        assertEquals(500, runs.stopsFromStep.single().reason!!.length)
    }

    @Test
    fun aBlankStopReasonIsSentAsNull() {
        twoRuns()
        show(900.dp)
        waitFor(StepBarTags.STOP)
        click(StepBarTags.STOP)
        waitFor("stop-dialog")
        tag("reason").performTextInput("   ")
        click("confirm")
        compose.waitUntil(5_000) { runs.stopsFromStep.isNotEmpty() }
        assertEquals(null, runs.stopsFromStep.single().reason)
    }

    @Test
    fun pausedShowsTheCopyAndDisablesTheButtons() {
        twoRuns(status = "paused", paused = true)
        show(900.dp)
        waitFor("paused-banner")
        tag("paused-banner").assertTextEquals(RunCopy.PAUSED)
        tag(StepBarTags.job(ButtonJob.CONTINUE)).assertIsNotEnabled()
        tag(StepBarTags.BACK).assertIsNotEnabled()
        tag(StepBarTags.STOP).assertIsNotEnabled()
        openMenu()
        assertEquals(1, count("menu:resume"))
        assertEquals(0, count("menu:pause"))
    }

    @Test
    fun theSwitcherListsEveryWaitingStepAndAnotherRunsNavigatesToIt() {
        twoRuns()
        show(400.dp)
        waitFor("switcher-current")
        // Always the step on screen, with its place among the waiting steps (second phone pass).
        tag("switcher-current-label").assertTextEquals("Step s1 · RW-i1")
        tag("switcher-position").assertTextEquals("1 of 2")
        assertEquals(0, count("switch:i2:t1")) // the others only show in the list
        click("switcher-current")
        waitFor("switch:i2:t1")
        tag("switch-label:i1:s1").assertTextEquals("Step s1 · RW-i1")
        tag("switch-label:i2:t1").assertTextEquals("Step t1 · RW-i2")
        click("switch:i2:t1")
        compose.waitUntil(5_000) { nav.currentBackStackEntry?.arguments?.getString(Routes.ARG_INSTANCE_ID) == "i2" }
        assertEquals("t1", nav.currentBackStackEntry?.arguments?.getString(Routes.ARG_STEP))
        compose.waitUntil(5_000) { runCatching { tag("run-title").assertTextEquals("Step t1"); true }.getOrDefault(false) }
        // The switch replaced the run screen: system Back goes to Running, not to the first run.
        assertEquals(Routes.RUNNING, nav.previousBackStackEntry?.destination?.route)
    }

    @Test
    fun theSwitcherArrowsWrapRoundTheWaitingSteps() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("s1"), activeStep("s2", startedAt = 200L), activeStep("s3", startedAt = 300L)))
        for ((row, at) in listOf("s1" to 100L, "s2" to 200L, "s3" to 300L)) runs.stepViews["i1" to row] = stepView("i1", row, startedAt = at)
        runs.specs["i1"] = JsonObject(emptyMap())
        show(400.dp)
        compose.waitUntil(5_000) { titleIs("Step s1") }
        tag("switcher-position").assertTextEquals("1 of 3")
        click("switch-previous") // before the first: the last
        compose.waitUntil(5_000) { titleIs("Step s3") }
        tag("switcher-position").assertTextEquals("3 of 3")
        click("switch-next") // past the last: the first
        compose.waitUntil(5_000) { titleIs("Step s1") }
        click("switch-next")
        compose.waitUntil(5_000) { titleIs("Step s2") }
        tag("switcher-current-label").assertTextEquals("Step s2 · RW-i1")
    }

    @Test
    fun noSwitcherWithoutOtherSteps() {
        twoRuns()
        runs.liveRuns = runs.liveRuns.take(1)
        show(400.dp)
        waitFor(StepBarTags.BAR)
        assertEquals(0, count("switcher"))
    }

    @Test
    fun waitingShowsContinueNowWhichForceCompletesWithTheReason() {
        val gate = activeStep("g1", state = StepState.WAITING_GATE, type = StepType.GATE).copy(stepName = "Cure", wakeAt = System.currentTimeMillis() + 125_000)
        val long = activeStep("g2", state = StepState.WAITING_GATE, type = StepType.GATE).copy(stepName = "Soak", wakeAt = System.currentTimeMillis() + (112 * 60_000L) + 30_000)
        runs.liveRuns = listOf(liveRun("i1", "running", gate, long))
        show(400.dp)
        waitFor("waiting:g1")
        tag("state:g1").assertTextEquals("Waiting on gate")
        assertTrue(text("timer:g1"), Regex("Opens in 2:0[0-5]").matches(text("timer:g1")))
        tag("timer:g2").assertTextEquals("Opens in 1 h 52 min")
        click("continue:g1")
        waitFor("reason")
        tag("reason").performTextInput("ready early")
        click("confirm")
        compose.waitUntil(5_000) { runs.forceCompletes.isNotEmpty() }
        assertEquals(FakeRunGateway.ForceComplete("i1", "g1", "ready early"), runs.forceCompletes.single())
    }

    @Test
    fun continueNowCancelSendsNothing() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("g1", state = StepState.WAITING_GATE, type = StepType.GATE)))
        show(400.dp)
        waitFor("continue:g1")
        click("continue:g1")
        waitFor("cancel")
        click("cancel")
        compose.waitForIdle()
        assertEquals(0, count("reason"))
        assertTrue(runs.forceCompletes.isEmpty())
    }

    @Test
    fun aRunQueuedForAResourceSaysWhatItWaitsFor() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("a1", state = StepState.READY, type = StepType.SCRIPT)))
        runs.resourceWaits["i1"] = listOf("Press", "Oven")
        show(400.dp)
        waitFor("run-resource-wait")
        tag("run-resource-wait").assertTextEquals("Waiting for Press, Oven")
        assertEquals(0, count("run-working"))
        runs.resourceWaits.remove("i1") // granted: back to Working…
        runs.emitChange()
        waitFor("run-working")
    }

    // ── swipe between waiting steps (phone pass) ──

    private fun titleIs(name: String) = runCatching { tag("run-title").assertTextEquals(name); true }.getOrDefault(false)

    @Test
    fun aSwipeLeftOpensTheNextWaitingStepAndRightComesBack() {
        twoRuns()
        show(400.dp)
        waitFor(StepBarTags.BAR)
        compose.waitUntil(5_000) { titleIs("Step s1") }
        tag("step-swipe").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { titleIs("Step t1") } // the other run's step
        waitFor(StepBarTags.BAR)
        tag("step-swipe").performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { titleIs("Step s1") }
    }

    @Test
    fun aSwipeMovesBetweenStepsOfTheSameRunInPlace() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("s1"), activeStep("s2", startedAt = 200L)))
        runs.stepViews["i1" to "s1"] = stepView("i1", "s1")
        runs.stepViews["i1" to "s2"] = stepView("i1", "s2", startedAt = 200L)
        runs.specs["i1"] = JsonObject(emptyMap())
        show(400.dp)
        compose.waitUntil(5_000) { titleIs("Step s1") }
        tag("step-swipe").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { titleIs("Step s2") }
        // Past the last step a swipe left wraps round to the first (second phone pass).
        tag("step-swipe").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { titleIs("Step s1") }
    }

    @Test
    fun aShortDragStaysPutAndASwipeRightFromTheFirstWrapsToTheLast() {
        twoRuns()
        show(400.dp)
        compose.waitUntil(5_000) { titleIs("Step s1") }
        tag("step-swipe").performTouchInput {
            down(center); moveBy(androidx.compose.ui.geometry.Offset(-40.dp.toPx(), 0f)); up()
        }
        compose.waitForIdle()
        assertTrue("a short drag stays", titleIs("Step s1"))
        tag("step-swipe").performTouchInput { swipeRight() } // before the first: the last (the other run's step)
        compose.waitUntil(5_000) { titleIs("Step t1") }
    }

    // ── swipe across every live run: a run with no waiting user step is a place too ──

    /** `i1` waits on the form `s1`; `i2` has no user step: [other] (default a timed gate `g1`). */
    private fun formAndStateRun(other: com.trajectorypro.solo.engine.core.ActiveStep = activeStep("g1", state = StepState.WAITING_GATE, type = StepType.GATE)) {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("s1")), liveRun("i2", "running", other))
        runs.stepViews["i1" to "s1"] = stepView("i1", "s1")
        runs.specs["i1"] = JsonObject(emptyMap())
        runs.specs["i2"] = JsonObject(emptyMap())
    }

    @Test
    fun aSwipeFromAFormReachesARunThatIsWaiting() {
        formAndStateRun()
        show(400.dp)
        compose.waitUntil(5_000) { titleIs("Step s1") }
        tag("switcher-position").assertTextEquals("1 of 2")
        tag("step-swipe").performTouchInput { swipeLeft() }
        waitFor("waiting:g1")
        compose.waitUntil(5_000) { titleIs("RW-i2") }
    }

    @Test
    fun aWaitingScreenSwipesBackToTheOtherRunsForm() {
        formAndStateRun()
        show(400.dp, instance = "i2")
        waitFor("waiting:g1")
        waitFor("switcher")
        tag("state-swipe").performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { titleIs("Step s1") }
        // The switch replaced the run screen: system Back goes to Running, not to the waiting run.
        assertEquals(Routes.RUNNING, nav.previousBackStackEntry?.destination?.route)
    }

    @Test
    fun aWaitingScreenShowsTheSwitcherAndItsArrowOpensTheOtherRun() {
        formAndStateRun()
        show(400.dp, instance = "i2")
        waitFor("switcher")
        tag("switcher-position").assertTextEquals("2 of 2")
        tag("switcher-current-label").assertTextEquals("Waiting · RW-i2")
        click("switch-next") // past the last: the first
        compose.waitUntil(5_000) { titleIs("Step s1") }
    }

    @Test
    fun aWorkingScreenSwipesToo() {
        formAndStateRun(activeStep("a1", state = StepState.READY, type = StepType.SCRIPT))
        show(400.dp, instance = "i2")
        waitFor("run-working")
        waitFor("switcher")
        tag("switcher-current-label").assertTextEquals("Working · RW-i2")
        tag("state-swipe").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { titleIs("Step s1") }
    }

    @Test
    fun aLoneWaitingRunHasNoSwitcherAndDoesNotSwipe() {
        formAndStateRun()
        runs.liveRuns = runs.liveRuns.drop(1)
        show(400.dp, instance = "i2")
        waitFor("waiting:g1")
        assertEquals(0, count("switcher"))
        tag("state-swipe").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(1, count("waiting:g1"))
        assertTrue(titleIs("RW-i2"))
    }

    @Test
    fun theSwitcherLeavesTheWaitingScreenWhenTheOtherRunEnds() {
        formAndStateRun()
        show(400.dp, instance = "i2")
        waitFor("switcher")
        runs.liveRuns = runs.liveRuns.drop(1)
        runs.emitChange()
        compose.waitUntil(5_000) { count("switcher") == 0 }
        assertEquals(1, count("waiting:g1"))
    }

    @Test
    fun withAnotherRunToSwipeToThePullStillOpensTheWaitingRunsDiagram() {
        formAndStateRun()
        runs.diagrams["i2" to "g1"] = diagramOfG1()
        show(400.dp, instance = "i2")
        waitFor("switcher")
        tag("run-waiting").performTouchInput {
            down(Offset(centerX, 20f)); moveBy(Offset(0f, 150.dp.toPx()), delayMillis = 200); moveBy(Offset(0f, 100.dp.toPx()), delayMillis = 200); up()
        }
        waitFor("diagram-node:oid-sc")
        assertTrue(titleIs("RW-i2"))
    }

    @Test
    fun withAnotherRunToSwipeToThePullStillOpensTheWorkingRunsDiagramAndADiagonalPullDoesNotSwitch() {
        formAndStateRun(activeStep("a1", state = StepState.READY, type = StepType.SCRIPT))
        runs.diagrams["i2" to "a1"] = diagramOfG1()
        show(400.dp, instance = "i2")
        waitFor("switcher")
        // Mostly down, a little sideways: the pull, never the swipe.
        tag("run-working").performTouchInput {
            down(center); moveBy(Offset(-40.dp.toPx(), 150.dp.toPx()), delayMillis = 200); moveBy(Offset(-20.dp.toPx(), 100.dp.toPx()), delayMillis = 200); up()
        }
        waitFor("diagram-node:oid-a")
        assertTrue(titleIs("RW-i2"))
    }

    // ── review minors ──

    @Test
    fun whileAContinueNowReasonIsOpenASwipeStaysOnTheRunAndKeepsTheText() {
        formAndStateRun()
        show(400.dp, instance = "i2")
        waitFor("switcher")
        click("continue:g1")
        waitFor("reason")
        tag("reason").performTextInput("ready early")
        Espresso.closeSoftKeyboard()
        tag("state-swipe").performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertTrue(titleIs("RW-i2"))
        assertEquals("ready early", tag("reason").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text)
    }

    @Test
    fun whileAContinueNowReasonIsOpenAPullDoesNotOpenTheDiagram() {
        formAndStateRun()
        runs.diagrams["i2" to "g1"] = diagramOfG1()
        show(400.dp, instance = "i2")
        waitFor("switcher")
        click("continue:g1")
        waitFor("reason")
        Espresso.closeSoftKeyboard()
        tag("run-waiting").performTouchInput {
            down(Offset(centerX, 20f)); moveBy(Offset(0f, 150.dp.toPx()), delayMillis = 200); moveBy(Offset(0f, 100.dp.toPx()), delayMillis = 200); up()
        }
        compose.waitForIdle()
        assertEquals(0, count("diagram"))
        assertEquals(1, count("reason"))
    }

    @Test
    fun aLongDragThatFirstScrollsTheWaitingListBackDoesNotOpenTheDiagram() {
        val gates = (1..14).map { activeStep("g$it", startedAt = 100L + it, state = StepState.WAITING_GATE, type = StepType.GATE) }
        runs.liveRuns = listOf(liveRun("i1", "running", *gates.toTypedArray()))
        runs.diagrams["i1" to "g1"] = diagramOfG1()
        show(400.dp)
        waitFor("run-waiting")
        tag("run-waiting").performTouchInput { down(center); moveBy(Offset(0f, -200.dp.toPx()), delayMillis = 200); up() }
        compose.waitForIdle()
        tag("run-waiting").performTouchInput {
            down(Offset(centerX, 20f))
            repeat(4) { moveBy(Offset(0f, 130.dp.toPx()), delayMillis = 200) }
            up()
        }
        compose.waitForIdle()
        assertEquals(0, count("diagram"))
        assertEquals(1, count("waiting:g1")) // the list is back at its top; a second pull from there opens it
        tag("run-waiting").performTouchInput {
            down(Offset(centerX, 20f)); moveBy(Offset(0f, 150.dp.toPx()), delayMillis = 200); moveBy(Offset(0f, 100.dp.toPx()), delayMillis = 200); up()
        }
        waitFor("diagram-node:oid-sc")
    }

    @Test
    fun aPullLeftHalfDoneWhenTheScreenChangesTakesItsBannerAway() {
        runs.liveRuns = listOf(liveRun("i1", "running"))
        show(400.dp)
        waitFor("run-working")
        tag("state-swipe").performTouchInput { down(center); moveBy(Offset(0f, 60.dp.toPx()), delayMillis = 200) }
        waitFor("diagram-pull")
        gateRun()
        runs.emitChange()
        waitFor("run-waiting")
        compose.waitUntil(5_000) { count("diagram-pull") == 0 }
        assertEquals(0, count("diagram"))
    }

    @Test
    fun anActiveStepReadingItsPropertiesShowsWordsThatFitItsBox() {
        runs.liveRuns = listOf(liveRun("i1", "running"))
        runs.diagrams["i1" to null] = com.trajectorypro.solo.engine.core.WorkflowDiagram(
            "Master",
            listOf(com.trajectorypro.solo.engine.core.DiagramNode("oid-p", "Mix", "USER_INTERACTION", 100.0, 0.0, StepState.WAITING_PROPERTIES, false)),
            emptyList(),
        )
        show(400.dp)
        openRunDiagram()
        waitFor("diagram-node:oid-p")
        assertEquals(1, textCount("Reading properties"))
        assertEquals(0, textCount("Reading action properties"))
    }

    @Test
    fun aLoneStepDoesNotSwipe() {
        twoRuns()
        runs.liveRuns = runs.liveRuns.take(1)
        show(400.dp)
        compose.waitUntil(5_000) { titleIs("Step s1") }
        tag("step-swipe").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertTrue(titleIs("Step s1"))
    }

    // ── the workflow diagram (phone pass) ──

    private fun diagramOfS1() = com.trajectorypro.solo.engine.core.WorkflowDiagram(
        "Master",
        listOf(
            com.trajectorypro.solo.engine.core.DiagramNode("start", "Start", "START", 100.0, 0.0, "IDLE", false),
            com.trajectorypro.solo.engine.core.DiagramNode("oid-s1", "Step s1", "USER_INTERACTION", 100.0, 120.0, StepState.WAITING_USER, true),
            com.trajectorypro.solo.engine.core.DiagramNode("oid-n", "Next", "USER_INTERACTION", 100.0, 240.0, "IDLE", false),
            com.trajectorypro.solo.engine.core.DiagramNode("end", "End", "END", 100.0, 360.0, "IDLE", false),
        ),
        listOf(
            com.trajectorypro.solo.engine.core.DiagramEdge("start", "oid-s1"),
            com.trajectorypro.solo.engine.core.DiagramEdge("oid-s1", "oid-n"),
            com.trajectorypro.solo.engine.core.DiagramEdge("oid-n", "end"),
        ),
    )

    private fun nodeState(oid: String) =
        tag("diagram-node:$oid").fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.StateDescription)

    @Test
    fun theMenuOpensTheDiagramWithTheCurrentStepMarkedAndCloseReturns() {
        twoRuns()
        runs.diagrams["i1" to "s1"] = diagramOfS1()
        show(400.dp)
        openMenu()
        click("menu:diagram")
        waitFor("diagram-node:oid-s1")
        // Drawn, it stays open (an arrowhead's Path.close() once reached the diagram's own close).
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals(1, count("diagram"))
        tag("diagram-title").assertTextEquals("Master · RW-i1")
        assertEquals(RunCopy.YOU_ARE_HERE, nodeState("oid-s1"))
        assertEquals("Not started", nodeState("oid-n"))
        assertEquals(1, count("diagram-node:start"))
        click("diagram-close")
        compose.waitUntil(5_000) { count("diagram") == 0 }
        waitFor(StepBarTags.BAR)
    }

    @Test
    fun pullingTheFormDownOpensTheDiagramAndASwipeUpReturns() {
        twoRuns()
        runs.diagrams["i1" to "s1"] = diagramOfS1()
        show(400.dp)
        waitFor(StepBarTags.BAR)
        tag(com.trajectorypro.solo.formkit.ui.STEP_FORM_TAG).performTouchInput {
            down(Offset(centerX, 20f)); moveBy(Offset(0f, 150.dp.toPx()), delayMillis = 200); moveBy(Offset(0f, 100.dp.toPx()), delayMillis = 200); up()
        }
        waitFor("diagram-node:oid-s1")
        tag("diagram-canvas").performTouchInput { swipeUp() }
        compose.waitUntil(5_000) { count("diagram") == 0 }
    }

    @Test
    fun aShortPullDoesNotOpenTheDiagram() {
        twoRuns()
        runs.diagrams["i1" to "s1"] = diagramOfS1()
        show(400.dp)
        waitFor(StepBarTags.BAR)
        tag(com.trajectorypro.solo.formkit.ui.STEP_FORM_TAG).performTouchInput {
            down(Offset(centerX, 20f)); moveBy(Offset(0f, 40.dp.toPx()), delayMillis = 200); up()
        }
        compose.waitForIdle()
        assertEquals(0, count("diagram"))
    }

    @Test
    fun anUnreadableDiagramSaysSo() {
        twoRuns()
        show(400.dp)
        openMenu()
        click("menu:diagram")
        waitFor("diagram-failed")
        tag("diagram-handle").performTouchInput { swipeUp() }
        compose.waitUntil(5_000) { count("diagram") == 0 }
    }

    // ── the diagram from the waiting and working screens ──

    private fun gateRun() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("g1", state = StepState.WAITING_GATE, type = StepType.GATE)))
    }

    private fun diagramOfG1() = com.trajectorypro.solo.engine.core.WorkflowDiagram(
        "Master",
        listOf(
            com.trajectorypro.solo.engine.core.DiagramNode("oid-a", "Mix", "USER_INTERACTION", 100.0, 0.0, StepState.COMPLETED, false),
            // The engine marks the row it was asked for; the run diagram must not show it as "You are here".
            com.trajectorypro.solo.engine.core.DiagramNode("oid-sc", "Heat", "SCRIPT", 100.0, 120.0, StepState.WAITING_SCRIPT, true),
            com.trajectorypro.solo.engine.core.DiagramNode("oid-n", "Next", "USER_INTERACTION", 100.0, 240.0, "IDLE", false),
        ),
        listOf(com.trajectorypro.solo.engine.core.DiagramEdge("oid-a", "oid-sc"), com.trajectorypro.solo.engine.core.DiagramEdge("oid-sc", "oid-n")),
    )

    private fun openRunDiagram() { waitFor("run-menu"); click("run-menu"); waitFor("menu:diagram"); click("menu:diagram") }
    private fun textCount(t: String) = compose.onAllNodes(androidx.compose.ui.test.hasText(t), useUnmergedTree = true).fetchSemanticsNodes().size

    @Test
    fun aWaitingRunOpensItsDiagramFromTheMenuWithTheActiveStepNamedByItsState() {
        gateRun()
        runs.diagrams["i1" to "g1"] = diagramOfG1()
        show(400.dp)
        waitFor("run-waiting")
        openRunDiagram()
        waitFor("diagram-node:oid-sc")
        assertEquals("Running script", nodeState("oid-sc"))
        assertEquals(0, textCount(RunCopy.YOU_ARE_HERE))
        assertEquals(1, textCount("Running script"))
        assertEquals(1, descCount(RunCopy.DIAGRAM_CLOSE_RUN))
        assertEquals(1, textCount(RunCopy.DIAGRAM_HINT_RUN))
        click("diagram-close")
        compose.waitUntil(5_000) { count("diagram") == 0 }
        waitFor("run-waiting")
    }

    @Test
    fun aWorkingRunWithNoActiveStepShowsTheTopLevelDiagram() {
        runs.liveRuns = listOf(liveRun("i1", "running"))
        runs.diagrams["i1" to null] = diagramOfG1()
        show(400.dp)
        waitFor("run-working")
        openRunDiagram()
        waitFor("diagram-node:oid-a")
    }

    @Test
    fun aRunQueuedForAResourceOffersTheDiagram() {
        runs.liveRuns = listOf(liveRun("i1", "running"))
        runs.resourceWaits["i1"] = listOf("Press")
        runs.diagrams["i1" to null] = diagramOfG1()
        show(400.dp)
        waitFor("run-resource-wait")
        openRunDiagram()
        waitFor("diagram-node:oid-a")
    }

    @Test
    fun backClosesTheRunDiagramAndStaysOnTheRun() {
        gateRun()
        runs.diagrams["i1" to "g1"] = diagramOfG1()
        show(400.dp)
        openRunDiagram()
        waitFor("diagram-node:oid-sc")
        Espresso.pressBack()
        compose.waitUntil(5_000) { count("diagram") == 0 }
        assertEquals(1, count("run-waiting"))
    }

    @Test
    fun theRunDiagramClosesWhenTheRunFinishesAndAFinishedRunOffersNone() {
        gateRun()
        runs.diagrams["i1" to "g1"] = diagramOfG1()
        show(400.dp)
        openRunDiagram()
        waitFor("diagram-node:oid-sc")
        runs.liveRuns = emptyList()
        runs.statuses["i1"] = "completed"
        runs.emitChange()
        compose.waitUntil(5_000) { count("diagram") == 0 }
        waitFor("run-finished")
        assertEquals(0, count("run-menu"))
    }

    @Test
    fun aGateWaitingInsideASubWorkflowDrawsThatSubWorkflow() {
        // The parent's WORKFLOW PROXY row started first and stays active while its child runs.
        val proxy = activeStep("p1", startedAt = 50L, state = StepState.WAITING_ACTION, type = StepType.WORKFLOW_PROXY)
        val gate = activeStep("g1", startedAt = 100L, state = StepState.WAITING_GATE, type = StepType.GATE)
        runs.liveRuns = listOf(liveRun("i1", "running", proxy, gate))
        runs.diagrams["i1" to "g1"] = diagramOfG1()
        show(400.dp)
        waitFor("run-waiting")
        openRunDiagram()
        waitFor("diagram-node:oid-sc")
    }

    @Test
    fun anActiveGateCarriesItsStateWordUnderIt() {
        gateRun()
        runs.diagrams["i1" to "g1"] = com.trajectorypro.solo.engine.core.WorkflowDiagram(
            "Master",
            listOf(
                com.trajectorypro.solo.engine.core.DiagramNode("oid-a", "Mix", "USER_INTERACTION", 100.0, 0.0, StepState.COMPLETED, false),
                com.trajectorypro.solo.engine.core.DiagramNode("oid-g", "Cure", "GATE", 130.0, 120.0, StepState.WAITING_GATE, false),
                com.trajectorypro.solo.engine.core.DiagramNode("oid-p", "Split", "PARALLEL", 130.0, 260.0, "IDLE", false),
            ),
            listOf(com.trajectorypro.solo.engine.core.DiagramEdge("oid-a", "oid-g"), com.trajectorypro.solo.engine.core.DiagramEdge("oid-g", "oid-p")),
        )
        show(400.dp)
        openRunDiagram()
        waitFor("diagram-node:oid-g")
        assertEquals("Waiting on gate", nodeState("oid-g"))
        assertEquals(1, count("diagram-state:oid-g"))
        assertEquals(0, count("diagram-state:oid-p"))
    }

    @Test
    fun pullingTheWaitingListDownOpensTheDiagram() {
        gateRun()
        runs.diagrams["i1" to "g1"] = diagramOfG1()
        show(400.dp)
        waitFor("run-waiting")
        tag("run-waiting").performTouchInput {
            down(Offset(centerX, 20f)); moveBy(Offset(0f, 150.dp.toPx()), delayMillis = 200); moveBy(Offset(0f, 100.dp.toPx()), delayMillis = 200); up()
        }
        waitFor("diagram-node:oid-sc")
    }

    @Test
    fun pullingTheWorkingScreenDownOpensTheDiagramAndAShortPullDoesNot() {
        runs.liveRuns = listOf(liveRun("i1", "running"))
        runs.diagrams["i1" to null] = diagramOfG1()
        show(400.dp)
        waitFor("run-working")
        tag("run-working").performTouchInput { down(center); moveBy(Offset(0f, 40.dp.toPx()), delayMillis = 200); up() }
        compose.waitForIdle()
        assertEquals(0, count("diagram"))
        tag("run-working").performTouchInput {
            down(center); moveBy(Offset(0f, 150.dp.toPx()), delayMillis = 200); moveBy(Offset(0f, 100.dp.toPx()), delayMillis = 200); up()
        }
        waitFor("diagram-node:oid-a")
    }

    @Test
    fun workingAndGone() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("a1", state = StepState.EXECUTING, type = StepType.SCRIPT)))
        show(400.dp)
        waitFor("run-working")
        tag("run-working").assertTextEquals(RunCopy.WORKING)
        runs.liveRuns = emptyList()
        runs.emitChange()
        waitFor("run-gone")
        tag("run-gone").assertTextEquals("This run is no longer available.")
    }

    @Test
    fun finishedShowsTheStatusWordAndViewInHistory() {
        runs.statuses["i1"] = "completed"
        runs.history = listOf(HistorySummary("h1", "i1", "RW-i1", "m", "Master", "1.0.0", "Effective", "completed", 1L, 2L, null))
        show(400.dp)
        waitFor("run-finished")
        tag("run-finished").assertTextEquals("This run has finished: Completed")
        merged("view-history").assertTextEquals(RunCopy.VIEW_IN_HISTORY)
        click("view-history")
        compose.waitUntil(5_000) { nav.currentBackStackEntry?.arguments?.getString(Routes.ARG_HISTORY_ID) == "h1" }
    }

    @Test
    fun whereYouAreSheetListsTheItemsWithYouAreHereOnTheCurrentOne() {
        twoRuns()
        runs.whereYouAre["i1" to "s1"] = listOf(
            WhereItem("oid-a", "Weigh", StepState.COMPLETED, false),
            WhereItem("oid-s1", "Step s1", StepState.WAITING_USER, true),
            WhereItem("oid-c", "Pack", "IDLE", false),
        )
        show(400.dp)
        openMenu()
        click("menu:where")
        waitFor("where-sheet")
        tag("where-title").assertTextEquals("Where you are in RW-i1")
        tag("where-name:oid-a").assertTextEquals("Weigh")
        tag("where-state:oid-a").assertTextEquals("Completed")
        tag("where-state:oid-s1").assertTextEquals("You are here")
        tag("where-state:oid-c").assertTextEquals("Not started")
        assertEquals(0, count("where-panel"))
        closeSheet()
    }

    @Test
    fun atTabletPortraitWidthWhereYouAreIsStillASheet() {
        twoRuns()
        show(800.dp)
        openMenu()
        click("menu:where")
        waitFor("where-sheet")
        assertEquals(0, count("where-panel"))
        closeSheet()
    }

    @Test
    fun atTabletLandscapeWidthWhereYouAreIsASidePanel() {
        twoRuns()
        runs.whereYouAre["i1" to "s1"] = listOf(WhereItem("oid-s1", "Step s1", StepState.WAITING_USER, true))
        show(900.dp)
        waitFor("where-panel")
        waitFor("where-state:oid-s1")
        tag("where-state:oid-s1").assertTextEquals("You are here")
        assertEquals(0, count("where-sheet"))
    }

    @Test
    fun whereYouAreFailureSaysUnavailable() {
        twoRuns()
        runs.whereFailure = IllegalStateException("boom")
        show(400.dp)
        openMenu()
        click("menu:where")
        waitFor("where-failed")
        tag("where-failed").assertTextEquals("Steps are unavailable right now.")
        closeSheet()
    }

    @Test
    fun systemBackPerformsTheStepsBackWhenAvailable() {
        twoRuns()
        show(400.dp)
        waitFor(StepBarTags.BAR)
        compose.waitUntil(5_000) { runCatching { tag(StepBarTags.job(ButtonJob.CONTINUE)).assertIsEnabled(); true }.getOrDefault(false) }
        Espresso.pressBack()
        compose.waitUntil(5_000) { runs.backs.isNotEmpty() }
        assertEquals("s1", runs.backs.single().stepRowId)
        assertEquals(Routes.RUN, nav.currentBackStackEntry?.destination?.route)
    }

    @Test
    fun systemBackWithoutTheStepsBackReturnsToRunningAndNeverStops() {
        val s1 = stepView("i1", "s1", backAvailable = false)
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("s1")))
        runs.stepViews["i1" to "s1"] = s1
        show(400.dp)
        waitFor(StepBarTags.BAR)
        assertEquals(0, count("topbar:back"))
        Espresso.pressBack()
        compose.waitUntil(5_000) { nav.currentBackStackEntry?.destination?.route == Routes.RUNNING }
        assertTrue(runs.backs.isEmpty() && runs.stopsFromStep.isEmpty() && runs.controls.isEmpty())
    }

    @Test
    fun theScriptsBannerShowsOnTheRunScreen() {
        twoRuns()
        runs.scriptsUnavailable = "no engine"
        show(400.dp)
        waitFor("scripts-banner")
        tag("scripts-banner").assertTextEquals(
            "Scripts can't run on this device: no engine. Workflows with script steps will stop at those steps.",
        )
    }
}
