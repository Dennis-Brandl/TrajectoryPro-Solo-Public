package com.trajectorypro.solo

import android.net.Uri
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.ui.ImageResolver
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.importing.Decision
import com.trajectorypro.solo.library.importing.DeleteOutcome
import com.trajectorypro.solo.library.importing.ImportPlan
import com.trajectorypro.solo.library.importing.ImportStatus
import com.trajectorypro.solo.library.importing.ImportSummary
import com.trajectorypro.solo.library.importing.Messages
import com.trajectorypro.solo.library.importing.PlanItem
import com.trajectorypro.solo.library.importing.SummaryItem
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.ui.ImportFlow
import com.trajectorypro.solo.library.ui.ImportSummaryDialog
import com.trajectorypro.solo.library.ui.ImportUiState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private class FakeGateway(
    var plan: ImportPlan = ImportPlan(emptyList()),
    var summary: ImportSummary = ImportSummary(emptyList()),
    val cats: List<Category> = emptyList(),
    val gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
) : LibraryGateway {
    @Volatile var committed: Pair<Set<EntryKey>, Set<Long>>? = null
    @Volatile var cancelled: ImportPlan? = null
    /** The URIs of every plan asked for, in order. */
    val plans = java.util.concurrent.CopyOnWriteArrayList<List<Uri>>()
    override val lineages: Flow<List<LineageView>> = emptyFlow()
    override suspend fun plan(uris: List<Uri>): ImportPlan { plans += uris; gate?.await(); return plan }
    override suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary {
        committed = replace to categories
        return summary
    }
    override suspend fun cancel(plan: ImportPlan) { cancelled = plan }
    override suspend fun versions(oid: String): List<com.trajectorypro.solo.library.store.MasterSummary> = TODO()
    override suspend fun record(id: Long): com.trajectorypro.solo.library.store.MasterRecord? = TODO()
    override suspend fun delete(id: Long): DeleteOutcome = TODO()
    override suspend fun imageResolverFor(spec: JsonObject): ImageResolver = TODO()
    override suspend fun categories() = cats
    override suspend fun categoriesOf(oid: String): Set<Long> = TODO()
    override suspend fun createCategory(name: String): Long = TODO()
    override suspend fun renameCategory(id: Long, name: String) = TODO()
    override suspend fun deleteCategory(id: Long) = TODO()
    override suspend fun setCategories(oid: String, ids: Set<Long>) = TODO()
}

private fun item(name: String, oid: String, decision: Decision, v2: List<String> = emptyList()) = PlanItem(
    file = "$name.WFmasterX", fileIndex = 0, workflowName = name,
    key = EntryKey(oid, "1.0.0", "Draft"), decision = decision, workflow = null, specJson = null,
    contentHash = null, needsV2Reasons = v2, warnings = emptyList(),
)

@RunWith(AndroidJUnit4::class)
class ImportFlowTest {
    @get:Rule val compose = createComposeRule()

    private val blocked = item("Bravo", "b", Decision.ReplaceOffered(2))
    private val free = item("Charlie", "c", Decision.ReplaceOffered(0))
    private val fresh = item("Alpha", "a", Decision.New)

