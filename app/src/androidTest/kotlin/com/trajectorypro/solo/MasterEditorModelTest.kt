package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.schedule.ui.EditorState
import com.trajectorypro.solo.schedule.ui.changeWorkflow
import com.trajectorypro.solo.schedule.ui.countItems
import com.trajectorypro.solo.schedule.ui.fromDefinition
import com.trajectorypro.solo.schedule.ui.literalDefaults
import com.trajectorypro.solo.schedule.ui.mapItem
import com.trajectorypro.solo.schedule.ui.moveItem
import com.trajectorypro.solo.schedule.ui.newItem
import com.trajectorypro.solo.schedule.ui.removeItem
import com.trajectorypro.solo.schedule.ui.stateFromDraft
import com.trajectorypro.solo.schedule.ui.toDefinition
import com.trajectorypro.solo.schedule.ui.warningsFor
import com.trajectorypro.solo.scheduling.definition.DefinitionParse
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.ScheduleItemInput
import com.trajectorypro.solo.scheduling.definition.ValueSource
import com.trajectorypro.solo.scheduling.definition.WorkflowRef
import com.trajectorypro.solo.scheduling.definition.parseScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.toJson
import com.trajectorypro.solo.scheduling.ports.CatalogParam
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.recurrence.RecurrenceParse
import com.trajectorypro.solo.scheduling.recurrence.parseRecurrence
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private val TODAY: LocalDate = LocalDate.of(2026, 11, 20)

private fun rec(json: String): Recurrence = (parseRecurrence(Json.parseToJsonElement(json)) as RecurrenceParse.Ok).value

/** The reference's RECURRENCES, as wire JSON. */
private val RECURRENCES = listOf(
    """{"type":"once","at":"2026-11-10T09:30"}""",
    """{"type":"interval","every":4,"unit":"hours","startAt":"2026-11-09T06:00","range":{"noEnd":true}}""",
    """{"type":"interval","every":30,"unit":"minutes","startAt":"2026-11-09T06:00"}""",
    """{"type":"daily","weekdaysOnly":true,"times":["06:00","14:00","22:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""",
    """{"type":"daily","every":2,"times":["06:00"],"range":{"startDate":"2026-11-09","endAfter":5}}""",
    """{"type":"weekly","every":2,"days":["mon","thu"],"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""",
    """{"type":"monthly","every":1,"ordinal":"last","weekday":"fri","times":["18:00"],"range":{"startDate":"2026-11-01","endBy":"2027-01-01"}}""",
    """{"type":"monthly","every":1,"dayOfMonth":31,"times":["08:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""",
    """{"type":"yearly","every":1,"month":11,"ordinal":"first","weekday":"mon","times":["07:00"],"range":{"startDate":"2026-11-09","noEnd":true}}""",
).map(::rec)

private fun wf(oid: String, name: String) = WorkflowRef(oid, name, null)
private fun item(w: WorkflowRef, triggerOn: List<String>? = null, params: Map<String, ValueSource> = emptyMap(), chain: List<ScheduleItemInput> = emptyList()) =
    ScheduleItemInput(w, triggerOn, params, chain)

/**
 * The shapes a stored Master can have: its own ending order, a stored blank fixed value, nested chains, and a blank
 * or whitespace description. (Solo: a definition is typed, so the reference's stored `params: {}` cannot occur.)
 */
private fun definition(recurrence: Recurrence, description: String? = null) = ScheduleDefinition(
    name = "Nightly",
    description = description,
    recurrence = recurrence,
    items = listOf(
        item(
            WorkflowRef("a", "A", "1.0.0"),
            chain = listOf(
                item(
                    wf("b", "B"), triggerOn = listOf("errored", "completed", "aborted"),
                    params = linkedMapOf("P" to ValueSource.Fixed(""), "Q" to ValueSource.Fixed("7")),
                    chain = listOf(
                        item(wf("c", "C"), triggerOn = listOf("stopped", "completed"), params = mapOf("R" to ValueSource.Trigger(true, "Yield", "x"))),
                    ),
                ),
            ),
        ),
        item(wf("d", "D")),
    ),
)

