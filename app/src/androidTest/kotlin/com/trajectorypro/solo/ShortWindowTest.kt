package com.trajectorypro.solo

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.formkit.ui.STEP_FORM_TAG
import com.trajectorypro.solo.formkit.ui.StepBarTags
import com.trajectorypro.solo.library.ui.ImportFlow
import com.trajectorypro.solo.settings.Settings
import com.trajectorypro.solo.settings.SettingsStore
import com.trajectorypro.solo.settings.Theme
import com.trajectorypro.solo.shell.AppShell
import com.trajectorypro.solo.shell.Routes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Twelve text inputs, one per row: a form taller than a landscape window. */
private val LONG_FORM = Json.parseToJsonElement(
    """{"version":2,"sections":[{"id":"s","role":"content","rows":[""" +
        (1..12).joinToString(",") { """{"id":"r$it","blocks":[{"id":"b$it","type":"textInput","fieldName":"f$it","label":"Field $it"}]}""" } +
        "]}]}",
)

/**
 * I1 (final review): a short window (a phone in landscape is about 411 dp tall). The shell consumes the system-bar
 * padding, so no non-tab screen's own top bar adds the status bar a second time, and the run screen's header scrolls
 * away so the form keeps a usable height.
 */
@RunWith(AndroidJUnit4::class)
class ShortWindowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val runs = FakeRunGateway()
    private val library = OneRecordLibrary()
    private val store by lazy {
        SettingsStore(InstrumentationRegistry.getInstrumentation().targetContext, "short-window-${UUID.randomUUID()}")
    }
    private lateinit var nav: NavHostController
    private var statusBarDp: Dp = 0.dp

    /** [height] null: the whole window (the keyboard's insets only make sense for content that fills it). */
    private fun show(height: Dp? = SHORT) {
        compose.setContent {
            val density = LocalDensity.current
            statusBarDp = with(density) { WindowInsets.statusBars.getTop(density).toDp() }
            Box(if (height == null) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(height)) {
                val n = rememberNavController().also { nav = it }
                AppShell(runs, library, ImportFlow(library), Settings("", Theme.SYSTEM, 1f), n, settingsStore = store)
            }
        }
        compose.waitForIdle()
    }

    private fun count(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun waitFor(t: String) = compose.waitUntil(5_000) { count(t) > 0 }
    private fun bounds(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true).getBoundsInRoot()

    /** The screen's own top bar sits right under the status bar and is a plain 64 dp bar (no inset inside it). */
    private fun assertOneStatusBarInset(screen: String) {
        compose.waitUntil(5_000) { count("screen:$screen") > 0 && count("appbar") == 1 }
        val b = bounds("appbar")
        assertTrue("$screen: status bar inset is ${statusBarDp}; the test needs an edge-to-edge window", statusBarDp > 0.dp)
        assertTrue("$screen: top bar top ${b.top} should be the status bar ($statusBarDp)", (b.top - statusBarDp).value in -1f..1f)
        assertTrue("$screen: top bar height ${b.bottom - b.top} should be 64 dp (no second inset)", (b.bottom - b.top).value in 63f..65f)
    }

    @Test
    fun runScreenFormKeepsAUsableHeightInAShortWindow() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("s1")))
        runs.stepViews["i1" to "s1"] = stepView("i1", "s1", form = LONG_FORM)
        runs.specs["i1"] = JsonObject(emptyMap())
        show()
        compose.runOnIdle { nav.navigate(Routes.run("i1", "s1")) }
        waitFor(StepBarTags.BAR)
        assertOneStatusBarInset("run")

        // The header scrolls away with the form: after a drag up the form has nearly the whole height.
        compose.onNodeWithTag(STEP_FORM_TAG, useUnmergedTree = true).performTouchInput { swipeUp() }
        compose.waitForIdle()
        val form = bounds(STEP_FORM_TAG)
        assertTrue("form is ${form.bottom - form.top} tall in a $SHORT window", (form.bottom - form.top) >= 200.dp)
        assertTrue("the fixed row stays", count(StepBarTags.BAR) == 1)
    }

    /**
     * FW-M4: a real landscape window with the real soft keyboard up. The header is out of the way, and short
     * drags on the form scroll it both ways (FW-M1: the hidden header used to swallow them).
     */
    @Test
    fun withTheKeyboardUpInLandscapeTheHeaderIsOutAndTheFormScrollsBothWays() {
        // The AVD has a hardware keyboard; without this the soft keyboard never shows.
        val priorImeSetting = shell("settings get secure show_ime_with_hard_keyboard").trim()
        shell("settings put secure show_ime_with_hard_keyboard 1")
        try {
            compose.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            compose.waitUntil(10_000) { compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            runs.liveRuns = listOf(liveRun("i1", "running", activeStep("s1")))
            runs.stepViews["i1" to "s1"] = stepView("i1", "s1", form = LONG_FORM)
            runs.specs["i1"] = JsonObject(emptyMap())
            show(height = null)
            compose.runOnIdle { nav.navigate(Routes.run("i1", "s1")) }
            waitFor(StepBarTags.BAR)
            waitFor("appbar")

            compose.onNodeWithTag("control:b1", useUnmergedTree = true).performClick()
            val activity = compose.activity
            compose.waitUntil(10_000) {
                var up = false
                compose.runOnUiThread {
                    up = ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                up
            }
            compose.waitForIdle()
            compose.onNodeWithTag("appbar", useUnmergedTree = true).assertIsNotDisplayed()

            // Drags shorter than the header, started in the strip of fields above the fixed step bar (with the
            // keyboard up the bar covers the rest of the form). Opening the keyboard already scrolled the focused
            // field into view, collapsing the header; a drag back down, then up again, must move the form both ways
            // (a hidden header used to take the drag down, then swallow the drag up).
            val form = bounds(STEP_FORM_TAG)
            val bar = bounds(StepBarTags.BAR)
            assertTrue("fields stay visible above the step bar ($form, bar $bar)", bar.top - form.top >= 16.dp)
            fun drag(dy: Dp) {
                compose.onNodeWithTag(STEP_FORM_TAG, useUnmergedTree = true).performTouchInput {
                    down(Offset(centerX, ((bar.top - form.top) / 2).toPx()))
                    moveBy(Offset(0f, (dy / 2).toPx()), delayMillis = 50)
                    moveBy(Offset(0f, (dy / 2).toPx()), delayMillis = 50)
                    up()
                }
                compose.waitForIdle()
            }
            drag((-50).dp) // scroll the form up a little so a drag down has somewhere to go
            val top = bounds("control:b1").top
            drag(50.dp)
            val down = bounds("control:b1").top
            assertTrue("the drag down moved the form from $top to $down", down - top >= 20.dp)
            drag((-50).dp)
            val up = bounds("control:b1").top
            assertTrue("the drag up moved the form from $down to $up", down - up >= 20.dp)
        } finally {
            compose.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            if (priorImeSetting == "null" || priorImeSetting.isEmpty()) shell("settings delete secure show_ime_with_hard_keyboard")
            else shell("settings put secure show_ime_with_hard_keyboard $priorImeSetting")
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    @Test
    fun settingsResourcesAndHistoryRecordCountTheStatusBarOnce() {
        show()
        compose.runOnIdle { nav.navigate(Routes.SETTINGS) }
        assertOneStatusBarInset("settings")
        compose.runOnIdle { nav.navigate(Routes.RESOURCES) }
        assertOneStatusBarInset("resources")
        compose.runOnIdle { nav.navigate(Routes.history("h1")) }
        assertOneStatusBarInset("history-record")
    }

    private companion object {
        val SHORT = 360.dp
    }
}
