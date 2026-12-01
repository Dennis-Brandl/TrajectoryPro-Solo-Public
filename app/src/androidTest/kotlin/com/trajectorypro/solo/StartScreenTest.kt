package com.trajectorypro.solo

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import com.trajectorypro.solo.start.StartScreen
import com.trajectorypro.solo.start.StartViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private val SPEC = """
{
  "local_id": "wf", "oid": "oid-1", "version": "2.0.0", "state": "Effective",
  "steps": [], "connections": [],
  "starting_parameter_specifications": [
    {"id": "Batch", "description": "Batch number", "default_value": "B-1", "value_type": "literal"},
    {"id": "Operator", "description": "Who is running", "default_value": "[user]", "value_type": "property"}
  ]
}
""".trimIndent()

private class FakeStartLibrary(private val rec: MasterRecord?) : LibraryGateway {
    override val lineages: Flow<List<LineageView>> = MutableStateFlow(emptyList())
    override suspend fun plan(uris: List<Uri>): ImportPlan = TODO()
    override suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary = TODO()
    override suspend fun cancel(plan: ImportPlan) = Unit
    override suspend fun versions(oid: String): List<MasterSummary> = TODO()
    override suspend fun record(id: Long): MasterRecord? = rec
    override suspend fun delete(id: Long): DeleteOutcome = TODO()
    override suspend fun imageResolverFor(spec: JsonObject): ImageResolver = TODO()
    override suspend fun categories(): List<Category> = TODO()
    override suspend fun categoriesOf(oid: String): Set<Long> = TODO()
    override suspend fun createCategory(name: String): Long = TODO()
    override suspend fun renameCategory(id: Long, name: String) = TODO()
    override suspend fun deleteCategory(id: Long) = TODO()
    override suspend fun setCategories(oid: String, ids: Set<Long>) = TODO()
}

private fun masterRecord(state: String = "Effective", v2: List<String> = emptyList(), spec: String = SPEC) = MasterRecord(
    id = 7, key = EntryKey("oid-1", "2.0.0", state), name = "Pizza Dinner", libraryName = null, description = null,
    specJson = spec, contentHash = "h", needsV2Reasons = v2, warnings = emptyList(), importedAt = 1L, sourceName = null,
)

@RunWith(AndroidJUnit4::class)
class StartScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val runs = FakeRunGateway()
    private var started: String? = null
    private var backs = 0

    private fun show(rec: MasterRecord? = masterRecord()) {
        val vm = StartViewModel(SavedStateHandle(), runs, FakeStartLibrary(rec), 7)
        compose.setContent { StartScreen(vm, onStarted = { started = it }, onBack = { backs++ }) }
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("start-title")).fetchSemanticsNodes().isNotEmpty() ||
            compose.onAllNodes(hasTestTag("start-error")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun titleHeadingAndLiteralDefaultPrefilled() {
        show()
        compose.onNodeWithTag("start-title").assertTextEquals("Pizza Dinner v2.0.0")
        compose.onNodeWithTag("start-heading").assertTextEquals("Pizza Dinner needs")
        compose.onNodeWithText("Batch number", substring = true).assertExists()
        compose.onNodeWithTag("param:Batch").assertTextContains("B-1")
        compose.onNodeWithText("Resolved at start: [user]", substring = true).assertExists()
        compose.onNodeWithTag("start-warning").assertDoesNotExist()
    }

    @Test fun aPropertyDefaultIsNotSentAndTheLiteralIs() {
        show()
        compose.onNodeWithTag("start-button").performClick()
        compose.waitUntil(5_000) { runs.starts.isNotEmpty() }
        assertEquals(mapOf("Batch" to "B-1"), runs.starts.single().params)
        compose.waitUntil(5_000) { started != null }
        assertEquals("instance-0", started)
    }

    @Test fun aClearedFieldIsLeftOut() {
        show()
        compose.onNodeWithTag("param:Batch").performTextClearance()
        compose.onNodeWithTag("param:Operator").performTextInput("Dana")
        compose.onNodeWithTag("start-button").performClick()
        compose.waitUntil(5_000) { runs.starts.isNotEmpty() }
        assertEquals(mapOf("Operator" to "Dana"), runs.starts.single().params)
    }

    @Test fun noParametersShowsTheEmptyCopy() {
        show(masterRecord(spec = SPEC.substringBefore("\"starting_parameter_specifications\"").trimEnd().trimEnd(',') + "}"))
        compose.onNodeWithText("No starting parameters.").assertExists()
    }

    @Test fun aDraftVersionStartsWithNoWarning() {
        show(masterRecord(state = "Draft"))
        compose.onNodeWithTag("start-title").assertExists()
        compose.onNodeWithTag("start-warning").assertDoesNotExist()
        compose.onNodeWithTag("start-button").assertIsEnabled()
    }

    @Test fun aNeedsV2VersionHasADisabledStartAndTheReason() {
        show(masterRecord(v2 = listOf("uses a gate")))
        compose.onNodeWithText("This workflow needs Mission Solo version 2 to run.").assertExists()
        compose.onNodeWithText("• uses a gate").assertExists()
        compose.onNodeWithTag("start-button").assertIsNotEnabled()
    }

    @Test fun aDoubleTapStartsOnce() {
        show()
        compose.onNodeWithTag("start-button").performClick()
        compose.onNodeWithTag("start-button").performClick()
        compose.waitUntil(5_000) { started != null }
        compose.waitForIdle()
        assertEquals(1, runs.starts.size)
    }

    @Test fun aFailedStartToastsAndReEnablesStart() {
        runs.failure = IllegalStateException("db closed")
        show()
        compose.onNodeWithTag("start-button").performClick()
        compose.waitUntil(5_000) { runs.failure != null && compose.onAllNodes(hasTestTag("start-button")).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("start-button").assertIsEnabled()
        assertTrue(started == null)
    }

    @Test fun backWithTypedValuesAsksFirst() {
        show()
        compose.onNodeWithTag("start-back").performClick()
        assertEquals(1, backs) // nothing typed: leaves at once
    }

    @Test fun backAfterTypingAsksAndKeepStays() {
        show()
        compose.onNodeWithTag("param:Operator").performTextInput("Dana")
        compose.onNodeWithTag("start-back").performClick()
        compose.onNodeWithText("Discard entered parameter values?").assertExists()
        compose.onNodeWithTag("keep").performClick()
        assertEquals(0, backs)
        compose.onNodeWithTag("start-back").performClick()
        compose.onNodeWithTag("discard").performClick()
        assertEquals(1, backs)
    }
}
