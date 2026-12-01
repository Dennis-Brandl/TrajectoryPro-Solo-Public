package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.schedule.ui.RuntimeDetailScreen
import com.trajectorypro.solo.schedule.ui.RuntimeDetailViewModel
import com.trajectorypro.solo.schedule.ui.runLinkOf
import com.trajectorypro.solo.scheduling.controls.HeldChainView
import com.trajectorypro.solo.scheduling.controls.MissedChoice
import com.trajectorypro.solo.scheduling.controls.ResumeChoice
import com.trajectorypro.solo.scheduling.controls.ResumePreview
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.views.NeedsAttention
import com.trajectorypro.solo.scheduling.views.OccurrenceRunView
import com.trajectorypro.solo.scheduling.views.OccurrenceView
import com.trajectorypro.solo.scheduling.views.RuntimeItemView
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleDetail
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private val UTC: ZoneId = ZoneId.of("UTC")
private fun at(iso: String): Long = Instant.parse(iso).toEpochMilli()
private val NOW = at("2026-11-13T11:14:00Z") // a Friday

private fun item(id: String, name: String, depth: Int = 0, parent: String? = null, triggerOn: List<String>? = null, disabled: Boolean = false, newer: Boolean = false) =
    RuntimeItemView(id, parent, depth, name, "1.2.0", "Effective", triggerOn, disabled, newer)

private fun itemRun(id: String, name: String, status: String, label: String? = null, instanceId: String? = null, finalState: String? = null, detail: String? = null, attention: Boolean = false) =
    OccurrenceRunView(id, name, 0, status, finalState, label, instanceId, detail, attention)

private fun held(id: String, name: String) =
    HeldChainView(id, "it-$id", name, 3, at("2026-11-09T07:00:00Z"), "RW-4", "completed", at("2026-11-09T09:00:00Z"), false)

