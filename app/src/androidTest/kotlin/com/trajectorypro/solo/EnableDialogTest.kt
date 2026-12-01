package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.schedule.ui.EnableDialog
import com.trajectorypro.solo.scheduling.definition.DefinitionProblem
import com.trajectorypro.solo.scheduling.enable.EnablePreview
import com.trajectorypro.solo.scheduling.enable.LiveCopy
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Port of MissionCommander `EnableDialog.test.tsx`, test by test. Names are the reference's in camel case: the
 * androidTest APK targets minSdk 26, whose DEX format refuses spaces in method names. The reference's "a 422" is
 * Solo's `ScheduleError` with problems (`ENABLE_INVALID`): there is no HTTP.
 */
@RunWith(AndroidJUnit4::class)
class EnableDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val utc: ZoneId = ZoneId.of("UTC")
    private val times = listOf("2026-11-09T12:00:00Z", "2026-11-09T20:00:00Z", "2026-11-10T12:00:00Z").map(Instant::parse)
    private val schedules = FakeScheduleGateway(utc).apply {
        previews["m1"] = EnablePreview(times, utc, emptyList(), emptyList())
        enableResult = { id -> FakeScheduleGateway.runtimeRow("r1", "RS-3", id) }
    }
    private var closed = 0
    private var enabled: RuntimeScheduleRow? = null
    private val errors = mutableListOf<String>()

    private fun renderDialog() {
        compose.setContent {
            EnableDialog(
                schedules, masterId = "m1", masterName = "Day Production",
                onClose = { closed++ }, onEnabled = { enabled = it }, onError = { errors += it },
            )
        }
    }

    private fun tag(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun exists(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun count(prefix: String) = (0 until 10).count { exists("$prefix$it") }
    private fun waitFor(t: String) = compose.waitUntil(5_000) { exists(t) }

    @Test fun showsTheFirstThreeFireTimesAndEnables() {
        renderDialog()
        waitFor("enable-starts")
        assertEquals(3, count("enable-start:"))
        tag("enable-start:0").assertTextEquals("Mon Nov 9, 12:00")
        tag("enable-title").assertTextEquals("Enable schedule \"Day Production\"?")
        compose.onNodeWithTag("enable-confirm").assertTextEquals("Enable Schedule")
        org.junit.Assert.assertFalse(exists("enable-replace"))
        tag("enable-confirm").performClick()
        compose.waitUntil(5_000) { enabled != null }
        assertEquals("RS-3", enabled!!.label)
        assertEquals(listOf("m1"), schedules.enables.toList())
        assertTrue("nothing on: no replace", schedules.replaces.isEmpty())
    }

    /** Reference f4066543 / e40f542b: a copy that is on is named, and Enable cancels and replaces it. */
    @Test fun aCopyThatIsOnIsReplacedInOneStep() {
        schedules.previews["m1"] = EnablePreview(times, utc, emptyList(), emptyList(), live = LiveCopy("r1", "RS-1"), revision = 3)
        compose.setContent {
            EnableDialog(
                schedules, masterId = "m1", masterName = "Day Production",
                onClose = { closed++ }, onEnabled = { enabled = it }, onError = { errors += it }, reason = "New time",
            )
        }
        waitFor("enable-replace")
        tag("enable-replace").assertTextEquals(
            "RS-1 is on. Enabling cancels it and turns on version 3. Workflows it already started keep running.",
        )
        compose.onNodeWithTag("enable-confirm").assertTextEquals("Cancel RS-1 and Enable").performClick()
        compose.waitUntil(5_000) { enabled != null }
        assertEquals(listOf("m1" to "New time"), schedules.replaces.toList())
    }

    @Test fun listsTheWarningsSuchAsAWorkflowThatIsNotEffective() {
        schedules.previews["m1"] = EnablePreview(times, utc, listOf("\"Pack\" version 1.0.0 is Draft, not Effective"), emptyList())
        renderDialog()
        waitFor("enable-warning:0")
        tag("enable-warning:0").assertTextEquals("\"Pack\" version 1.0.0 is Draft, not Effective")
        tag("enable-confirm").assertIsEnabled()
    }

    @Test fun problemsFoundByThePreviewAreListedAndEnableIsNotOffered() {
        schedules.previews["m1"] = EnablePreview(
            emptyList(), utc, emptyList(),
            listOf(DefinitionProblem("items[0].workflow", "WORKFLOW_NOT_FOUND", "No workflow named \"Gone\"")),
        )
        renderDialog()
        waitFor("enable-problem:0")
        tag("enable-problem:0").assertTextContains("No workflow named \"Gone\"", substring = true)
        tag("enable-confirm").assertIsNotEnabled()
    }

    @Test fun aRefusalListsEveryProblemAndKeepsTheDialogOpen() {
        schedules.failNextWrite["enable"] = ScheduleError(
            "ENABLE_INVALID", "The schedule cannot be enabled",
            listOf(
                DefinitionProblem("items[0].workflow", "WORKFLOW_NOT_FOUND", "No workflow named \"Gone\""),
                DefinitionProblem("items[1].chain[0].params.Lot", "PARAM_UNKNOWN", "Pack has no parameter Lot"),
            ),
        )
        renderDialog()
        waitFor("enable-starts")
        tag("enable-confirm").performClick()
        waitFor("enable-problems")
        tag("enable-problem:0").assertTextEquals("Start item 1: No workflow named \"Gone\"")
        tag("enable-problem:1").assertTextEquals("Start item 2, chained item 1, Lot: Pack has no parameter Lot")
        assertNull(enabled)
        assertEquals(0, closed)
        assertTrue(exists("enable-dialog"))
    }

    @Test fun aRefusalWithoutProblemsIsReportedAndTheDialogStaysOpen() {
        schedules.failNextWrite["enable"] = ScheduleError("RUNTIME_ACTIVE", "RS-2 is already on for this Master Schedule; cancel it first")
        renderDialog()
        waitFor("enable-starts")
        tag("enable-confirm").performClick()
        compose.waitUntil(5_000) { errors.isNotEmpty() }
        assertEquals(listOf("RS-2 is already on for this Master Schedule; cancel it first"), errors)
        assertNull(enabled)
    }
}
