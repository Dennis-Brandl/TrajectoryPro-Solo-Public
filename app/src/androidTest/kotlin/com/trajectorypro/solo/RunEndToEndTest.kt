package com.trajectorypro.solo

import androidx.test.espresso.Espresso
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.core.isUserWaiting
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.ui.StepBarTags
import com.trajectorypro.solo.run.RunCopy
import com.trajectorypro.solo.run.RuntimeRunGateway
import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.shell.Routes
import com.trajectorypro.solo.shell.runRoute
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Plan 5 Task 8: the real run screen over a real [EngineRuntime] + [RuntimeRunGateway] — one run start to finish,
 * then two runs of the same workflow at once (spec §11), answered interleaved through the switcher.
 */
@RunWith(AndroidJUnit4::class)
class RunEndToEndTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "run-e2e-${UUID.randomUUID()}.db"
    private lateinit var runtime: EngineRuntime
    private lateinit var gw: RuntimeRunGateway
    private lateinit var nav: NavHostController

    @Before fun setUp() {
        runtime = EngineRuntime(ctx, dbName = dbName)
        gw = RuntimeRunGateway(runtime)
    }

    @After fun tearDown() {
        runCatching { runtime.close() }
        ctx.deleteDatabase(dbName)
    }

    private val bar = """"button_bar":{"format":"fixed"}"""

    private fun step(oid: String, type: String, extra: String = "") =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

    /** START → "Enter name" (a text input bound to `Response.Name`) → "Check" (no form) → END, both fixed-row screens. */
    private val spec: JsonObject = Json.parseToJsonElement(
        """{"local_id":"wf","oid":"wf-run-e2e","version":"1.0.0","last_modified_date":"2026-01-01","schemaVersion":"5.0","steps":[""" +
            listOf(
                step("s", "START"),
                step(
                    "Enter name", "USER_INTERACTION",
                    """$bar,"form_document":{"version":2,"sections":[{"id":"sec","role":"content","rows":[{"id":"r","blocks":[""" +
                        """{"id":"q","type":"textInput","label":"Name","fieldName":"name","outputParameter":"Response.Name"}]}]}]},""" +
                        """"output_parameter_specifications":[{"id":"Response.Name","target":"Response.Name"}]""",
                ),
                step("Check", "USER_INTERACTION", bar),
                step("e", "END"),
            ).joinToString(",") +
            """],"connections":[{"from_step_id":"s","to_step_id":"Enter name"},{"from_step_id":"Enter name","to_step_id":"Check"},""" +
            """{"from_step_id":"Check","to_step_id":"e"}]}""",
    ).jsonObject

    private fun show(instanceId: String) {
        compose.setContent {
            val n = rememberNavController().also { nav = it }
            NavHost(n, startDestination = Routes.RUNNING) {
                composable(Routes.RUNNING) { Text("Running") }
                composable(Routes.HISTORY_DETAIL) { Text("History") }
                runRoute(n, gw, StubLibrary(), onLeave = { n.popBackStack(Routes.RUNNING, inclusive = false) })
            }
        }
        compose.runOnIdle { nav.navigate(Routes.run(instanceId)) }
    }

    private fun tag(t: String): SemanticsNodeInteraction = compose.onNodeWithTag(t, useUnmergedTree = true)
    /** Opens the switcher's list (second phone pass: it shows only the current step) until [entry] is in it. */
    private fun openSwitcherFor(entry: String) {
        compose.waitUntil(10_000) {
            if (!has(entry) && has("switcher-current")) runCatching { tag("switcher-current").performClick() }
            compose.waitForIdle()
            has(entry)
        }
    }

    private fun has(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun text(t: String): String? = runCatching {
        tag(t).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
    }.getOrNull()

    private fun awaitTitle(name: String) = compose.waitUntil(10_000) { has("run-title") && text("run-title") == name }

    /** Answer the shown step: type [typed] into the name field when given, then press Continue once it is enabled. */
    private fun answer(typed: String? = null) {
        if (typed != null) {
            compose.waitUntil(10_000) { has("control:q") }
            tag("control:q").performTextInput(typed)
        }
        val cont = StepBarTags.job(ButtonJob.CONTINUE)
        compose.waitUntil(10_000) { has(cont) && runCatching { tag(cont).assertIsEnabled(); true }.getOrDefault(false) }
        tag(cont).performClick()
    }

    private fun awaitFinished() = compose.waitUntil(15_000) { text("run-finished") == RunCopy.finished("Completed") }

    private fun nameOutput(instanceId: String): String? = runBlocking {
        val h = gw.historyOfInstance(instanceId) ?: return@runBlocking null
        val record = gw.historyRecord(h.id) ?: return@runBlocking null
        (record.stepRuns.single { it.stepOid == "Enter name" }.outputParameters?.get("Response.Name") as? JsonPrimitive)?.content
    }

    private fun waitingRow(instanceId: String, stepOid: String): String = runBlocking {
        gw.activeSteps(instanceId).single { it.stepOid == stepOid && it.isUserWaiting }.stepRowId
    }

    @Test
    fun oneRunFromStartToFinished() {
        val run = runBlocking { gw.start(spec, emptyMap()) }
        show(run.instanceId)
        awaitTitle("Enter name")
        compose.waitUntil(5_000) { text("run-subtitle") == "${run.runtimeLabel} · wf" }
        answer("Ada")
        awaitTitle("Check")
        answer()
        awaitFinished()
        compose.waitUntil(10_000) { has("view-history") }
        assertEquals("Ada", nameOutput(run.instanceId))
    }

    @Test
    fun twoRunsAtOnceKeepTheirOwnAnswers() {
        val one = runBlocking { gw.start(spec, emptyMap()) }
        val two = runBlocking { gw.start(spec, emptyMap()) }
        val twoFirst = waitingRow(two.instanceId, "Enter name")
        show(one.instanceId)
        awaitTitle("Enter name")
        // The first run's screen offers the second run's step in the switcher's list.
        val chip = "switch:${two.instanceId}:$twoFirst"
        openSwitcherFor(chip)
        assertEquals("Enter name · ${two.runtimeLabel}", text("switch-label:${two.instanceId}:$twoFirst"))
        Espresso.pressBack() // close the list

        answer("One") // run one, first step
        awaitTitle("Check")
        openSwitcherFor(chip)
        tag(chip).performClick() // to run two
        compose.waitUntil(10_000) { nav.currentBackStackEntry?.arguments?.getString(Routes.ARG_INSTANCE_ID) == two.instanceId }
        awaitTitle("Enter name")
        answer("Two") // run two, first step
        awaitTitle("Check")
        // Run one's second step is now in the switcher.
        val oneCheck = waitingRow(one.instanceId, "Check")
        openSwitcherFor("switch:${one.instanceId}:$oneCheck")
        Espresso.pressBack()
        answer() // run two, second step
        awaitFinished()
        assertEquals("completed", runBlocking { gw.instanceStatus(two.instanceId) })
        assertEquals("running", runBlocking { gw.instanceStatus(one.instanceId) })

        compose.runOnIdle { nav.navigate(Routes.run(one.instanceId)) }
        compose.waitUntil(10_000) { nav.currentBackStackEntry?.arguments?.getString(Routes.ARG_INSTANCE_ID) == one.instanceId }
        awaitTitle("Check")
        answer() // run one, second step
        awaitFinished()

        assertEquals("One", nameOutput(one.instanceId))
        assertEquals("Two", nameOutput(two.instanceId))
    }
}
