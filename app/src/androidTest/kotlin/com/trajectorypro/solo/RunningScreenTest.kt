package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.core.ActiveStep
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.run.ControlVerb
import com.trajectorypro.solo.running.RunControl
import com.trajectorypro.solo.running.RunningScreen
import com.trajectorypro.solo.running.RunningViewModel
import com.trajectorypro.solo.running.availableControls
import com.trajectorypro.solo.running.controlToast
import com.trajectorypro.solo.running.elapsedText
import com.trajectorypro.solo.running.reasonToSend
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NOW = 1_000_000_000_000L
private const val MIN = 60_000L

private fun step(id: String, name: String, state: String = StepState.EXECUTING, type: StepType = StepType.ACTION_PROXY) =
    ActiveStep(id, "oid-$id", name, type, state, "", 1L, null)

private fun run(
    id: String,
    status: String = "running",
    startedAt: Long? = NOW - 5 * MIN,
    stopCleanup: Boolean = false,
    abortCleanup: Boolean = false,
    vararg steps: ActiveStep,
) = LiveRun(id, "RW-$id", "m-$id", "Master $id", "1.0.0", "Effective", status, null, startedAt, null, stopCleanup, abortCleanup, steps.toList())

@RunWith(AndroidJUnit4::class)
class RunningScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val runs = FakeRunGateway()
    private var opened: String? = null

    private fun show() {
        compose.setContent {
            val vm: RunningViewModel = androidx.lifecycle.viewmodel.compose.viewModel(factory = RunningViewModel.Factory(runs) { NOW })
            RunningScreen(vm, onOpen = { opened = it })
        }
    }

    private fun tag(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun waitFor(t: String) = compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    private fun gone(t: String) = compose.onAllNodes(androidx.compose.ui.test.hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()

    @Test fun groupsWaitingForYouAboveRunningAndRowsShowTheirContent() {
        runs.liveRuns = listOf(
            run("a", "running", NOW - 5 * MIN, false, false, step("s1", "Mix"), step("s2", "Weigh")),
            run("b", "paused", null, false, false, step("s3", "Sign off", StepState.WAITING_USER, StepType.USER_INTERACTION)),
        )
        show()
        waitFor("run:b")
        tag("group:waiting").assertTextEquals("Waiting for you")
        tag("group:running").assertTextEquals("Running")
        val top = { id: String -> tag("run:$id").fetchSemanticsNode().boundsInRoot.top }
        assertTrue("waiting group first", top("b") < top("a"))
        tag("title:a").assertTextEquals("Master a v1.0.0")
        tag("status:a").assertTextEquals("Started")
        tag("status:b").assertTextEquals("Paused")
        tag("steps:a").assertTextEquals("Mix, Weigh")
        tag("meta:a").assertTextEquals("RW-a · 5 min")
        tag("meta:b").assertTextEquals("RW-b · Not started")
        tag("run:a").performClick()
        assertEquals("a", opened)
    }

    @Test fun emptyState() {
        show()
        waitFor("running-empty")
        tag("running-empty").assertTextEquals("Nothing is running. Start a workflow from Available.")
        assertTrue(gone("group:waiting") && gone("group:running"))
    }

    @Test fun anEmptyGroupHasNoHeader() {
        runs.liveRuns = listOf(run("a"))
        show()
        waitFor("run:a")
        assertTrue(gone("group:waiting"))
    }

    @Test fun elapsedAtTheBoundaries() {
        runs.liveRuns = listOf(
            run("s", startedAt = NOW - 30_000),
            run("m", startedAt = NOW - 5 * MIN),
            run("h", startedAt = NOW - (2 * 60 + 3) * MIN),
            run("d", startedAt = NOW - (28 * 60) * MIN),
        )
        show()
        waitFor("meta:d")
        tag("meta:s").assertTextEquals("RW-s · just started")
        tag("meta:m").assertTextEquals("RW-m · 5 min")
        tag("meta:h").assertTextEquals("RW-h · 2 h 3 min")
        tag("meta:d").assertTextEquals("RW-d · 1 d 4 h")
        assertEquals("1 d 4 h", elapsedText(NOW - (28 * 60) * MIN, NOW))
    }

    private fun menuItems(id: String): List<String> {
        tag("menu:$id").performClick()
        return RunControl.values().map { it.label }.filter { !gone("item:$it") }
    }

    @Test fun theMenuOfAPausedRunOffersResumeStopAndAbort() {
        runs.liveRuns = listOf(run("p", "paused"))
        show()
        waitFor("run:p")
        assertEquals(listOf("Resume", "Stop…", "Abort…"), menuItems("p"))
    }

    @Test fun theMenuOfAStoppingRunWithCleanupOffersAbortAndStopNow() {
        runs.liveRuns = listOf(run("x", "stopping", stopCleanup = true))
        show()
        waitFor("run:x")
        assertEquals(listOf("Abort…", "Stop now"), menuItems("x"))
    }

    @Test fun availabilityTable() {
        assertEquals(listOf(RunControl.PAUSE, RunControl.STOP, RunControl.ABORT), availableControls("running", false, false))
        assertEquals(listOf(RunControl.STOP, RunControl.ABORT), availableControls("pausing", false, false))
        assertEquals(listOf(RunControl.ABORT), availableControls("queued", false, false))
        assertEquals(listOf(RunControl.ABORT), availableControls("resuming", true, true))
        assertEquals(listOf(RunControl.ABORT), availableControls("stopping", false, false))
        assertEquals(listOf(RunControl.ABORT, RunControl.STOP_NOW), availableControls("stopping_cleanup", false, false))
        assertEquals(listOf(RunControl.ABORT_NOW), availableControls("aborting_cleanup", false, false))
        assertEquals(listOf(RunControl.ABORT_NOW), availableControls("aborting", false, true))
        assertEquals(emptyList<RunControl>(), availableControls("aborting", false, false))
        assertEquals(emptyList<RunControl>(), availableControls("completed", true, true))
    }

    @Test fun stopWithAReasonCallsControlWithIt() {
        runs.liveRuns = listOf(run("a"))
        show()
        waitFor("run:a")
        tag("menu:a").performClick()
        tag("item:Stop…").performClick()
        tag("confirm-title").assertTextEquals("Stop this runtime?")
        tag("reason").performTextInput("wrong batch")
        tag("confirm").performClick()
        compose.waitUntil(5_000) { runs.controls.isNotEmpty() }
        assertEquals(FakeRunGateway.Control("a", ControlVerb.STOP, "wrong batch"), runs.controls.single())
    }

    @Test fun aBlankReasonIsSentAsNullAndCancelDoesNothing() {
        runs.liveRuns = listOf(run("a"))
        show()
        waitFor("run:a")
        tag("menu:a").performClick()
        tag("item:Abort…").performClick()
        tag("confirm-title").assertTextEquals("Abort this runtime?")
        tag("cancel").performClick()
        assertEquals(0, runs.controls.size)
        tag("menu:a").performClick()
        tag("item:Abort…").performClick()
        tag("reason").performTextInput("   ")
        tag("confirm").performClick()
        compose.waitUntil(5_000) { runs.controls.isNotEmpty() }
        assertNull(runs.controls.single().reason)
    }

    @Test fun theReasonIsCappedAt500Characters() {
        assertEquals(500, reasonToSend("x".repeat(900))!!.length)
        assertNull(reasonToSend(""))
        runs.liveRuns = listOf(run("a"))
        show()
        waitFor("run:a")
        tag("menu:a").performClick()
        tag("item:Stop…").performClick()
        tag("reason").performTextInput("y".repeat(700))
        tag("confirm").performClick()
        compose.waitUntil(5_000) { runs.controls.isNotEmpty() }
        assertEquals(500, runs.controls.single().reason!!.length)
    }

    @Test fun pauseActsAtOnceWithNoDialogAndNoReason() {
        runs.liveRuns = listOf(run("a"))
        show()
        waitFor("run:a")
        tag("menu:a").performClick()
        tag("item:Pause").performClick()
        compose.waitUntil(5_000) { runs.controls.isNotEmpty() }
        assertEquals(FakeRunGateway.Control("a", ControlVerb.PAUSE, null), runs.controls.single())
        assertTrue(gone("confirm-title"))
    }

    @Test fun nowVerbsConfirmWithTheirCopyAndTakeNoReason() {
        runs.liveRuns = listOf(run("x", "stopping_cleanup"))
        show()
        waitFor("run:x")
        tag("menu:x").performClick()
        tag("item:Stop now").performClick()
        tag("confirm-title").assertTextEquals("Stop now?")
        assertTrue(gone("reason"))
        tag("confirm").performClick()
        compose.waitUntil(5_000) { runs.controls.isNotEmpty() }
        assertEquals(FakeRunGateway.Control("x", ControlVerb.STOP_NOW, null), runs.controls.single())
    }

    @Test fun theListRefreshesOnChanges() {
        runs.liveRuns = listOf(run("a"))
        show()
        waitFor("run:a")
        runs.liveRuns = listOf(run("a", "paused"), run("b"))
        runs.emitChange()
        waitFor("run:b")
        tag("status:a").assertTextEquals("Paused")
    }

    @Test fun aFailedFirstLoadShowsTheError() {
        runs.failure = IllegalStateException("db")
        show()
        waitFor("running-error")
        tag("running-error").assertIsDisplayed()
    }

    @Test fun toastText() {
        val ok = SubmitOutcome.Accepted
        assertEquals("RW-1 pausing", controlToast("RW-1", RunControl.PAUSE, ok))
        assertEquals("RW-1 resuming", controlToast("RW-1", RunControl.RESUME, ok))
        assertEquals("RW-1 stopping", controlToast("RW-1", RunControl.STOP, ok))
        assertEquals("RW-1 aborting", controlToast("RW-1", RunControl.ABORT, ok))
        assertEquals("RW-1 stopping", controlToast("RW-1", RunControl.STOP_NOW, ok))
        assertEquals("RW-1 aborting", controlToast("RW-1", RunControl.ABORT_NOW, ok))
        assertEquals("cannot pause from paused", controlToast("RW-1", RunControl.PAUSE, SubmitOutcome.Rejected("RUNTIME_INVALID_STATE", "cannot pause from paused")))
        assertEquals("Stop failed", controlToast("RW-1", RunControl.STOP, SubmitOutcome.Rejected("ENGINE_ERROR", "boom")))
        assertEquals("Abort failed", controlToast("RW-1", RunControl.ABORT, SubmitOutcome.Rejected("RUNTIME_NOT_FOUND", "x")))
    }
}
