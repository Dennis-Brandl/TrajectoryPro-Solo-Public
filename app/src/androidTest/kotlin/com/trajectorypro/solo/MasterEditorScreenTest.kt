package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.MasterSummary
import com.trajectorypro.solo.library.ui.ImportFlow
import com.trajectorypro.solo.library.ui.LibraryScreen
import com.trajectorypro.solo.schedule.ui.MasterEditorScreen
import com.trajectorypro.solo.schedule.ui.MasterEditorViewModel
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.ScheduleItemInput
import com.trajectorypro.solo.scheduling.definition.ValueSource
import com.trajectorypro.solo.scheduling.definition.WorkflowRef
import com.trajectorypro.solo.scheduling.masters.MasterScheduleView
import com.trajectorypro.solo.scheduling.ports.CatalogParam
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.recurrence.RecurrenceParse
import com.trajectorypro.solo.scheduling.recurrence.parseRecurrence
import com.trajectorypro.solo.scheduling.recurrence.toJson
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private val UTC: ZoneId = ZoneId.of("UTC")
private val NOW = Instant.parse("2026-11-08T12:00:00Z").toEpochMilli() // a Sunday

private fun option(oid: String, name: String, params: List<CatalogParam>, outputs: List<String> = emptyList(), needsV2: Boolean = false) =
    CatalogWorkflow(1, oid, name, "1.0.0", "Effective", JsonObject(emptyMap()), needsV2, params, outputs)

private val OPTIONS = listOf(
    option("gate", "Gate Check", emptyList(), needsV2 = true),
    option("lab", "Lab Test", listOf(CatalogParam("BatchId", "", false), CatalogParam("Sample", "S1", false))),
    option("mix", "Mix Batch", listOf(CatalogParam("BatchId", "B-1", false), CatalogParam("Operator", "", true)), listOf("Yield", "Grade")),
)

private val DAILY = (parseRecurrence(Json.parseToJsonElement(
    """{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""",
)) as RecurrenceParse.Ok).value

private val MIX = WorkflowRef("mix", "Mix Batch", null)
private val LAB = WorkflowRef("lab", "Lab Test", null)
private fun item(w: WorkflowRef, triggerOn: List<String>? = null, chain: List<ScheduleItemInput> = emptyList()) =
    ScheduleItemInput(w, triggerOn, emptyMap(), chain)

private fun master(items: List<ScheduleItemInput> = listOf(item(MIX)), revision: Int = 1) =
    MasterScheduleView("m1", ScheduleDefinition("Day Production", null, DAILY, items), revision, 0L, 0L)

/**
 * The phone Master Schedule editor (Commander's `MasterScheduleEditor`, reflowed to one column): the recurrence
 * form and its live preview, the start list and chains, value sources, saving with a change reason, the Enable
 * dialog, and Schedule from a library workflow.
 */
