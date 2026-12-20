package com.trajectorypro.solo

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.trajectorypro.solo.shell.Routes
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.core.ActiveStep
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.formkit.ui.ImageResolver
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.importing.DeleteOutcome
import com.trajectorypro.solo.library.importing.ImportPlan
import com.trajectorypro.solo.library.importing.ImportSummary
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.library.store.MasterSummary
import com.trajectorypro.solo.library.ui.ImportFlow
import com.trajectorypro.solo.settings.Settings
import com.trajectorypro.solo.settings.Theme
import com.trajectorypro.solo.shell.AppShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private class EmptyLibrary : LibraryGateway {
    override val lineages = MutableStateFlow(emptyList<LineageView>())
    override suspend fun plan(uris: List<Uri>): ImportPlan = TODO()
    override suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary = TODO()
    override suspend fun cancel(plan: ImportPlan) = Unit
    override suspend fun versions(oid: String): List<MasterSummary> = emptyList()
    override suspend fun record(id: Long): MasterRecord? = null
    override suspend fun delete(id: Long): DeleteOutcome = TODO()
    override suspend fun imageResolverFor(spec: JsonObject): ImageResolver = ImageResolver { null }
    override suspend fun categories(): List<Category> = emptyList()
    override suspend fun categoriesOf(oid: String): Set<Long> = emptySet()
    override suspend fun createCategory(name: String): Long = TODO()
    override suspend fun renameCategory(id: Long, name: String) = Unit
    override suspend fun deleteCategory(id: Long) = Unit
    override suspend fun setCategories(oid: String, ids: Set<Long>) = Unit
}

private fun step(id: String, state: String = StepState.WAITING_USER, type: StepType = StepType.USER_INTERACTION) =
    ActiveStep(id, "oid-$id", "Step $id", type, state, "", 1L, null)

private fun run(id: String, vararg steps: ActiveStep) =
    LiveRun(id, "RW-$id", "m", "Master", "1.0.0", "Effective", "running", null, 1L, null, false, false, steps.toList())

@RunWith(AndroidJUnit4::class)
class AppShellTest {
    @get:Rule val compose = createComposeRule()

    private val runs = FakeRunGateway()
    private val library = EmptyLibrary()
    private val importFlow = ImportFlow(library)

    private fun show(width: Int = 400, settings: Settings = Settings("", Theme.SYSTEM, 1f)) {
        compose.setContent {
            Box(Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(width.dp).fillMaxHeight()) { AppShell(runs, library, importFlow, settings) }
        }
    }

    @Test fun theThreeTabsSwitchScreens() {
        show()
        compose.onNodeWithTag("empty").assertIsDisplayed() // Available is the Library screen
        compose.onNodeWithTag("tab:running").performClick()
        compose.onNodeWithTag("screen:running").assertIsDisplayed()
        compose.onNodeWithTag("tab:history").performClick()
        compose.onNodeWithTag("screen:history").assertIsDisplayed()
        compose.onNodeWithTag("tab:available").performClick()
        compose.onNodeWithTag("empty").assertIsDisplayed()
    }

