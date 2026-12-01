package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.history.HistoryScreen
import com.trajectorypro.solo.history.HistoryViewModel
import com.trajectorypro.solo.running.RunningScreen
import com.trajectorypro.solo.running.RunningViewModel
import com.trajectorypro.solo.schedule.ui.SchedulesScreen
import com.trajectorypro.solo.schedule.ui.SchedulesViewModel
import com.trajectorypro.solo.scheduling.controls.ResumePreview
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.enable.EnablePreview
import com.trajectorypro.solo.scheduling.masters.MasterScheduleView
import com.trajectorypro.solo.scheduling.recurrence.CalendarRange
import com.trajectorypro.solo.scheduling.recurrence.RangeEnd
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.views.NeedsAttention
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleView
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private val UTC: ZoneId = ZoneId.of("UTC")
private fun at(iso: String): Long = Instant.parse(iso).toEpochMilli()
private val NOW = at("2026-11-09T10:00:00Z")

internal fun runtimeView(
    id: String,
    label: String,
    name: String = "Day Production",
    status: String = "active",
    nextFireAt: Long? = null,
    attention: NeedsAttention = NeedsAttention(0, 0, false),
    masterId: String? = null,
    removable: Boolean = false,
) = RuntimeScheduleView(id, label, name, status, nextFireAt, "UTC", attention, 0, masterId, false, removable)

internal fun dailyAt(vararg times: String): Recurrence =
    Recurrence.Daily(1, false, times.map { LocalTime.parse(it) }, CalendarRange(LocalDate.parse("2026-11-09"), RangeEnd.NoEnd))

internal fun masterView(id: String, name: String, revision: Int = 1, recurrence: Recurrence = dailyAt("07:00")) =
    MasterScheduleView(id, ScheduleDefinition(name, null, recurrence, emptyList()), revision, 0L, 0L)