@RunWith(AndroidJUnit4::class)
class MasterEditorScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val schedules = FakeScheduleGateway(UTC).apply { options = OPTIONS }
    private var done = 0

    private fun show(masterId: String?, workflowOid: String? = null) {
        compose.setContent {
            val vm: MasterEditorViewModel = viewModel(factory = MasterEditorViewModel.Factory(schedules, masterId, workflowOid, clock = { NOW }))
            MasterEditorScreen(vm, onBack = { done++ }, onDone = { done++ })
        }
    }

    private fun tag(t: String): SemanticsNodeInteraction = compose.onNodeWithTag(t, useUnmergedTree = true)
    /** A button's text sits on its child: read it from the merged tree. */
    private fun button(t: String) = compose.onNodeWithTag(t)
    private fun exists(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(t: String) = compose.waitUntil(5_000) { exists(t) }
    private fun click(t: String) { compose.onNodeWithTag(t).performScrollTo().performClick() }
    private fun set(t: String, text: String) { compose.onNodeWithTag(t).performScrollTo().performTextReplacement(text) }
    private fun addTime(t: String) { set("times-new", t); click("times-add") }
    /** Save sits in the top bar, outside the scrolling column. */
    private fun save() = compose.onNodeWithTag("editor-save").performClick()

    /** The item cards' keys, in tree order (a parent before its chain). */
    private fun keys(): List<String> = compose.onAllNodes(
        SemanticsMatcher("an item card") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("item:") == true },
    ).fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag].removePrefix("item:") }

    private fun waitForItems(n: Int) = compose.waitUntil(5_000) { keys().size == n }

    private fun saveWithReason(reason: String = "Line change") {
        save()
        waitFor("change-reason")
        tag("change-reason").performTextInput(reason)
        compose.onNodeWithTag("change-reason-confirm").performClick()
        compose.waitUntil(5_000) { schedules.saves.isNotEmpty() }
    }

    private fun weekdayShifts() {
        click("daily-weekdays")
        addTime("22:00")
        addTime("14:00")
        set("range-start", "2026-11-09")
    }

    @Test fun aWeekdayShiftScheduleSavesTheReferenceJson() {
        show(null, workflowOid = "mix")
        waitForItems(1)
        set("editor-name", "Shifts")
        weekdayShifts()
        save()
        compose.waitUntil(5_000) { schedules.saves.isNotEmpty() }
        val saved = schedules.saves.single()
        assertEquals(
            """{"type":"daily","weekdaysOnly":true,"times":["06:00","14:00","22:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""",
            saved.def.recurrence.toJson().toString(),
        )
        assertNull("a new Master records its initial version", saved.id)
        assertNull(saved.reason)
        assertEquals("Shifts", saved.def.name)
        assertEquals(MIX, saved.def.items.single().workflow)
        compose.waitUntil(5_000) { done == 1 }
    }

    /** Final review minor: Save with an emptied number field saves the stored number (Save clears focus first, so the field shows it). */
    @Test fun anEmptiedNumberFieldShowsWhatSaveSaves() {
        show(null, workflowOid = "mix")
        waitForItems(1)
        set("editor-name", "Every 3 hours")
        click("pattern:interval"); set("interval-every", "3"); click("interval-unit:hours")
        set("interval-start-date", "2026-11-09"); set("interval-start-time", "06:00")
        click("interval-every")
        set("interval-every", "")
        save()
        compose.waitUntil(5_000) { schedules.saves.isNotEmpty() }
        assertEquals(
            """{"type":"interval","every":3,"unit":"hours","startAt":"2026-11-09T06:00"}""",
            schedules.saves.single().def.recurrence.toJson().toString(),
        )
    }

    @Test fun thePreviewShowsTheNextFiveStarts() {
        show(null)
        waitFor("editor-name")
        weekdayShifts()
        compose.onNodeWithTag("preview").performScrollTo()
        tag("preview-heading").assertTextEquals("Next starts")
        val expected = listOf("Mon Nov 9, 06:00", "Mon Nov 9, 14:00", "Mon Nov 9, 22:00", "Tue Nov 10, 06:00", "Tue Nov 10, 14:00")
        expected.forEachIndexed { i, t -> tag("preview-start:$i").assertTextEquals(t) }
        assertTrue(!exists("preview-start:5"))
    }

    @Test fun chainedItemsDefaultToCompletedOnly() {
        schedules.masters = listOf(master())
        show("m1")
        waitForItems(1)
        val parent = keys()[0]
        click("add-chain:$parent")
        waitForItems(2)
        val child = keys()[1]
        button("ending:$child:completed").assertIsOn().assertIsNotEnabled()
        for (e in listOf("stopped", "aborted", "errored")) button("ending:$child:$e").assertIsOff()
        click("ending:$child:errored")
        click("ending:$child:completed")
        button("ending:$child:completed").assertIsOff()
        button("ending:$child:errored").assertIsOn().assertIsNotEnabled()
        click("ending:$child:completed")
        // Choose its workflow, then save: the body nests it with both endings.
        click("item-workflow:$child")
        waitFor("workflow-option:lab")
        compose.onNodeWithTag("workflow-option:lab").performClick()
        compose.waitUntil(5_000) { !exists("workflow-option:lab") }
        saveWithReason()
        val chain = schedules.saves.single().def.items[0].chain
        assertEquals(listOf(ScheduleItemInput(LAB, listOf("errored", "completed"), mapOf("Sample" to ValueSource.Fixed("S1")), emptyList())), chain)
    }

    // ── Plan 8: pinning a stored version ──

    @Test fun theVersionMenuListsEveryStoredVersionAndAPinSavesWithItsOwnParameters() {
        val legacy = CatalogWorkflow(2, "mix", "Mix Batch", "0.9.0", "Approved", JsonObject(emptyMap()), false, listOf(CatalogParam("Legacy", "L", false)), emptyList())
        val retired = CatalogWorkflow(3, "mix", "Mix Batch", "0.5.0", "Obsolete", JsonObject(emptyMap()), false, emptyList(), emptyList())
        schedules.versions["mix"] = listOf(retired, legacy, OPTIONS[2])
        schedules.masters = listOf(master())
        show("m1")
        waitForItems(1)
        val k = keys().single()
        click("item-version:$k")
        waitFor("item-version:$k:option:0.5.0")
        compose.onNodeWithTag("item-version:$k:option:1.0.0").assertTextEquals("1.0.0 (Effective)")
        compose.onNodeWithTag("item-version:$k:option:0.5.0").assertIsNotEnabled()
        compose.onNodeWithTag("item-version:$k:option:0.9.0").performClick()
        // The pinned version's own parameter is offered; the newest version's are not.
        waitFor("param:$k:Legacy")
        assertTrue(!exists("param:$k:Operator"))
        saveWithReason()
        val saved = schedules.saves.single().def.items.single()
        assertEquals(WorkflowRef("mix", "Mix Batch", "0.9.0"), saved.workflow)
    }

    @Test fun aPinnedVersionNoLongerStoredIsWarnedAbout() {
        schedules.masters = listOf(master(listOf(item(WorkflowRef("mix", "Mix Batch", "7.0.0")))))
        show("m1")
        waitForItems(1)
        val k = keys().single()
        waitFor("item-warning:$k:0")
        tag("item-warning:$k:0").assertTextEquals("Version 7.0.0 of \"Mix Batch\" was not found. Enable will refuse it until it is added again.")
        button("item-version:$k").assertTextContains("7.0.0 (not found)", substring = true)
    }

    @Test fun aTriggerSourceIsOfferedOnlyOnChainedItems() {
        schedules.masters = listOf(master(listOf(item(MIX, chain = listOf(item(LAB, listOf("completed")))))))
        show("m1")
        waitForItems(2)
        val (start, chained) = keys()
        click("param-source:$start:BatchId")
        waitFor("param-source:$start:BatchId:option:value")
        assertTrue("no triggering run on a start-list item", !exists("param-source:$start:BatchId:option:trigger"))
        for (k in listOf("occurrence.date", "occurrence.datetime", "occurrence.number", "template")) {
            assertTrue(k, exists("param-source:$start:BatchId:option:$k"))
        }
        compose.onNodeWithTag("param-source:$start:BatchId:option:value").performClick()

        click("param-source:$chained:BatchId")
        waitFor("param-source:$chained:BatchId:option:trigger")
        compose.onNodeWithTag("param-source:$chained:BatchId:option:trigger").performClick()
        click("param-trigger:$chained:BatchId")
        for (v in listOf("trigger.input:BatchId", "trigger.input:Operator", "trigger.output:Yield", "trigger.output:Grade")) {
            waitFor("param-trigger:$chained:BatchId:option:$v")
        }
        compose.onNodeWithTag("param-trigger:$chained:BatchId:option:trigger.output:Yield").performClick()
        set("param-fallback:$chained:BatchId", "none")
        saveWithReason()
        assertEquals(
            mapOf("BatchId" to ValueSource.Trigger(output = true, name = "Yield", fallback = "none")),
            schedules.saves.single().def.items[0].chain[0].params,
        )
    }

    @Test fun theNinthLevelCannotBeAdded() {
        var deepest = item(LAB, listOf("completed"))
        repeat(6) { deepest = item(LAB, listOf("completed"), chain = listOf(deepest)) }
        schedules.masters = listOf(master(listOf(item(MIX, chain = listOf(deepest)))))
        show("m1")
        waitForItems(8)
        val k = keys()
        button("add-chain:${k[6]}").assertIsEnabled()
        button("add-chain:${k[7]}").assertIsNotEnabled()
        tag("add-chain-limit:${k[7]}").assertTextEquals("chains go at most 8 levels deep")
    }

    @Test fun savingAnExistingMasterAsksForAReason() {
        schedules.masters = listOf(master(revision = 3))
        show("m1")
        waitForItems(1)
        tag("editor-version").assertTextEquals("Version 3. Saving a change makes version 4.")
        button("editor-save").assertIsNotEnabled()
        set("editor-name", "Day Production B")
        save()
        waitFor("change-reason")
        assertTrue(schedules.saves.isEmpty())
        button("change-reason-confirm").assertIsNotEnabled().assertTextContains("Save version 4")
        tag("change-reason").performTextInput("  New line speed  ")
        compose.onNodeWithTag("change-reason-confirm").performClick()
        compose.waitUntil(5_000) { schedules.saves.isNotEmpty() }
        val saved = schedules.saves.single()
        assertEquals("m1", saved.id)
        assertEquals("New line speed", saved.reason)
        assertEquals("Day Production B", saved.def.name)
    }

    /** R16: Android kills the app in the background; the editor comes back over the same SavedStateHandle. */
    @Test fun anUnsavedEditSurvivesRecreation() {
        schedules.masters = listOf(master(revision = 3))
        val handle = SavedStateHandle()
        var generation by mutableStateOf(0)
        compose.setContent {
            androidx.compose.runtime.key(generation) {
                val vm = remember { MasterEditorViewModel(handle, schedules, "m1", null, clock = { NOW }) }
                MasterEditorScreen(vm, onBack = { done++ }, onDone = { done++ })
            }
        }
        waitForItems(1)
        set("editor-name", "Day Production B")
        click("daily-weekdays")
        compose.runOnIdle { generation++ } // a new ViewModel: only the handle carries over
        compose.waitForIdle()
        waitForItems(1)
        compose.onNodeWithTag("editor-name").assertTextContains("Day Production B")
        compose.onNodeWithTag("daily-weekdays").assertIsSelected()
        button("editor-save").assertIsEnabled()
        // The restored edit is still unsaved: leaving asks first.
        compose.onNodeWithTag("schedule-back").performClick()
        waitFor("discard-dialog")
        assertEquals(0, done)
    }

    @Test fun anUntouchedEditorIsNotRestoredAsAnEdit() {
        schedules.masters = listOf(master())
        val handle = SavedStateHandle()
        var generation by mutableStateOf(0)
        compose.setContent {
            androidx.compose.runtime.key(generation) {
                val vm = remember { MasterEditorViewModel(handle, schedules, "m1", null, clock = { NOW }) }
                MasterEditorScreen(vm, onBack = { done++ }, onDone = { done++ })
            }
        }
        waitForItems(1)
        compose.runOnIdle { generation++ }
        compose.waitForIdle()
        waitForItems(1)
        button("editor-save").assertIsNotEnabled()
        compose.onNodeWithTag("schedule-back").performClick()
        compose.waitUntil(5_000) { done == 1 }
    }

    @Test fun backToEditingSendsNothing() {
        schedules.masters = listOf(master(revision = 3))
        show("m1")
        waitForItems(1)
        set("editor-name", "Day Production B")
        save()
        waitFor("change-reason")
        compose.onNodeWithTag("change-reason-back").performClick()
        compose.waitUntil(5_000) { !exists("change-reason") }
        assertTrue(schedules.saves.isEmpty())
    }

    @Test fun scheduleFromALibraryWorkflowPrefillsTheFirstItem() {
        val summary = MasterSummary(
            id = 7, key = EntryKey("mix", "1.0.0", "Effective"), name = "Mix Batch", libraryName = null, description = null,
            needsV2Reasons = emptyList(), warnings = emptyList(), importedAt = 1_700_000_000_000L, sourceName = null,
        )
        val library = FakeLibrary(listOf(LineageView("mix", summary, 0, emptyList())))
        compose.setContent {
            var scheduling by remember { mutableStateOf<String?>(null) }
            val oid = scheduling
            if (oid == null) {
                LibraryScreen(library, remember { ImportFlow(library) }, onSchedule = { scheduling = it })
            } else {
                val vm: MasterEditorViewModel = viewModel(factory = MasterEditorViewModel.Factory(schedules, null, oid, clock = { NOW }))
                MasterEditorScreen(vm, onBack = {}, onDone = {})
            }
        }
        compose.onNodeWithTag("row:mix").performClick()
        waitFor("library-schedule")
        compose.onNodeWithTag("library-schedule").performScrollTo().performClick()
        waitForItems(1)
        val k = keys().single()
        button("item-workflow:$k").assertTextContains("Mix Batch")
        compose.onNodeWithTag("param-value:$k:BatchId").performScrollTo().assertTextContains("B-1")
    }

    @Test fun definitionProblemsShowInlineAtTheirPath() {
        show(null)
        waitFor("editor-name")
        click("add-item")
        waitForItems(1)
        save()
        waitFor("editor-problems")
        tag("problem:name").assertTextEquals("a schedule needs a name")
        tag("problem:items[0].workflow").assertTextEquals("workflow needs a name")
        tag("editor-problem:0").assertTextEquals("Name: a schedule needs a name")
        assertTrue(schedules.saves.isEmpty())
    }

    @Test fun aNeedsV2WorkflowIsShownButCannotBeChosen() {
        show(null)
        waitFor("editor-name")
        click("add-item")
        waitForItems(1)
        click("item-workflow:${keys()[0]}")
        waitFor("workflow-option:gate")
        button("workflow-option:gate").assertIsNotEnabled()
        tag("workflow-needs-v2:gate").assertTextEquals("\"Gate Check\" needs Mission Solo version 2.")
        button("workflow-option:mix").assertIsEnabled()
    }

    @Test fun enableFromTheEditorReusesTheEnableDialog() {
        schedules.masters = listOf(master())
        show("m1")
        waitForItems(1)
        compose.onNodeWithTag("editor-enable").assertTextEquals("Enable Schedule") // nothing to save
        click("editor-enable")
        waitFor("enable-dialog")
        compose.waitUntil(5_000) { schedules.previewCalls.isNotEmpty() }
        compose.onNodeWithTag("enable-confirm").performClick()
        compose.waitUntil(5_000) { schedules.enables.isNotEmpty() }
        assertEquals(listOf("m1"), schedules.enables.toList())
        compose.waitUntil(5_000) { done == 1 }
    }

    /** Reference e40f542b: Save and Enable asks why, saves, then enables what was saved; the reason goes with a replace. */
    @Test fun saveAndEnableSavesWithTheReasonThenEnables() {
        schedules.masters = listOf(master(revision = 3))
        show("m1")
        waitForItems(1)
        set("editor-name", "Day Production B")
        compose.onNodeWithTag("editor-enable").assertTextEquals("Save and Enable")
        click("editor-enable")
        waitFor("change-reason")
        tag("change-reason").performTextInput("New time")
        compose.onNodeWithTag("change-reason-confirm").performClick()
        compose.waitUntil(5_000) { schedules.saves.isNotEmpty() }
        assertEquals("New time", schedules.saves.single().reason)
        waitFor("enable-dialog")
        assertEquals(0, done)
        compose.waitUntil(5_000) { schedules.previewCalls.isNotEmpty() }
        compose.onNodeWithTag("enable-confirm").performClick()
        compose.waitUntil(5_000) { schedules.enables.isNotEmpty() }
        assertEquals(listOf("m1"), schedules.enables.toList())
        compose.waitUntil(5_000) { done == 1 }
    }

    @Test fun saveAndEnableThenCancelKeepsTheSave() {
        schedules.masters = listOf(master(revision = 3))
        show("m1")
        waitForItems(1)
        set("editor-name", "Day Production B")
        click("editor-enable")
        waitFor("change-reason")
        tag("change-reason").performTextInput("New time")
        compose.onNodeWithTag("change-reason-confirm").performClick()
        waitFor("enable-dialog")
        compose.onNodeWithTag("enable-cancel").performClick()
        compose.waitUntil(5_000) { done == 1 }
        assertEquals(1, schedules.saves.size)
        assertTrue(schedules.enables.isEmpty())
    }
}