    /** The app's icon sits left of the title on every tab. */
    @Test fun theAppIconSitsLeftOfEachTabTitle() {
        show()
        for ((tab, title) in listOf("running" to "Running", "history" to "History", "available" to "Available")) {
            compose.onNodeWithTag("tab:$tab").performClick()
            compose.onNodeWithTag("title", useUnmergedTree = true).assertTextEquals(title)
            val icon = compose.onNodeWithTag("title-icon", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val text = compose.onNodeWithTag("title", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue("icon left of the title on $tab", icon.right <= text.left)
        }
    }

    /** Home's top bar: ? opens Help, ⓘ opens About (version, copyright, licence); Back returns to Home. */
    @Test fun helpAndAboutOpenFromHome() {
        show()
        compose.onNodeWithContentDescription("Help").performClick()
        compose.onNodeWithTag("screen:help").assertIsDisplayed()
        compose.onNodeWithTag("page-icon", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Loading new workflows").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("TrajectoryPro Mission Designer", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("github.com/Dennis-Brandl/TrajectoryPro-Public", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("help-designer-link").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("can wait for more than two partners", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("help-back").performClick()
        compose.onNodeWithTag("empty").assertIsDisplayed()

        compose.onNodeWithContentDescription("About").performClick()
        compose.onNodeWithTag("screen:about").assertIsDisplayed()
        compose.onNodeWithTag("page-icon", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("about-version").assertTextEquals("Version ${BuildConfig.VERSION_NAME}")
        compose.onNodeWithTag("about-copyright").assertTextEquals("Copyright © 2026 Dennis L. Brandl")
        compose.onNodeWithTag("about-license").assertTextContains("Apache License, Version 2.0", substring = true)
        compose.onNodeWithTag("about-back").performClick()
        compose.onNodeWithTag("empty").assertIsDisplayed()
    }

    @Test fun theBadgeCountsWaitingUserStepsAndHidesAtZero() {
        runs.liveRuns = listOf(run("a", step("s1")), run("b", step("s2", StepState.PAUSED), step("s3", StepState.EXECUTING, StepType.ACTION_PROXY)))
        show()
        compose.waitUntil(5_000) { compose.onAllBadges() }
        compose.onNodeWithTag("badge", useUnmergedTree = true).assertTextEquals("2")
        runs.liveRuns = emptyList()
        runs.emitChange()
        compose.waitUntil(5_000) { !compose.onAllBadges() }
        compose.onNodeWithTag("badge", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun theTabBadgeCountsNeedsAttention() {
        val schedules = FakeScheduleGateway()
        schedules.attentionCount = 2
        compose.setContent {
            Box(Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(400.dp).fillMaxHeight()) {
                AppShell(runs, library, importFlow, Settings("", Theme.SYSTEM, 1f), schedules = schedules)
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("badge:schedules") }
        compose.onNodeWithTag("badge:schedules", useUnmergedTree = true).assertTextEquals("2")
        compose.onNodeWithTag("badge", useUnmergedTree = true).assertDoesNotExist() // the Running badge is its own
        compose.onNodeWithTag("tab:schedules").performClick()
        compose.onNodeWithTag("screen:schedules").assertIsDisplayed()
        compose.onNodeWithTag("title").assertTextEquals("Schedules")
        compose.onNodeWithTag("schedules-new").assertIsDisplayed()
        schedules.attentionCount = 0
        schedules.emitChange()
        compose.waitUntil(5_000) { !compose.onAllNodesWithTagExists("badge:schedules") }
    }

    @Test fun theScriptsBannerShowsTheReasonOnEveryTab() {
        runs.scriptsUnavailable = "no native library"
        show()
        val text = "Scripts can't run on this device: no native library. Workflows with script steps will stop at those steps."
        compose.onNodeWithTag("scripts-banner").assertTextEquals(text)
        compose.onNodeWithTag("tab:history").performClick()
        compose.onNodeWithTag("scripts-banner").assertIsDisplayed()
    }

    @Test fun noBannerWhenScriptsWork() {
        show()
        compose.onNodeWithTag("scripts-banner").assertDoesNotExist()
    }

    @Test fun aNarrowWindowGetsABarAndAWideOneARail() {
        show(width = 400)
        compose.onNodeWithTag("nav:bar").assertExists()
        compose.onNodeWithTag("nav:rail").assertDoesNotExist()
    }

    @Test fun aWideWindowGetsARail() {
        show(width = 900)
        compose.onNodeWithTag("nav:rail").assertExists()
        compose.onNodeWithTag("nav:bar").assertDoesNotExist()
        compose.onNodeWithTag("tab:running").performClick()
        compose.onNodeWithTag("screen:running").assertIsDisplayed()
    }

    @Test fun backOnAnotherTabGoesToAvailable() {
        show()
        compose.onNodeWithTag("tab:history").performClick()
        compose.onNodeWithTag("tab:running").performClick()
        compose.onNodeWithTag("screen:running").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("empty").assertIsDisplayed()
    }

    @Test fun settingsOpensFromTheTopBar() {
        show()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithTag("screen:settings").assertIsDisplayed()
    }

    /**
     * Phone pass: after a run started from Available, then History, the Available tab stopped working until the app
     * restarted. Each path ends by tapping Available, which must show the library.
     */
    private fun showWithNav(): NavHostController {
        lateinit var nav: NavHostController
        compose.setContent {
            val n = rememberNavController().also { nav = it }
            Box(Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(400.dp).fillMaxHeight()) {
                AppShell(runs, library, importFlow, Settings("", Theme.SYSTEM, 1f), n)
            }
        }
        compose.waitForIdle()
        navRef = nav
        return nav
    }

    private fun startARunFromAvailable(nav: NavHostController) {
        runs.liveRuns = listOf(run("i1", step("s1")))
        // The Start screen's onStarted: Available → Start → run, Start popped.
        compose.runOnIdle { nav.navigate(Routes.start(1)) }
        compose.runOnIdle { nav.navigate(Routes.run("i1")) { popUpTo(Routes.START) { inclusive = true } } }
        compose.waitForIdle()
    }

    private fun tapAvailableShowsTheLibrary(path: String) {
        compose.onNodeWithTag("tab:available").performClick()
        compose.waitForIdle()
        assertTrue("$path: Available shows ${routeOf()}", compose.onAllNodesWithTagExists("empty"))
    }

    private var navRef: NavHostController? = null
    private fun routeOf() = navRef?.currentBackStackEntry?.destination?.route

    @Test fun afterARunAndItsHistoryRecordAvailableStillWorks() {
        val nav = showWithNav()
        startARunFromAvailable(nav)
        compose.runOnIdle { nav.navigate(Routes.history("h1")) } // View in History
        compose.runOnIdle { nav.popBackStack() } // Back to the finished run
        compose.runOnIdle { leaveRun(nav) } // Back again: to Running
        compose.waitForIdle()
        compose.onNodeWithTag("tab:history").performClick()
        compose.waitForIdle()
        tapAvailableShowsTheLibrary("run → history record → back → back → History tab")
        compose.onNodeWithTag("tab:history").performClick()
        compose.onNodeWithTag("tab:running").performClick()
        tapAvailableShowsTheLibrary("then History, Running")
    }

    @Test fun afterARunLeftToRunningThenHistoryAvailableStillWorks() {
        val nav = showWithNav()
        startARunFromAvailable(nav)
        compose.runOnIdle { leaveRun(nav) }
        compose.waitForIdle()
        compose.onNodeWithTag("tab:history").performClick()
        compose.waitForIdle()
        tapAvailableShowsTheLibrary("run → Running → History tab")
    }

    @Test fun homeInTheRunMenuGoesToAvailableAndTheTabsStillWork() {
        val nav = showWithNav()
        runs.stepViews["i1" to "s1"] = stepView("i1", "s1", backAvailable = true)
        runs.specs["i1"] = JsonObject(emptyMap())
        startARunFromAvailable(nav)
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("run-menu") }
        compose.onNodeWithTag("run-menu").performClick()
        compose.onNodeWithTag("menu:home").performClick()
        compose.waitForIdle()
        assertTrue("Home shows ${routeOf()}", compose.onAllNodesWithTagExists("empty"))
        compose.onNodeWithTag("tab:running").performClick()
        compose.onNodeWithTag("screen:running").assertIsDisplayed()
        tapAvailableShowsTheLibrary("Home, then Running")
    }

    private fun leaveRun(nav: NavHostController) = com.trajectorypro.solo.shell.leaveToRunning(nav)

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllBadges() =
        onAllNodesWithTagExists("badge")

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagExists(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
}