    private fun show(gw: FakeGateway): ImportFlow {
        val flow = ImportFlow(gw)
        compose.setContent { ImportSummaryDialog(flow) }
        compose.runOnUiThread { flow.start(listOf(Uri.parse("content://x/1"))) }
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Review }
        return flow
    }

    private fun ComposeContentTestRule.count(tag: String) = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size

    @Test fun reviewDisablesReplaceForALiveRunItemAndShowsTheBlockedCopy() {
        show(FakeGateway(ImportPlan(listOf(fresh, blocked, free))))
        compose.waitUntil(5_000) { compose.count("replace:b") == 1 }
        compose.onNodeWithTag("replace:b").assertIsNotEnabled()
        compose.onNodeWithTag("replace:c").assertIsEnabled()
        compose.onNodeWithText(Messages.replaceBlocked(2)).assertExists()
    }

    @Test fun confirmPassesExactlyTheCheckedKeysAndChosenCategories() {
        val gw = FakeGateway(ImportPlan(listOf(fresh, blocked, free)), cats = listOf(Category(1, "Dinner"), Category(2, "Lab")))
        val flow = show(gw)
        compose.waitUntil(5_000) { compose.count("replace:c") == 1 }
        compose.onNodeWithTag("replace:c").performClick()
        compose.onNodeWithTag("category:2").performClick()
        compose.onNodeWithText("Import").performClick()
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Done }
        assertEquals(setOf(EntryKey("c", "1.0.0", "Draft")) to setOf(2L), gw.committed)
    }

    private fun uri(n: Int) = Uri.parse("content://x/$n")

    @Test fun aFileOpenedWhileReadingIsQueuedAndImportedOnceTheFirstImportCloses() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gw = FakeGateway(ImportPlan(listOf(fresh)), gate = gate)
        val flow = ImportFlow(gw)
        compose.runOnUiThread { flow.start(listOf(uri(1))) }
        assertTrue(flow.state.value is ImportUiState.Reading)
        compose.runOnUiThread { flow.start(listOf(uri(2))) }
        assertEquals("The file will be imported when this import finishes.", flow.notice.value)
        assertEquals(ImportFlow.QUEUED, flow.notice.value)
        compose.runOnUiThread { flow.noticeShown() }
        gate.complete(Unit)
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Review }
        assertEquals("the queued file waits while the first is in Review", listOf(listOf(uri(1))), gw.plans.toList())
        compose.runOnUiThread { flow.dismiss() }
        compose.waitUntil(5_000) { gw.plans.size == 2 && flow.state.value is ImportUiState.Review }
        assertEquals(listOf(listOf(uri(1)), listOf(uri(2))), gw.plans.toList())
    }

    @Test fun filesQueuedTwiceAreImportedOnceInArrivalOrder() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gw = FakeGateway(ImportPlan(listOf(fresh)), gate = gate)
        val flow = ImportFlow(gw)
        compose.runOnUiThread { flow.start(listOf(uri(1))) }
        compose.runOnUiThread { flow.start(listOf(uri(2))); flow.start(listOf(uri(3), uri(2))) }
        gate.complete(Unit)
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Review }
        compose.runOnUiThread { flow.dismiss() }
        compose.waitUntil(5_000) { gw.plans.size == 2 }
        assertEquals(listOf(uri(2), uri(3)), gw.plans[1])
    }

    @Test fun aQueuedFileWaitsThroughCommitAndStartsWhenDoneIsClosed() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gw = FakeGateway(ImportPlan(listOf(fresh)), gate = gate)
        val flow = ImportFlow(gw)
        compose.runOnUiThread { flow.start(listOf(uri(1))) }
        compose.runOnUiThread { flow.start(listOf(uri(2))) }
        gate.complete(Unit)
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Review }
        compose.runOnUiThread { flow.confirm(emptySet(), emptySet()) }
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Done }
        assertEquals(1, gw.plans.size)
        compose.runOnUiThread { flow.dismiss() }
        compose.waitUntil(5_000) { gw.plans.size == 2 }
        assertEquals(listOf(uri(2)), gw.plans[1])
    }

    @Test fun reopeningTheFileBeingImportedDoesNotQueueItAgain() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gw = FakeGateway(ImportPlan(listOf(fresh)), gate = gate)
        val flow = ImportFlow(gw)
        compose.runOnUiThread { flow.start(listOf(uri(1))) }
        compose.runOnUiThread { flow.start(listOf(uri(1))) }
        assertNull("no notice for the file already being read", flow.notice.value)
        gate.complete(Unit)
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Review }
        compose.runOnUiThread { flow.start(listOf(uri(1))) }
        assertTrue("the same file in Review keeps the review", flow.state.value is ImportUiState.Review)
        assertNull("its plan is not discarded", gw.cancelled)
        compose.runOnUiThread { flow.dismiss() }
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Idle }
        assertEquals("nothing was queued", listOf(listOf(uri(1))), gw.plans.toList())
    }

    @Test fun aPickDuringReviewIsPlannedAfterTheFilesAlreadyQueued() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gw = FakeGateway(ImportPlan(listOf(fresh)), gate = gate)
        val flow = ImportFlow(gw)
        compose.runOnUiThread { flow.start(listOf(uri(1))) }
        compose.runOnUiThread { flow.start(listOf(uri(2))) }
        gate.complete(Unit)
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Review }
        compose.runOnUiThread { flow.start(listOf(uri(3))) }
        compose.waitUntil(5_000) { gw.plans.size == 2 && flow.state.value is ImportUiState.Review }
        assertEquals(listOf(uri(2), uri(3)), gw.plans[1])
        compose.runOnUiThread { flow.dismiss() }
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Idle }
        assertEquals("the queue was used up", 2, gw.plans.size)
    }

    @Test fun queuedFilesLeftWhenTheFlowIsClearedAreReported() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gw = FakeGateway(ImportPlan(listOf(fresh)), gate = gate)
        var dropped = -1
        val store = androidx.lifecycle.ViewModelStore()
        val factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = ImportFlow(gw) { dropped = it } as T
        }
        val flow = androidx.lifecycle.ViewModelProvider(store, factory)[ImportFlow::class.java]
        compose.runOnUiThread { flow.start(listOf(uri(1))); flow.start(listOf(uri(2), uri(3))) }
        compose.runOnUiThread { store.clear() }
        gate.complete(Unit)
        assertEquals(2, dropped)
        assertEquals("1 queued file was not imported. Open it again.", ImportFlow.queueDroppedText(1))
    }

    @Test fun theDialogShowsTheNoticeAsAToastAndClearsIt() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val flow = ImportFlow(FakeGateway(ImportPlan(listOf(fresh)), gate = gate))
        compose.setContent { ImportSummaryDialog(flow) }
        compose.runOnUiThread { flow.start(listOf(Uri.parse("content://x/1"))) }
        var raised: String? = null
        compose.runOnUiThread { flow.start(listOf(Uri.parse("content://x/2"))); raised = flow.notice.value }
        assertEquals(ImportFlow.QUEUED, raised)
        compose.waitUntil(5_000) { flow.notice.value == null } // shown (as a toast) and consumed
        gate.complete(Unit)
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Review }
    }

    @Test fun dismissInReviewDiscardsThePlan() {
        val gw = FakeGateway(ImportPlan(listOf(fresh)))
        val flow = show(gw)
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) { gw.cancelled != null }
        assertTrue(flow.state.value is ImportUiState.Idle)
    }

    @Test fun doneShowsNeedsV2AndItsReasonsUnderDetails() {
        val summary = ImportSummary(listOf(
            SummaryItem("Alpha", null, ImportStatus.LOADED, null, listOf("uses action packages"), emptyList(), emptyList(), emptyList()),
        ))
        val flow = show(FakeGateway(ImportPlan(listOf(fresh)), summary))
        compose.onNodeWithText("Import").performClick()
        compose.waitUntil(5_000) { flow.state.value is ImportUiState.Done }
        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithText(Messages.NEEDS_V2_BADGE).assertExists()
        compose.onNodeWithText("uses action packages").assertExists()
    }
}