private fun option(oid: String, name: String, params: List<CatalogParam>, outputs: List<String> = emptyList(), needsV2: Boolean = false) =
    CatalogWorkflow(1, oid, name, "1.0.0", "Effective", JsonObject(emptyMap()), needsV2, params, outputs)

private val OPTIONS = listOf(
    option("mix", "Mix Batch", listOf(CatalogParam("BatchId", "B-1", false), CatalogParam("Operator", "op", true)), listOf("Yield", "Grade")),
    option("lab", "Lab Test", listOf(CatalogParam("BatchId", "", false), CatalogParam("Sample", "S1", false))),
)

/**
 * Port of MissionCommander `master-schedule-model.test.ts`, test by test (camel-case names: the androidTest DEX
 * refuses spaces). Plain JUnit 4, as [DiagramRoutingTest] is. A few Solo tests follow for the tree edits and
 * workflow rules the reference covers only through its editor test.
 */
@RunWith(AndroidJUnit4::class)
class MasterEditorModelTest {
    // ── an unchanged load reproduces the stored body ──

    @Test fun anUnchangedLoadReproducesTheStoredBodyForEveryRecurrence() {
        for ((n, r) in RECURRENCES.withIndex()) {
            val stored = definition(r, listOf("", "  ", "Nightly run")[n % 3])
            assertEquals("recurrence ${n + 1}", stored.toJson(), toDefinition(fromDefinition(stored, TODAY)))
        }
    }

