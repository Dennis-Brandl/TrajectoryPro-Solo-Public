package com.trajectorypro.solo

import android.net.Uri
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.ui.ImageResolver
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.importing.DeleteOutcome
import com.trajectorypro.solo.library.importing.ImportPlan
import com.trajectorypro.solo.library.importing.ImportSummary
import com.trajectorypro.solo.library.importing.Messages
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.library.store.MasterSummary
import com.trajectorypro.solo.library.store.checkCategoryName
import com.trajectorypro.solo.library.ui.ImportFlow
import com.trajectorypro.solo.library.ui.LibraryScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private fun record(id: Long, oid: String, name: String, version: String = "1.0.0", state: String = "Effective", libraryName: String? = null, v2: List<String> = emptyList()) =
    MasterSummary(
        id = id, key = EntryKey(oid, version, state), name = name, libraryName = libraryName, description = null,
        needsV2Reasons = v2, warnings = emptyList(), importedAt = 1_700_000_000_000L + id, sourceName = null,
    )

internal class FakeLibrary(
    initial: List<LineageView>,
    cats: List<Category> = emptyList(),
    val deleteOutcome: DeleteOutcome = DeleteOutcome.Deleted,
    val deleteError: Exception? = null,
    val categoriesError: Exception? = null,
) : LibraryGateway {
    private val cats = cats.toMutableList()
    val deleted = mutableListOf<Long>()
    override val lineages = MutableStateFlow(initial)
    override suspend fun plan(uris: List<Uri>): ImportPlan = TODO()
    override suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary = TODO()
    override suspend fun cancel(plan: ImportPlan) = Unit
    override suspend fun record(id: Long): MasterRecord? = null
    override suspend fun versions(oid: String): List<MasterSummary> =
        lineages.value.filter { it.oid == oid }.map { listOf(it.defaultVersion, record(900, oid, it.defaultVersion.name, "0.9.0", "Draft")) }.flatten()
    override suspend fun delete(id: Long): DeleteOutcome { deleted += id; deleteError?.let { throw it }; return deleteOutcome }
    override suspend fun imageResolverFor(spec: JsonObject): ImageResolver = TODO()
    override suspend fun categories(): List<Category> { categoriesError?.let { throw it }; return cats.toList() }
    override suspend fun categoriesOf(oid: String): Set<Long> = lineages.value.first { it.oid == oid }.categories.map { it.id }.toSet()
    override suspend fun createCategory(name: String): Long {
        val t = checkCategoryName(name, cats.map { it.name })
        val id = (cats.maxOfOrNull { it.id } ?: 0) + 1
        cats += Category(id, t)
        return id
    }
    override suspend fun renameCategory(id: Long, name: String) {
        val t = checkCategoryName(name, cats.filter { it.id != id }.map { it.name })
        cats.replaceAll { if (it.id == id) Category(id, t) else it }
    }
    override suspend fun deleteCategory(id: Long) { cats.removeAll { it.id == id } }
    override suspend fun setCategories(oid: String, ids: Set<Long>) = Unit
}

@RunWith(AndroidJUnit4::class)
class LibraryScreenTest {
    @get:Rule val compose = createComposeRule()

    private val dinner = Category(1, "Dinner")
    private val creme = LineageView("cb", record(1, "cb", "Crème Brûlée", libraryName = "Desserts"), 0, emptyList())
    private val pizza = LineageView("pd", record(2, "pd", "Pizza Dinner", state = "Draft", v2 = listOf("uses a gate")), 1, listOf(dinner))
    private val soup = LineageView("so", record(3, "so", "Soup"), 0, emptyList())

    private fun show(gw: LibraryGateway) {
        compose.setContent { LibraryScreen(gw, ImportFlow(gw)) }
    }

