package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.library.ui.ImportFlow
import com.trajectorypro.solo.settings.Settings
import com.trajectorypro.solo.settings.Theme
import com.trajectorypro.solo.shell.AppShell
import com.trajectorypro.solo.shell.Routes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** B8: a notification's route reaches [AppShell] through `openRoute`, which navigates once and reports it. */
@RunWith(AndroidJUnit4::class)
class NotificationTapTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val runs = FakeRunGateway()
    private val library = OneRecordLibrary()
    private val route = MutableStateFlow<String?>(null)
    private var opened = 0
    private var generation by mutableIntStateOf(0)
    private lateinit var nav: NavHostController

    private fun show(request: String?) {
        route.value = request
        compose.setContent {
            key(generation) {
                val n = rememberNavController().also { nav = it }
                AppShell(
                    runs, library, ImportFlow(library), Settings("", Theme.SYSTEM, 1f), n,
                    schedules = FakeScheduleGateway(),
                    openRoute = route, onRouteOpened = { opened++; route.value = null },
                )
            }
        }
        compose.waitForIdle()
    }

    private fun waitingRun(id: String, row: String) {
        runs.liveRuns = runs.liveRuns.filterNot { it.instanceId == id } + liveRun(id, "running", activeStep(row))
        runs.stepViews[id to row] = stepView(id, row, backAvailable = false)
        runs.specs[id] = JsonObject(emptyMap())
    }

    private fun count(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun waitFor(t: String) = compose.waitUntil(5_000) { count(t) > 0 }
    private fun route() = nav.currentBackStackEntry?.destination?.route
    private fun stepTitle() = compose.onNodeWithTag("run-title", useUnmergedTree = true)
        .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { it.text }

    @Test
    fun aStepRouteOpensThatStepAndBackReturnsToRunning() {
        waitingRun("i1", "s2")
        show(Routes.run("i1", "s2"))
        waitFor("run-title")
        compose.waitUntil(5_000) { stepTitle() == "Step s2" }
        Espresso.pressBack()
        compose.waitUntil(5_000) { route() == Routes.RUNNING }
        assertEquals(0, count("screen:run"))
    }

    /** M9: a launch from recents replays the old intent; its route is ignored. */
    @Test
    fun aLaunchFromHistoryIgnoresTheRoute() {
        val tap = android.content.Intent().putExtra(com.trajectorypro.solo.background.AndroidNotices.EXTRA_ROUTE, Routes.SCHEDULES)
        assertEquals(Routes.SCHEDULES, MainActivity.routeOf(tap))
        tap.addFlags(android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertEquals(null, MainActivity.routeOf(tap))
    }

    @Test
    fun theSchedulesRouteOpensTheSchedulesTab() {
        show(Routes.SCHEDULES)
        compose.waitUntil(5_000) { route() == Routes.SCHEDULES }
    }

    @Test
    fun aTapForAnAnsweredStepOpensTheRunsCurrentStep() {
        waitingRun("i1", "s3")
        show(Routes.run("i1", "gone"))
        waitFor("run-title")
        compose.waitUntil(5_000) { stepTitle() == "Step s3" }
    }

    @Test
    fun aTapForAFinishedRunShowsItsHistory() {
        runs.statuses["i1"] = "completed"
        runs.history = listOf(HistorySummary("h1", "i1", "RW-i1", "m", "Master", "1.0.0", "Effective", "completed", 1L, 2L, null))
        show(Routes.run("i1", "s2"))
        waitFor("run-finished")
        waitFor("view-history")
    }

    @Test
    fun aRouteOpensOnlyOnce() {
        waitingRun("i1", "s2")
        show(Routes.run("i1", "s2"))
        waitFor("run-title")
        assertEquals(1, opened)
        Espresso.pressBack()
        compose.waitUntil(5_000) { route() == Routes.RUNNING }
        compose.runOnIdle { generation++ } // a new composition: the cleared route must not open the run again
        compose.waitForIdle()
        assertEquals(0, count("screen:run"))
        assertEquals(1, opened)
    }

    @Test
    fun aSecondRunRouteSitsDirectlyAboveRunning() {
        waitingRun("i1", "s1")
        waitingRun("i2", "t1")
        show(Routes.run("i1", "s1"))
        compose.waitUntil(5_000) { count("run-title") > 0 && stepTitle() == "Step s1" }
        compose.runOnIdle { route.value = Routes.run("i2", "t1") }
        compose.waitUntil(5_000) { count("run-title") > 0 && stepTitle() == "Step t1" }
        Espresso.pressBack()
        compose.waitUntil(5_000) { route() == Routes.RUNNING }
        assertEquals(0, count("screen:run"))
    }

    @Test
    fun aSavedRunStackDoesNotSitBelowTheOpenedRun() {
        waitingRun("i1", "s1")
        waitingRun("i2", "t1")
        show(Routes.run("i1", "s1"))
        compose.waitUntil(5_000) { count("run-title") > 0 && stepTitle() == "Step s1" }
        compose.runOnIdle { nav.navigate(Routes.HISTORY) { popUpTo(Routes.AVAILABLE) { saveState = true } } }
        compose.waitUntil(5_000) { route() == Routes.HISTORY }
        compose.runOnIdle { route.value = Routes.run("i2", "t1") }
        compose.waitUntil(5_000) { count("run-title") > 0 && stepTitle() == "Step t1" }
        Espresso.pressBack()
        compose.waitUntil(5_000) { route() == Routes.RUNNING }
        assertEquals(0, count("screen:run"))
    }

    @Test
    fun aRouteOfAnotherShapeIsIgnored() {
        show("settings")
        for (bad in listOf("run/a/b", "run/x/../settings", "run/", "start/1")) {
            compose.runOnIdle { route.value = bad }
            compose.waitUntil(5_000) { route.value == null }
        }
        compose.waitForIdle()
        assertEquals(Routes.AVAILABLE, route())
    }
}