    @Test fun withoutADescriptionNoneIsAddedADescriptionTheUserTypesIsSaved() {
        val stored = definition(RECURRENCES[0])
        assertFalse("description" in toDefinition(fromDefinition(stored, TODAY)))
        val state = fromDefinition(stored, TODAY)
        assertEquals("x", toDefinition(state.copy(description = "x"))["description"]!!.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
    }

    @Test fun aBlankFixedValueTheUserMakesIsStillLeftOut() {
        val state = fromDefinition(ScheduleDefinition("n", null, RECURRENCES[0], listOf(item(wf("a", "A")))), TODAY)
        val edited = state.copy(items = listOf(state.items[0].copy(params = linkedMapOf("P" to ValueSource.Fixed(""), "Q" to ValueSource.Fixed("1")))))
        val out = toDefinition(edited)["items"]!!.let { (it as kotlinx.serialization.json.JsonArray)[0].jsonObject }
        assertEquals(Json.parseToJsonElement("""{"Q":{"value":"1"}}"""), out["params"])
    }

    // ── what the editor saves passes the strict parser ──

    @Test fun whatTheEditorSavesPassesTheStrictParserForEveryRecurrence() {
        for ((n, r) in RECURRENCES.withIndex()) {
            val out = toDefinition(fromDefinition(definition(r, "x"), TODAY))
            assertEquals("recurrence ${n + 1}", listOf("description", "items", "name", "recurrence"), out.keys.sorted())
            val parsed = parseScheduleDefinition(out)
            assertEquals("recurrence ${n + 1}", emptyList<Any>(), (parsed as? DefinitionParse.Invalid)?.problems.orEmpty())
        }
    }

    @Test fun editorOnlyItemFieldsStayBehind() {
        val state = fromDefinition(ScheduleDefinition("n", null, RECURRENCES[0], listOf(item(wf("a", "A")))), TODAY)
        val out = toDefinition(state.copy(items = listOf(state.items[0].copy(note = "changed"))))
        val first = (out["items"] as kotlinx.serialization.json.JsonArray)[0].jsonObject
        assertEquals(listOf("workflow"), first.keys.toList())
        assertTrue(parseScheduleDefinition(out) is DefinitionParse.Ok)
    }

    // ── Solo: the tree edits and workflow rules ──

    @Test fun aNewMasterStartsDailyAt0600FromTodayWithNoItems() {
        val s: EditorState = fromDefinition(null, TODAY)
        assertEquals("", s.name)
        assertEquals(Json.parseToJsonElement("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-20","noEnd":true}}"""), s.recurrence)
        assertTrue(s.items.isEmpty())
    }

    @Test fun treeEditsWorkByKeyAtAnyDepth() {
        val s = fromDefinition(definition(RECURRENCES[0]), TODAY)
        assertEquals(4, countItems(s.items))
        val b = s.items[0].chain[0]
        val renamed = mapItem(s.items, b.chain[0].key) { it.copy(workflowName = "C2") }
        assertEquals("C2", renamed[0].chain[0].chain[0].workflowName)
        assertEquals(2, countItems(removeItem(s.items, b.key))) // B and its chain go
        assertEquals(listOf("A", "D"), removeItem(s.items, b.key).map { it.workflowName })
        val moved = moveItem(s.items, s.items[1].key, -1)
        assertEquals(listOf("D", "A"), moved.map { it.workflowName })
        assertEquals(moved, moveItem(moved, moved[0].key, -1)) // the first cannot go further up
    }

    @Test fun aSavedDraftReadsBackToTheSameDefinition() {
        for (r in RECURRENCES) {
            val wire = toDefinition(fromDefinition(definition(r, "  "), TODAY))
            assertEquals(wire, toDefinition(stateFromDraft(wire, TODAY)))
        }
        // A draft the parser would refuse still reads back: a chosen-later workflow and a trigger with no name yet.
        val s = fromDefinition(null, TODAY)
        val draft = s.copy(items = listOf(newItem().copy(chain = listOf(newItem(listOf("completed")).copy(params = mapOf("P" to ValueSource.Trigger(false, "", null)))))))
        assertEquals(toDefinition(draft), toDefinition(stateFromDraft(toDefinition(draft), TODAY)))
    }

    @Test fun literalDefaultsSkipPropertiesAndBlanks() {
        assertEquals(mapOf("BatchId" to ValueSource.Fixed("B-1")), literalDefaults(OPTIONS[0]))
        assertEquals(mapOf("Sample" to ValueSource.Fixed("S1")), literalDefaults(OPTIONS[1]))
        assertTrue(literalDefaults(null).isEmpty())
    }

    @Test fun changingTheWorkflowKeepsSharedIdsDropsTheRestAndSaysSo() {
        val it0 = newItem().copy(
            workflowOid = "mix", workflowName = "Mix Batch",
            params = linkedMapOf("BatchId" to ValueSource.Fixed("K-9"), "Operator" to ValueSource.Fixed("ann")),
        )
        val changed = changeWorkflow(it0, OPTIONS[1], OPTIONS)
        assertEquals("lab", changed.workflowOid)
        assertEquals("Lab Test", changed.workflowName)
        assertNull(changed.version)
        assertEquals(mapOf("Sample" to ValueSource.Fixed("S1"), "BatchId" to ValueSource.Fixed("K-9")), changed.params)
        assertEquals("Kept 1 value that Lab Test also has. Dropped Operator: Lab Test has no such parameter.", changed.note)
        assertNull(changeWorkflow(newItem(), OPTIONS[1], OPTIONS).note)
    }

    @Test fun warningsNameAMissingWorkflowAnUnknownParameterAndAnUnknownTriggerValue() {
        val parent = newItem().copy(workflowOid = "mix", workflowName = "Mix Batch")
        val child = newItem().copy(
            workflowOid = "lab", workflowName = "Lab Test", triggerOn = listOf("completed"),
            params = linkedMapOf("BatchId" to ValueSource.Trigger(true, "Nope", null), "Extra" to ValueSource.Fixed("1")),
        )
        val gone = newItem().copy(workflowOid = "old", workflowName = "Retired Blend")
        val items = listOf(parent.copy(chain = listOf(child)), gone)
        val texts = warningsFor(items, OPTIONS).map { it.text }
        assertEquals(
            listOf(
                "Lab Test has no parameter Extra.",
                "BatchId reads Nope from Mix Batch, which has no such output.",
                "Workflow \"Retired Blend\" was not found in the library. Enable will refuse it until it is added again.",
            ),
            texts,
        )
    }
}