    private fun rows() = listOf("cb", "pd", "so").filter {
        compose.onAllNodes(androidx.compose.ui.test.hasTestTag("row:$it")).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun emptyLibraryShowsTheImportHint() {
        show(FakeLibrary(emptyList()))
        compose.onNodeWithText("No workflows yet. Import a .WFmasterX, .WFmaster or .WFlibX file.").assertExists()
    }

    @Test fun searchIsAccentInsensitive() {
        show(FakeLibrary(listOf(creme, pizza, soup), listOf(dinner)))
        compose.onNodeWithTag("search").performTextInput("creme brulee")
        compose.waitForIdle()
        assertEquals(listOf("cb"), rows())
        compose.onNodeWithText("Crème Brûlée").assertExists()
    }

    @Test fun categoryChipFiltersAndUncategorizedShowsLineagesWithNone() {
        show(FakeLibrary(listOf(creme, pizza, soup), listOf(dinner)))
        compose.onNodeWithTag("chip:1").performClick()
        compose.waitForIdle()
        assertEquals(listOf("pd"), rows())
        compose.onNodeWithTag("chip:uncategorized").performClick()
        compose.waitForIdle()
        assertEquals(listOf("cb", "so"), rows())
        compose.onNodeWithTag("chip:all").performClick()
        compose.waitForIdle()
        assertEquals(listOf("cb", "pd", "so"), rows())
    }

    @Test fun rowsShowBadgesAndTheOtherVersionsCount() {
        show(FakeLibrary(listOf(creme, pizza, soup), listOf(dinner)))
        compose.onNodeWithText("Draft").assertExists()
        compose.onNodeWithText(Messages.NEEDS_V2_BADGE).assertExists()
        compose.onNodeWithText("+1 versions").assertExists()
        compose.onNodeWithText("Desserts · v1.0.0").assertExists()
        // Effective lineages carry no state badge.
        assertEquals(0, compose.onAllNodesWithText("Effective").fetchSemanticsNodes().size)
    }

    @Test fun detailDeleteWithLiveRunsShowsTheBlockedCopy() {
        val gw = FakeLibrary(listOf(pizza), listOf(dinner), DeleteOutcome.Refused(Messages.DELETE_BLOCKED))
        show(gw)
        compose.onNodeWithTag("row:pd").performClick()
        compose.onNodeWithTag("detail-name").assertExists()
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag("delete-version:2")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("delete-version:2").performClick()
        compose.onNodeWithTag("confirm-delete").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(Messages.DELETE_BLOCKED)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(2L), gw.deleted)
    }

    @Test fun aDeleteThatThrowsShowsCouldNotSaveAndTheAppKeepsRunning() {
        val gw = FakeLibrary(listOf(pizza), listOf(dinner), deleteError = java.io.IOException("disk full"))
        show(gw)
        compose.onNodeWithTag("row:pd").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag("delete-version:2")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("delete-version:2").performClick()
        compose.onNodeWithTag("confirm-delete").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Could not save. Try again.")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(2L), gw.deleted)
        compose.onNodeWithText("OK").performClick()
        compose.onNodeWithTag("detail-name").assertExists() // still on the detail, nothing crashed
    }

    @Test fun categoriesThatFailToLoadShowCouldNotLoadTheLibrary() {
        show(FakeLibrary(listOf(pizza), categoriesError = IllegalStateException("db closed")))
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Could not load the library.")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("row:pd").assertExists()
    }

    @Test fun renamingACategoryToAnExistingNameShowsTheInlineError() {
        show(FakeLibrary(listOf(pizza), listOf(dinner, Category(2, "Lunch"))))
        compose.onNodeWithTag("overflow").performClick()
        compose.onNodeWithText("Categories").performClick()
        compose.onNodeWithTag("rename:2").performClick()
        compose.onNodeWithTag("category-name").performTextReplacement("dinner")
        compose.onNodeWithTag("category-confirm").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("A category with that name already exists.")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun reservedNameShowsChooseADifferentNameAndEmptyDisablesConfirm() {
        show(FakeLibrary(listOf(pizza), listOf(dinner)))
        compose.onNodeWithTag("overflow").performClick()
        compose.onNodeWithText("Categories").performClick()
        compose.onNodeWithTag("new-category").performClick()
        compose.onNodeWithTag("category-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("category-name").performTextInput("Uncategorized")
        compose.onNodeWithTag("category-confirm").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Choose a different name.")).fetchSemanticsNodes().isNotEmpty() }
    }
}