@RunWith(AndroidJUnit4::class)
class SchedulesScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val schedules = FakeScheduleGateway(UTC)
    private var opened: String? = null
    private var edited: String? = null
    private var resumed: String? = null

    private fun show() {
        compose.setContent {
            val vm: SchedulesViewModel = viewModel(factory = SchedulesViewModel.Factory(schedules) { NOW })
            SchedulesScreen(vm, onOpenRuntime = { opened = it }, onEditMaster = { edited = it }, onResumeRuntime = { resumed = it })
        }
    }

    private fun tag(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun exists(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(t: String) = compose.waitUntil(5_000) { exists(t) }
    private fun waitGone(t: String) = compose.waitUntil(5_000) { !exists(t) }
    private fun top(t: String) = tag(t).fetchSemanticsNode().boundsInRoot.top

    /** Final review minor: on a tablet the list is one readable 720 dp column; the cap must come before fillMaxSize. */
    @Test fun aWideScreenCapsTheListWidth() {
        compose.setContent {
            androidx.compose.foundation.layout.Box(Modifier.requiredWidth(1000.dp)) {
                val vm: SchedulesViewModel = viewModel(factory = SchedulesViewModel.Factory(schedules) { NOW })
                SchedulesScreen(vm, onOpenRuntime = {}, onEditMaster = {}, onResumeRuntime = {})
            }
        }
        waitFor("schedules-list")
        tag("schedules-list").assertWidthIsEqualTo(720.dp)
    }

    @Test fun runtimesComeFirstWithStatusNextStartAndNeedsAttention() {
        schedules.runtimes = listOf(
            runtimeView("r2", "RS-2", "Night Clean", nextFireAt = at("2026-11-09T22:00:00Z"), attention = NeedsAttention(2, 1, true)),
            runtimeView("r1", "RS-1", "Day Production", status = "cancelled", removable = true),
        )
        schedules.masters = listOf(masterView("m1", "Day Production", revision = 3, recurrence = dailyAt("06:00", "14:00")))
        show()
        waitFor("runtime-row:r2")
        tag("schedules-zone").assertTextEquals("Times are in UTC, where it is now Mon Nov 9, 10:00.")
        assertTrue("Runtime Schedules come first", top("schedules-runtimes") < top("masters-list"))
        assertTrue("newest first, as listed", top("runtime-row:r2") < top("runtime-row:r1"))
        tag("runtime-label:r2").assertTextEquals("RS-2")
        tag("runtime-name:r2").assertTextEquals("Night Clean")
        tag("runtime-status:r2").assertTextEquals("Active")
        tag("runtime-next:r2").assertTextEquals("Next start: Mon Nov 9, 22:00")
        tag("needs-attention:r2").assertTextEquals("Needs attention")
        tag("needs-attention-text:r2").assertTextEquals("2 failed to start, 1 lost, missed starts need a decision")
        tag("runtime-status:r1").assertTextEquals("Cancelled")
        tag("runtime-next:r1").assertTextEquals("Next start: —")
        assertTrue("no pill when all is well", !exists("needs-attention:r1"))
        tag("master-name:m1").assertTextEquals("Day Production")
        tag("master-meta:m1").assertTextEquals("Version 3 · Every day at 06:00, 14:00")

        // The ⋯ menu offers what the status allows.
        tag("runtime-menu:r2").performClick()
        tag("runtime-action:r2:pause").assertIsDisplayed()
        tag("runtime-action:r2:cancel").assertIsDisplayed()
        assertTrue(!exists("runtime-action:r2:resume") && !exists("runtime-action:r2:remove"))
        tag("runtime-action:r2:pause").performClick()
        compose.waitUntil(5_000) { schedules.pauses.isNotEmpty() }
        assertEquals(listOf("r2"), schedules.pauses.toList())

        tag("runtime-menu:r1").performClick()
        tag("runtime-action:r1:remove").performClick()
        tag("remove-confirm").performClick()
        compose.waitUntil(5_000) { schedules.removes.isNotEmpty() }
        assertEquals(listOf("r1"), schedules.removes.toList())

        tag("runtime-label:r2").performClick()
        assertEquals("r2", opened)
    }

    @Test fun aResumeThatNeedsADecisionAndDecideMissedStartsOpenTheDetailToDecide() {
        schedules.runtimes = listOf(
            runtimeView("r2", "RS-2", attention = NeedsAttention(0, 0, true)),
            runtimeView("r1", "RS-1", status = "paused"),
        )
        schedules.resumePreviews["r1"] = ResumePreview(2, false, NOW - 86_400_000, NOW, true, emptyList())
        show()
        waitFor("runtime-menu:r2")
        tag("runtime-menu:r2").performClick()
        tag("runtime-action:r2:decide").performClick()
        compose.waitUntil(5_000) { resumed != null }
        assertEquals("r2", resumed)
        resumed = null
        tag("runtime-menu:r1").performClick()
        tag("runtime-action:r1:resume").performClick()
        compose.waitUntil(5_000) { resumed != null }
        assertEquals("r1", resumed)
        assertTrue("a Resume that needs a choice is not sent from the list", schedules.resumes.isEmpty())
        assertEquals(null, opened)
    }

    @Test fun cancelNeedsAReasonFromTheMenu() {
        schedules.runtimes = listOf(runtimeView("r1", "RS-1", status = "paused"))
        show()
        waitFor("runtime-menu:r1")
        tag("runtime-menu:r1").performClick()
        tag("runtime-action:r1:cancel").performClick()
        tag("cancel-confirm").assertIsNotEnabled()
        tag("cancel-reason").performTextInput("  Line down  ")
        tag("cancel-confirm").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { schedules.cancels.isNotEmpty() }
        assertEquals(FakeScheduleGateway.Cancel("r1", "Line down"), schedules.cancels.single())
    }

    @Test fun aMasterWithALiveRuntimeCanStillEnableAndSaysItReplacesIt() {
        schedules.runtimes = listOf(runtimeView("r3", "RS-3", masterId = "m1", status = "paused"), runtimeView("r1", "RS-1", masterId = "m2", status = "finished"))
        schedules.masters = listOf(masterView("m1", "Day Production"), masterView("m2", "Night Clean"))
        show()
        waitFor("master-row:m1")
        tag("master-enable:m1").assertIsEnabled()
        compose.onNodeWithTag("master-enable:m1").assertTextEquals("Enable Schedule")
        tag("master-live:m1").assertTextEquals("RS-3 is on. Enable Schedule replaces it.")
        tag("master-enable:m2").assertIsEnabled()
        assertTrue("an ended Runtime is not on", !exists("master-live:m2"))
        tag("master-edit:m1").performClick()
        assertEquals("m1", edited)
    }

    @Test fun enableShowsTheFirstThreeStartsAndWarningsThenEnables() {
        schedules.masters = listOf(masterView("m1", "Day Production"))
        schedules.previews["m1"] = EnablePreview(
            listOf("2026-11-09T12:00:00Z", "2026-11-09T20:00:00Z", "2026-11-10T12:00:00Z").map(Instant::parse), UTC,
            listOf("\"Pack\" version 1.0.0 is Draft, not Effective"), emptyList(),
        )
        schedules.enableResult = { id -> FakeScheduleGateway.runtimeRow("rs-new", "RS-4", id) }
        show()
        waitFor("master-enable:m1")
        tag("master-enable:m1").performClick()
        waitFor("enable-start:2")
        tag("enable-dialog").assertIsDisplayed()
        tag("enable-start:0").assertTextEquals("Mon Nov 9, 12:00")
        tag("enable-start:1").assertTextEquals("Mon Nov 9, 20:00")
        tag("enable-start:2").assertTextEquals("Tue Nov 10, 12:00")
        tag("enable-warning:0").assertTextEquals("\"Pack\" version 1.0.0 is Draft, not Effective")
        tag("enable-confirm").assertIsEnabled().performClick()
        waitGone("enable-dialog")
        assertEquals(listOf("m1"), schedules.enables.toList())
    }

    @Test fun deletingAMasterAsksFirst() {
        schedules.masters = listOf(masterView("m1", "Day Production"))
        show()
        waitFor("master-delete:m1")
        tag("master-delete:m1").performClick()
        tag("delete-master-title").assertTextEquals("Delete \"Day Production\"?")
        tag("delete-master-confirm").performClick()
        compose.waitUntil(5_000) { schedules.deletedMasters.isNotEmpty() }
        assertEquals(listOf("m1"), schedules.deletedMasters.toList())
    }

    @Test fun emptyListsSayHowToStart() {
        show()
        waitFor("runtimes-empty")
        tag("runtimes-empty").assertTextEquals("No Runtime Schedules. Use Enable Schedule on a Master Schedule to start one.")
        tag("masters-empty").assertTextEquals("No Master Schedules.")
    }

    @Test fun aScheduledRunShowsItsScheduleLabelInRunningAndHistory() {
        val runs = FakeRunGateway()
        runs.liveRuns = listOf(
            LiveRun("i1", "RW-1", "m", "Pack", "1.0.0", "Effective", "running", null, NOW, "RS-12 / occurrence 7", false, false, emptyList()),
            LiveRun("i2", "RW-2", "m", "Pack", "1.0.0", "Effective", "running", null, NOW, null, false, false, emptyList()),
        )
        runs.history = listOf(
            HistorySummary("h1", "i0", "RW-0", "m", "Pack", "1.0.0", "Effective", "completed", NOW - 60_000, NOW, "RS-12 / occurrence 6"),
            HistorySummary("h2", "i9", "RW-9", "m", "Pack", "1.0.0", "Effective", "completed", NOW - 60_000, NOW, null),
        )
        compose.setContent {
            Column(Modifier.fillMaxSize()) {
                val running: RunningViewModel = viewModel(factory = RunningViewModel.Factory(runs) { NOW })
                Column(Modifier.weight(1f)) { RunningScreen(running, onOpen = {}) }
                val history: HistoryViewModel = viewModel(
                    factory = HistoryViewModel.Factory(runs, FakeLibrary(emptyList()), clock = { NOW }, zone = { UTC }),
                )
                Column(Modifier.weight(1f)) { HistoryScreen(history, onOpen = {}) }
            }
        }
        waitFor("schedule:i1")
        tag("schedule:i1").assertTextEquals("RS-12 / occurrence 7")
        assertTrue(!exists("schedule:i2"))
        waitFor("hschedule:h1")
        tag("hschedule:h1").assertTextEquals("RS-12 / occurrence 6")
        assertTrue(!exists("hschedule:h2"))
    }

    /** B10: the banner shows while exact alarms are off and a Runtime is active or paused; Allow opens the system page. */
    @Test fun theExactAlarmBannerShowsWhileAlarmsAreOffAndARuntimeIsActive() {
        val allowed = kotlinx.coroutines.flow.MutableStateFlow(false)
        schedules.runtimes = listOf(runtimeView("r1", "RS-1", status = "paused"), runtimeView("r0", "RS-0", status = "cancelled"))
        compose.setContent {
            val vm: SchedulesViewModel = viewModel(factory = SchedulesViewModel.Factory(schedules, allowed) { NOW })
            SchedulesScreen(vm, onOpenRuntime = {}, onEditMaster = {})
        }
        waitFor("exact-alarm-banner")
        tag("exact-alarm-banner-text").assertTextEquals("Exact alarms are off. Scheduled starts can be up to an hour late.")
        compose.onNodeWithTag("exact-alarm-allow").assertTextEquals("Allow").assertIsDisplayed()

        allowed.value = true
        waitGone("exact-alarm-banner")

        allowed.value = false
        waitFor("exact-alarm-banner")
        schedules.runtimes = listOf(runtimeView("r0", "RS-0", status = "cancelled"))
        schedules.emitChange()
        waitGone("exact-alarm-banner")
    }
}
