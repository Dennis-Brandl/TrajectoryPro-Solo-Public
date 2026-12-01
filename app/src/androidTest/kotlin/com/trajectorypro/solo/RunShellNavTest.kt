package com.trajectorypro.solo

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.formkit.ui.DefaultImageResolver
import com.trajectorypro.solo.formkit.ui.ImageResolver
import com.trajectorypro.solo.formkit.ui.StepBarTags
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
import com.trajectorypro.solo.shell.Routes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A library whose one record (id 7) can be started; nothing else is used. */
internal class OneRecordLibrary : LibraryGateway {
    override val lineages = MutableStateFlow(emptyList<LineageView>())
    override suspend fun plan(uris: List<Uri>): ImportPlan = TODO()
    override suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary = TODO()
    override suspend fun cancel(plan: ImportPlan) = Unit
    override suspend fun versions(oid: String): List<MasterSummary> = emptyList()
    override suspend fun record(id: Long): MasterRecord? = MasterRecord(
        id = 7, key = EntryKey("oid-1", "1.0.0", "Effective"), name = "Master", libraryName = null, description = null,
        specJson = """{"local_id":"wf","oid":"oid-1","version":"1.0.0","state":"Effective","steps":[],"connections":[]}""",
        contentHash = "h", needsV2Reasons = emptyList(), warnings = emptyList(), importedAt = 1L, sourceName = null,
    )
    override suspend fun delete(id: Long): DeleteOutcome = TODO()
    override suspend fun imageResolverFor(spec: JsonObject): ImageResolver = DefaultImageResolver
    override suspend fun categories(): List<Category> = emptyList()
    override suspend fun categoriesOf(oid: String): Set<Long> = emptySet()
    override suspend fun createCategory(name: String): Long = TODO()
    override suspend fun renameCategory(id: Long, name: String) = Unit
    override suspend fun deleteCategory(id: Long) = Unit
    override suspend fun setCategories(oid: String, ids: Set<Long>) = Unit
}

/** Task 8 fix round 1: leaving the run screen through the REAL shell graph and its `onLeave` wiring. */
@RunWith(AndroidJUnit4::class)
class RunShellNavTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val runs = FakeRunGateway()
    private val library = OneRecordLibrary()
    private lateinit var nav: NavHostController

    private fun show() {
        compose.setContent {
            val n = rememberNavController().also { nav = it }
            AppShell(runs, library, ImportFlow(library), Settings("", Theme.SYSTEM, 1f), n)
        }
        compose.waitForIdle()
    }

    /** Run [id] waits on `s1` without a Back ([back] false), so system Back leaves the run screen. */
    private fun waitingRun(id: String, row: String = "s1", back: Boolean = false) {
        runs.liveRuns = runs.liveRuns.filterNot { it.instanceId == id } + liveRun(id, "running", activeStep(row))
        runs.stepViews[id to row] = stepView(id, row, backAvailable = back)
        runs.specs[id] = JsonObject(emptyMap())
    }

    private fun count(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun waitFor(t: String) = compose.waitUntil(5_000) { count(t) > 0 }
    private fun click(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
    private fun route() = nav.currentBackStackEntry?.destination?.route
    private fun awaitRoute(r: String) = compose.waitUntil(5_000) { route() == r }
    private fun instance() = nav.currentBackStackEntry?.arguments?.getString(Routes.ARG_INSTANCE_ID)

    private fun openFromRunning(id: String) {
        click("tab:${Routes.RUNNING}")
        waitFor("run:$id")
        click("run:$id")
        awaitRoute(Routes.RUN)
        waitFor(StepBarTags.BAR)
    }

    @Test
    fun runningThenRunThenBackLandsOnRunningThenAvailable() {
        waitingRun("i1")
        show()
        openFromRunning("i1")
        Espresso.pressBack()
        awaitRoute(Routes.RUNNING)
        compose.waitForIdle()
        assertEquals(0, count("screen:run")) // it did not bounce back onto the run screen
        assertEquals(Routes.RUNNING, route())
        // Back again reaches Available (pressing it at the root would finish the test activity).
        assertEquals(Routes.AVAILABLE, nav.previousBackStackEntry?.destination?.route)
    }

    @Test
    fun startThenRunThenBackLandsOnRunningThenAvailable() {
        waitingRun("instance-0") // the fake's first start answers instance-0
        show()
        compose.runOnIdle { nav.navigate(Routes.start(7)) }
        waitFor("start-button")
        click("start-button")
        compose.waitUntil(5_000) { route() == Routes.RUN && instance() == "instance-0" }
        assertEquals(Routes.AVAILABLE, nav.previousBackStackEntry?.destination?.route) // Start was replaced
        waitFor(StepBarTags.BAR)
        Espresso.pressBack()
        awaitRoute(Routes.RUNNING)
        compose.waitForIdle()
        assertEquals(0, count("screen:run"))
        assertEquals(Routes.AVAILABLE, nav.previousBackStackEntry?.destination?.route) // Back again reaches Available
    }

    @Test
    fun afterASwitcherHopBackLandsOnRunning() {
        waitingRun("i1")
        waitingRun("i2", row = "t1")
        show()
        openFromRunning("i1")
        waitFor("switcher-current")
        click("switcher-current")
        waitFor("switch:i2:t1")
        click("switch:i2:t1")
        compose.waitUntil(5_000) { instance() == "i2" }
        waitFor(StepBarTags.BAR)
        Espresso.pressBack()
        awaitRoute(Routes.RUNNING)
        compose.waitForIdle()
        assertEquals(0, count("screen:run"))
        assertEquals(Routes.RUNNING, route())
    }

    @Test
    fun theStateScreensUpActionLandsOnRunningWithTheRunsLabel() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("x", state = StepState.EXECUTING, type = StepType.SCRIPT)))
        show()
        click("tab:${Routes.RUNNING}")
        waitFor("run:i1")
        click("run:i1")
        waitFor("run-working")
        // Opened straight onto a state screen: the title is the run's label from the gateway, not blank.
        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithTag("run-title", useUnmergedTree = true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString { it.text } == "RW-i1" }.getOrDefault(false)
        }
        click("topbar:leave")
        awaitRoute(Routes.RUNNING)
        compose.waitForIdle()
        assertEquals(0, count("screen:run"))
        assertTrue(runs.controls.isEmpty())
    }
}
