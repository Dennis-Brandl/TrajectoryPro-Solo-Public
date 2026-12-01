package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.run.RunCopy
import com.trajectorypro.solo.run.RuntimeRunGateway
import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.shell.Routes
import com.trajectorypro.solo.shell.runRoute
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A schema 4.0 step (v1 `form_layout_config`, no `form_document`) shows its fields on the run screen: the step
 * Test of Radio Buttons from the 4.0 export of Test Of User Input Elements, which showed only Continue before.
 */
@RunWith(AndroidJUnit4::class)
class LegacyFormRunTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "legacy-form-${UUID.randomUUID()}.db"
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

    /** START -> the 4.0 radio step, as exported -> END. */
    private fun spec(): JsonObject {
        val text = InstrumentationRegistry.getInstrumentation().context.assets.open("legacy/Test_Of_User_Input_Elements_v4.json")
            .bufferedReader().use { it.readText() }
        val v4 = Json.parseToJsonElement(text).jsonObject
        val radio = v4["steps"]!!.jsonArray.map { it.jsonObject }.first { it["local_id"]!!.jsonPrimitive.content == "Test of Radio Buttons" }
        fun step(id: String, type: String) = JsonObject(mapOf(
            "local_id" to JsonPrimitive(id), "oid" to JsonPrimitive(id), "step_type" to JsonPrimitive(type),
            "version" to JsonPrimitive("1.0.0"), "last_modified_date" to JsonPrimitive("2026-01-01"),
        ))
        fun link(a: String, b: String) = JsonObject(mapOf("from_step_id" to JsonPrimitive(a), "to_step_id" to JsonPrimitive(b)))
        val oid = radio["oid"]!!.jsonPrimitive.content
        return JsonObject(mapOf(
            "schemaVersion" to JsonPrimitive("4.0"), "local_id" to JsonPrimitive("Legacy"), "oid" to JsonPrimitive("wf-legacy-form"),
            "version" to JsonPrimitive("1.0.0"), "last_modified_date" to JsonPrimitive("2026-01-01"),
            "steps" to JsonArray(listOf(step("s", "START"), radio, step("e", "END"))),
            "connections" to JsonArray(listOf(link("s", oid), link(oid, "e"))),
        ))
    }

    private fun has(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun aV1RadioStepShowsItsFieldsAndFinishes() {
        val spec = spec()
        val oid = spec["steps"]!!.jsonArray[1].jsonObject["oid"]!!.jsonPrimitive.content
        val run = runBlocking { gw.start(spec, emptyMap()) }
        compose.setContent {
            val n = rememberNavController().also { nav = it }
            NavHost(n, startDestination = Routes.RUNNING) {
                composable(Routes.RUNNING) { Text("Running") }
                composable(Routes.HISTORY_DETAIL) { Text("History") }
                runRoute(n, gw, StubLibrary(), onLeave = { n.popBackStack(Routes.RUNNING, inclusive = false) })
            }
        }
        compose.runOnIdle { nav.navigate(Routes.run(run.instanceId)) }
        // Color Select (6 options), Communication Preference (3), Checkbox Group (3): the converter's ids.
        compose.waitUntil(10_000) { has("option:$oid-v1-1:0") }
        for ((block, n) in listOf(1 to 6, 2 to 3, 3 to 3)) {
            for (i in 0 until n) compose.onNodeWithTag("option:$oid-v1-$block:$i", useUnmergedTree = true).assertExists()
        }
        compose.onNodeWithTag("option:$oid-v1-1:2", useUnmergedTree = true).performClick()
        // No button_bar: the default Continue the converter dropped comes back as the form's own step button.
        val cont = "button:pilot-step-button-3"
        compose.waitUntil(10_000) { has(cont) && runCatching { compose.onNodeWithTag(cont, useUnmergedTree = true).assertIsEnabled(); true }.getOrDefault(false) }
        compose.onNodeWithTag(cont, useUnmergedTree = true).performClick()
        compose.waitUntil(15_000) {
            runCatching {
                compose.onNodeWithTag("run-finished", useUnmergedTree = true).fetchSemanticsNode()
                    .config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") { it.text } == RunCopy.finished("Completed")
            }.getOrDefault(false)
        }
    }
}