@RunWith(AndroidJUnit4::class)
class RuntimeDetailScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val schedules = FakeScheduleGateway(UTC)
    private val runs = FakeRunGateway()
    private var openedRun: String? = null
    private var openedHistory: String? = null
    private var backs = 0

    private fun detail(
        status: String = "active",
        attention: NeedsAttention = NeedsAttention(0, 0, false),
        items: List<RuntimeItemView> = listOf(item("i1", "Mix")),
        occurrences: List<OccurrenceView> = emptyList(),
        events: List<ScheduleEventRow> = emptyList(),
        removable: Boolean = false,
    ) = RuntimeScheduleDetail(
        runtimeView("r1", "RS-12", "Day Production", status, at("2026-11-13T14:00:00Z"), attention, removable = removable),
        dailyAt("07:00", "14:00"), items, occurrences, events,
    )

    private fun show(askResume: Boolean = false) {
        compose.setContent {
            val vm: RuntimeDetailViewModel = viewModel(
                factory = RuntimeDetailViewModel.Factory(schedules, "r1", askResume, runLink = { runLinkOf(runs, it) }, clock = { NOW }),
            )
            RuntimeDetailScreen(vm, onBack = { backs++ }, onOpenRun = { openedRun = it }, onOpenHistory = { openedHistory = it })
        }
    }

    private fun tag(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true)
    /** A button's text sits on its child: read it from the merged tree. */
    private fun button(t: String) = compose.onNodeWithTag(t)
    private fun exists(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(t: String) = compose.waitUntil(5_000) { exists(t) }
    private fun waitGone(t: String) = compose.waitUntil(5_000) { !exists(t) }
    /** Scrolls the detail's list to [t] and returns it. */
    private fun shown(t: String): SemanticsNodeInteraction {
        compose.onNodeWithTag("runtime-detail").performScrollToNode(hasTestTag(t))
        return tag(t)
    }

    @Test fun theTreeIsIndentedAndDisableTogglesAnItem() {
        schedules.details["r1"] = detail(
            items = listOf(
                item("i1", "Mix", newer = true),
                item("i2", "Pack", depth = 1, parent = "i1", triggerOn = listOf("completed", "stopped")),
                item("i3", "Clean", depth = 1, parent = "i1", disabled = true),
            ),
        )
        show()
        waitFor("runtime-title")
        tag("runtime-title").assertTextEquals("RS-12 \"Day Production\"")
        tag("runtime-status").assertTextEquals("Active")
        tag("runtime-recurrence").assertTextEquals("Every day at 07:00, 14:00 · UTC")
        tag("runtime-next").assertTextEquals("Next start: Fri Nov 13, 14:00")
        shown("runtime-tree")
        val parent = tag("item-name:i1").fetchSemanticsNode().boundsInRoot.left
        val child = tag("item-name:i2").fetchSemanticsNode().boundsInRoot.left
        assertTrue("a chained item is indented under its parent ($parent < $child)", child > parent)
        tag("item-version:i1").assertTextEquals("v1.2.0")
        tag("item-state:i1").assertTextEquals("Effective")
        tag("item-newer:i1").assertTextEquals("newer version available")
        assertTrue(!exists("item-newer:i2"))
        tag("item-trigger:i2").assertTextEquals("after completed or stopped")
        tag("item-disabled:i3").assertTextEquals("Disabled")
        compose.onNode(hasContentDescription("Disable Pack"), useUnmergedTree = true).assertExists()
        compose.onNode(hasContentDescription("Re-enable Clean"), useUnmergedTree = true).assertExists()

        tag("item-disable:i2").performClick()
        compose.waitUntil(5_000) { schedules.disables.isNotEmpty() }
        tag("item-disable:i3").performClick()
        compose.waitUntil(5_000) { schedules.disables.size == 2 }
        assertEquals(
            listOf(FakeScheduleGateway.Disable("r1", "i2", true), FakeScheduleGateway.Disable("r1", "i3", false)),
            schedules.disables.toList(),
        )
    }

    @Test fun anEndedScheduleHasNoTogglesAndCanBeRemoved() {
        schedules.details["r1"] = detail(status = "cancelled", removable = true)
        show()
        waitFor("runtime-title")
        assertTrue("no Disable once ended", !exists("item-disable:i1"))
        assertTrue(!exists("control-pause") && !exists("control-cancel") && !exists("control-resume"))
        tag("runtime-next").assertTextEquals("Next start: —")
        tag("control-remove").performClick()
        tag("remove-confirm").performClick()
        compose.waitUntil(5_000) { schedules.removes.isNotEmpty() && backs == 1 }
        assertEquals(listOf("r1"), schedules.removes.toList())
    }

    @Test fun resumeWithOneMissedStartPreselectsStartIt() {
        schedules.details["r1"] = detail(status = "paused")
        schedules.resumePreviews["r1"] = ResumePreview(
            1, false, at("2026-11-13T07:00:00Z"), at("2026-11-13T07:00:00Z"), true, emptyList(),
            pausedAt = at("2026-11-09T09:14:00Z"), pausedBy = "jsmith",
        )
        show()
        waitFor("control-resume")
        tag("control-resume").performClick()
        waitFor("resume-dialog")
        tag("resume-title").assertTextEquals("Resume RS-12 \"Day Production\"")
        tag("resume-subtitle").assertTextEquals("Paused Monday 09:14 by jsmith, 4 days 2 hours ago")
        tag("resume-count").assertTextEquals("Missed scheduled starts: 1 (Fri 07:00 … Fri 07:00)")
        tag("resume-missed-text:all").assertTextEquals("Start it")
        tag("resume-missed-text:skip").assertTextEquals("Skip it")
        tag("resume-missed:all").assertIsSelected()
        tag("resume-missed:skip").assertIsNotSelected()
        assertTrue(!exists("resume-missed:latest"))
        button("resume-confirm").assertIsEnabled().assertTextEquals("Resume").performClick()
        waitGone("resume-dialog")
        assertEquals(FakeScheduleGateway.Resume("r1", ResumeChoice(MissedChoice.ALL, expectedMissedCount = 1)), schedules.resumes.single())
    }

    @Test fun resumeWithSeveralMissedHasNoDefaultAndConfirmIsOffUntilChosen() {
        schedules.details["r1"] = detail(status = "paused")
        schedules.resumePreviews["r1"] = ResumePreview(97, false, at("2026-11-09T10:00:00Z"), at("2026-11-13T10:00:00Z"), true, emptyList())
        show()
        waitFor("control-resume")
        tag("control-resume").performClick()
        waitFor("resume-dialog")
        tag("resume-count").assertTextEquals("Missed scheduled starts: 97 (Mon 10:00 … Fri 10:00)")
        tag("resume-missed-text:all").assertTextEquals("Start all 97")
        tag("resume-missed-text:latest").assertTextEquals("Start only the latest (Fri 10:00)")
        tag("resume-missed-text:skip").assertTextEquals("Skip them all")
        listOf("all", "latest", "skip").forEach { tag("resume-missed:$it").assertIsNotSelected() }
        tag("resume-confirm").assertIsNotEnabled()
        tag("resume-missed:latest").performClick()
        tag("resume-missed:latest").assertIsSelected()
        tag("resume-confirm").assertIsEnabled().performClick()
        waitGone("resume-dialog")
        assertEquals(ResumeChoice(MissedChoice.LATEST, expectedMissedCount = 97), schedules.resumes.single().choice)
    }

    @Test fun startAllIsOffAbove500AndSaysWhy() {
        schedules.details["r1"] = detail(status = "paused")
        schedules.resumePreviews["r1"] = ResumePreview(500, true, at("2026-11-09T10:00:00Z"), at("2026-11-13T10:00:00Z"), false, emptyList())
        show()
        waitFor("control-resume")
        tag("control-resume").performClick()
        waitFor("resume-dialog")
        tag("resume-count").assertTextEquals("Missed scheduled starts: over 500 (Mon 10:00 … Fri 10:00)")
        tag("resume-missed-text:all").assertTextEquals("Start all")
        tag("resume-missed:all").assertIsNotEnabled()
        tag("resume-start-all-off").assertTextEquals("Start all is unavailable because more than 500 starts were missed.")
        tag("resume-missed:skip").assertIsEnabled().performClick()
        tag("resume-confirm").performClick()
        compose.waitUntil(5_000) { schedules.resumes.isNotEmpty() }
        assertEquals(ResumeChoice(MissedChoice.SKIP, expectedMissedCount = 500), schedules.resumes.single().choice)
    }

    @Test fun untickingAHeldChainSendsItAsSkipped() {
        schedules.details["r1"] = detail(status = "paused")
        schedules.resumePreviews["r1"] = ResumePreview(0, false, null, null, true, listOf(held("h1", "Move Material"), held("h2", "Lab Test")))
        show()
        waitFor("control-resume")
        tag("control-resume").performClick()
        waitFor("resume-dialog")
        assertTrue("nothing missed: no missed-starts choice", !exists("resume-count"))
        tag("resume-held-count").assertTextEquals("Chains waiting from runs that ended while paused: 2")
        tag("resume-held-text:h1").assertTextEquals("Move Material (from RW-4, completed Mon Nov 9, 09:00)")
        tag("resume-held:h1").assertIsOn()
        tag("resume-held:h2").assertIsOn().performClick()
        tag("resume-held:h2").assertIsOff()
        tag("resume-confirm").assertIsEnabled().performClick()
        waitGone("resume-dialog")
        assertEquals(ResumeChoice(null, startHeld = setOf("h1"), skipHeld = setOf("h2"), expectedMissedCount = 0), schedules.resumes.single().choice)
    }

    @Test fun decidingMissedStartsOnAnActiveScheduleHasNoPauseHeading() {
        schedules.details["r1"] = detail(status = "active", attention = NeedsAttention(0, 0, true))
        schedules.resumePreviews["r1"] = ResumePreview(
            3, false, at("2026-11-12T07:00:00Z"), at("2026-11-13T07:00:00Z"), true, emptyList(), pausedAt = null, pausedBy = null,
        )
        show()
        waitFor("control-decide")
        button("control-decide").assertTextEquals("Decide missed starts")
        tag("needs-attention-text").assertTextEquals("missed starts need a decision")
        tag("control-decide").performClick()
        waitFor("resume-dialog")
        tag("resume-title").assertTextEquals("Missed starts for RS-12 \"Day Production\"")
        tag("resume-subtitle").assertTextEquals("Choose what happens to the starts that were missed.")
        button("resume-confirm").assertTextEquals("Apply").assertIsNotEnabled()
        tag("resume-missed:all").performClick()
        tag("resume-confirm").performClick()
        compose.waitUntil(5_000) { schedules.resumes.isNotEmpty() }
        assertEquals(ResumeChoice(MissedChoice.ALL, expectedMissedCount = 3), schedules.resumes.single().choice)
    }

    @Test fun aChangedCountRefreshesTheDialogAndClearsTheChoice() {
        schedules.details["r1"] = detail(status = "paused")
        schedules.resumePreviews["r1"] = ResumePreview(97, false, at("2026-11-09T10:00:00Z"), at("2026-11-13T10:00:00Z"), true, emptyList())
        schedules.failNextWrite["resume"] = ScheduleError("RESUME_CHOICE_REQUIRED", "The number of missed starts changed: 98 now.")
        show()
        waitFor("control-resume")
        tag("control-resume").performClick()
        waitFor("resume-dialog")
        tag("resume-missed:all").performClick()
        schedules.resumePreviews["r1"] = ResumePreview(98, false, at("2026-11-09T10:00:00Z"), at("2026-11-13T11:00:00Z"), true, emptyList())
        tag("resume-confirm").performClick()
        waitFor("resume-notice")
        tag("resume-notice").assertTextEquals("The number of missed starts changed: 98 now.")
        tag("resume-missed-text:all").assertTextEquals("Start all 98")
        tag("resume-missed:all").assertIsNotSelected()
        tag("resume-confirm").assertIsNotEnabled()
        assertTrue(schedules.resumes.isEmpty())
    }

    @Test fun aResumeSentFromTheListOpensTheDialogHere() {
        schedules.details["r1"] = detail(status = "paused")
        schedules.resumePreviews["r1"] = ResumePreview(2, false, at("2026-11-12T07:00:00Z"), at("2026-11-13T07:00:00Z"), true, emptyList())
        show(askResume = true)
        waitFor("resume-dialog")
        tag("resume-title").assertTextEquals("Resume RS-12 \"Day Production\"")
        tag("resume-cancel").performClick()
        waitGone("resume-dialog")
        assertTrue(schedules.resumes.isEmpty())
    }

    @Test fun pauseGoesStraightThrough() {
        schedules.details["r1"] = detail(status = "active")
        show()
        waitFor("control-pause")
        assertTrue("no missed window: nothing to decide", !exists("control-decide"))
        tag("control-pause").performClick()
        compose.waitUntil(5_000) { schedules.pauses.isNotEmpty() }
        assertEquals(listOf("r1"), schedules.pauses.toList())
    }

    @Test fun cancelNeedsAReason() {
        schedules.details["r1"] = detail(status = "active")
        show()
        waitFor("control-cancel")
        tag("control-cancel").performClick()
        waitFor("cancel-dialog")
        tag("cancel-confirm").assertIsNotEnabled()
        tag("cancel-reason").performTextInput("   ")
        tag("cancel-confirm").assertIsNotEnabled()
        tag("cancel-reason").performTextInput("Line down")
        tag("cancel-confirm").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { schedules.cancels.isNotEmpty() }
        assertEquals(FakeScheduleGateway.Cancel("r1", "Line down"), schedules.cancels.single())
    }

    @Test fun dismissClearsNeedsAttention() {
        val failed = itemRun("ir2", "Pack", "failed_to_start", detail = "Lot has no value from RW-7", attention = true)
        val lost = itemRun("ir3", "Clean", "lost", label = "RW-8", attention = true)
        val occurrence = OccurrenceView("o1", 7, at("2026-11-13T07:00:00Z"), at("2026-11-13T07:00:00Z"), "on_time", listOf(
            itemRun("ir1", "Mix", "finished", label = "RW-7", finalState = "completed"), failed, lost,
        ))
        schedules.details["r1"] = detail(attention = NeedsAttention(1, 1, false), occurrences = listOf(occurrence))
        schedules.afterWrite = { w ->
            if (w == "acknowledge") {
                val acked = schedules.acknowledges.last().itemRunIds
                val left = listOf(failed, lost).filter { acked != null && it.id !in acked }
                schedules.details["r1"] = detail(
                    attention = NeedsAttention(left.count { it.status == "failed_to_start" }, left.count { it.status == "lost" }, false),
                    occurrences = listOf(occurrence.copy(runs = occurrence.runs.map { r -> r.copy(needsAttention = r in left) })),
                )
            }
        }
        show()
        waitFor("needs-attention")
        tag("needs-attention").assertTextEquals("Needs attention")
        tag("needs-attention-text").assertTextEquals("1 failed to start, 1 lost")
        shown("occurrence:o1")
        tag("occurrence-title:o1").assertTextEquals("Occurrence 7")
        tag("occurrence-origin:o1").assertTextEquals("On time")
        shown("item-run:ir2")
        tag("item-run-status:ir1").assertTextEquals("Finished")
        tag("item-run-status:ir2").assertTextEquals("Failed to start")
        tag("item-run-detail:ir2").assertTextEquals("Lot has no value from RW-7")
        compose.onNode(hasContentDescription("Dismiss Pack (Failed to start)"), useUnmergedTree = true).assertExists()
        assertTrue("a finished run has nothing to dismiss", !exists("dismiss:ir1"))

        tag("dismiss:ir2").performClick()
        compose.waitUntil(5_000) { schedules.acknowledges.isNotEmpty() }
        waitGone("dismiss:ir2")
        tag("needs-attention-text").assertTextEquals("1 lost")
        shown("dismiss-all").performClick()
        compose.waitUntil(5_000) { schedules.acknowledges.size == 2 }
        waitGone("needs-attention")
        assertTrue(!exists("dismiss:ir3") && !exists("dismiss-all"))
        assertEquals(
            listOf(FakeScheduleGateway.Acknowledge("r1", listOf("ir2")), FakeScheduleGateway.Acknowledge("r1", null)),
            schedules.acknowledges.toList(),
        )
    }

    @Test fun aRunLabelOpensTheRunWhileLiveAndItsHistoryOnceEnded() {
        runs.statuses["i1"] = "running"
        runs.statuses["i2"] = "completed"
        runs.history = listOf(HistorySummary("h2", "i2", "RW-2", "m", "Pack", "1.0.0", "Effective", "completed", NOW - 60_000, NOW, "RS-12 / occurrence 1"))
        schedules.details["r1"] = detail(
            occurrences = listOf(
                OccurrenceView("o2", 2, at("2026-11-13T07:00:00Z"), at("2026-11-13T07:00:00Z"), "late", listOf(
                    itemRun("a", "Mix", "started", label = "RW-3", instanceId = "i1"),
                )),
                OccurrenceView("o1", 1, at("2026-11-12T07:00:00Z"), at("2026-11-12T07:00:00Z"), "on_time", listOf(
                    itemRun("b", "Mix", "finished", label = "RW-2", instanceId = "i2", finalState = "completed"),
                )),
            ),
            events = listOf(ScheduleEventRow("e1", "r1", null, at("2026-11-12T07:00:00Z"), "paused", "user", "jsmith", null, null)),
        )
        show()
        waitFor("runtime-title")
        val o2 = shown("occurrence:o2").fetchSemanticsNode().boundsInRoot.top
        val o1 = shown("occurrence:o1").fetchSemanticsNode().boundsInRoot.top
        assertTrue("newest first", o2 < o1)
        tag("occurrence-origin:o2").assertTextEquals("Late")
        shown("run-link:a").assertTextEquals("RW-3").assertHeightIsAtLeast(48.dp).performClick()
        compose.waitUntil(5_000) { openedRun != null }
        assertEquals("i1", openedRun)
        assertNull(openedHistory)
        shown("run-link:b").assertTextEquals("RW-2").performClick()
        compose.waitUntil(5_000) { openedHistory != null }
        assertEquals("h2", openedHistory)

        shown("event-log")
        tag("event-text:e1").assertTextEquals("Paused by jsmith")
        tag("event-at:e1").assertTextEquals("Thu Nov 12, 07:00")
    }
}
