package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import com.trajectorypro.solo.run.DraftStore
import com.trajectorypro.solo.run.RuntimeRunGateway
import com.trajectorypro.solo.run.sweepDrafts
import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.shell.Routes
import com.trajectorypro.solo.shell.runRoute
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Plan 5 Task 9: drafts through the real run screen and a real runtime. The process death is a run screen whose view
 * model was cleared (it left the back stack) and a closed runtime, then a new runtime on the same database.
 */
@RunWith(AndroidJUnit4::class)
class DraftRestoreTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "draft-restore-${UUID.randomUUID()}.db"
    private val drafts = DraftStore(ctx, "solo-drafts-restore-test")
    private lateinit var runtime: EngineRuntime
    private lateinit var gw: RuntimeRunGateway
    private lateinit var nav: NavHostController
    private var gwState by mutableStateOf<RuntimeRunGateway?>(null)

    @Before fun setUp() {
        runtime = EngineRuntime(ctx, dbName = dbName)
        gw = RuntimeRunGateway(runtime)
    }

    @After fun tearDown() {
        runCatching { runtime.close() }
        ctx.deleteDatabase(dbName)
        runBlocking { drafts.sweep(emptySet()) }
    }

    private val bar = """"button_bar":{"format":"fixed"}"""

    private fun step(oid: String, type: String, extra: String = "") =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

    /** START, "Enter name" (text input), "Again" (Yes: END; No: back to "Enter name", the loop's next pass). */
    private val spec: JsonObject = Json.parseToJsonElement(
        """{"local_id":"wf","oid":"wf-draft","version":"1.0.0","last_modified_date":"2026-01-01","schemaVersion":"5.0","steps":[""" +
            listOf(
                step("s", "START"),
                step(
                    "Enter name", "USER_INTERACTION",
                    """$bar,"form_document":{"version":2,"sections":[{"id":"sec","role":"content","rows":[{"id":"r","blocks":[""" +
                        """{"id":"q","type":"textInput","label":"Name","fieldName":"name","outputParameter":"Response.Name"}]}]}]},""" +
                        """"output_parameter_specifications":[{"id":"Response.Name","target":"Response.Name"}]""",
                ),
                step("Again", "YES_NO", """$bar,"yes_no_config":{"yes_value":"yes","no_value":"no"}"""),
                step("e", "END"),
            ).joinToString(",") +
            """],"connections":[{"from_step_id":"s","to_step_id":"Enter name"},{"from_step_id":"Enter name","to_step_id":"Again"},""" +
            """{"from_step_id":"Again","to_step_id":"e","source_handle_id":"yes"},""" +
            """{"from_step_id":"Again","to_step_id":"Enter name","source_handle_id":"no"}]}""",
    ).jsonObject

    private fun show() {
        gwState = gw
        compose.setContent {
            val g = gwState!!
            // A new gateway means a new screen tree (a new process): the graph is built again around it.
            key(g) {
                val n = rememberNavController().also { nav = it }
                NavHost(n, startDestination = Routes.RUNNING) {
                    composable(Routes.RUNNING) { Text("Running") }
                    composable(Routes.HISTORY_DETAIL) { Text("History") }
                    runRoute(n, g, StubLibrary(), onLeave = { n.popBackStack(Routes.RUNNING, inclusive = false) }, drafts = drafts)
                }
            }
        }
    }

    private fun tag(t: String): SemanticsNodeInteraction = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun has(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun text(t: String): String? = runCatching {
        tag(t).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
    }.getOrNull()

    private fun fieldText(): String? = runCatching {
        tag("control:q").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text
    }.getOrNull()

    private fun awaitTitle(name: String) = compose.waitUntil(10_000) { has("run-title") && text("run-title") == name }

    private fun press(job: ButtonJob) {
        val t = StepBarTags.job(job)
        compose.waitUntil(10_000) { has(t) && runCatching { tag(t).assertIsEnabled(); true }.getOrDefault(false) }
        tag(t).performClick()
    }

    private fun draftFile(rowId: String) = File(
        File(ctx.filesDir, "drafts"),
        MessageDigest.getInstance("SHA-256").digest(rowId.toByteArray()).joinToString("") { "%02x".format(it) },
    )

    private fun waitingRow(instanceId: String, stepOid: String): String = runBlocking {
        gw.activeSteps(instanceId).single { it.stepOid == stepOid && it.isUserWaiting }.stepRowId
    }

    @Test
    fun typingSurvivesTheProcessIsDeletedWhenAnsweredAndANewPassStartsEmpty() {
        val run = runBlocking { gw.start(spec, emptyMap()) }
        val row = waitingRow(run.instanceId, "Enter name")
        show()
        compose.runOnIdle { nav.navigate(Routes.run(run.instanceId)) }
        awaitTitle("Enter name")
        compose.waitUntil(10_000) { has("control:q") }
        tag("control:q").performTextInput("half done")
        compose.waitUntil(5_000) { draftFile(row).exists() }
        Thread.sleep(500)

        // Process death: the screen and its view model go, the runtime closes, a new one opens on the same database.
        compose.runOnIdle { nav.popBackStack(Routes.RUNNING, inclusive = false) }
        compose.waitUntil(5_000) { !has("run-title") }
        runtime.close()
        runtime = EngineRuntime(ctx, dbName = dbName)
        gw = RuntimeRunGateway(runtime)
        compose.runOnIdle { gwState = gw }
        assertTrue(draftFile(row).exists())

        compose.runOnIdle { nav.navigate(Routes.run(run.instanceId)) }
        awaitTitle("Enter name")
        compose.waitUntil(10_000) { has("control:q") && fieldText() == "half done" }

        press(ButtonJob.CONTINUE)
        awaitTitle("Again")
        compose.waitUntil(10_000) { !draftFile(row).exists() }

        // No loops back: the same row, a new activation. Nothing typed there is restored.
        press(ButtonJob.NO)
        awaitTitle("Enter name")
        compose.waitUntil(10_000) { has("control:q") }
        assertEquals("", fieldText())
        assertFalse(draftFile(row).exists())
    }

    @Test
    fun aDraftOfAnEarlierActivationIsNotShown() {
        val run = runBlocking { gw.start(spec, emptyMap()) }
        val row = waitingRow(run.instanceId, "Enter name")
        val first = runBlocking { gw.activeSteps(run.instanceId).single { it.stepRowId == row } }
        // What a crash between a submit and its delete would leave: a draft of the row's earlier activation.
        runBlocking { drafts.save(row, (first.startedAt ?: 0L) - 1, mapOf("name" to JsonPrimitive("old pass"))) }
        show()
        compose.runOnIdle { nav.navigate(Routes.run(run.instanceId)) }
        awaitTitle("Enter name")
        compose.waitUntil(10_000) { has("control:q") }
        assertEquals("", fieldText())
    }

    @Test
    fun theSweepDeletesTheDraftOfAStepThatNoLongerWaits() {
        val run = runBlocking { gw.start(spec, emptyMap()) }
        val row = waitingRow(run.instanceId, "Enter name")
        val gone = "gone-row-${UUID.randomUUID()}"
        runBlocking {
            drafts.save(row, 1L, mapOf("name" to JsonPrimitive("x")))
            drafts.save(gone, 1L, mapOf("name" to JsonPrimitive("y")))
            sweepDrafts(gw, drafts, minAgeMs = 0)
        }
        assertTrue(draftFile(row).exists())
        assertFalse(draftFile(gone).exists())
    }
}
