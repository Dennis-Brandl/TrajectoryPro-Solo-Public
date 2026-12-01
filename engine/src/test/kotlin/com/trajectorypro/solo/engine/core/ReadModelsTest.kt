package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.ControlTestBase
import com.trajectorypro.solo.engine.ported.T0
import com.trajectorypro.solo.engine.ported.stepL
import com.trajectorypro.solo.engine.spec.StepType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Plan 5 Task 1: the operator read models (live runs, active steps, step view, history). */
internal class ReadModelsTest : ControlTestBase() {

    private val form = """{"version":2,"sections":[{"id":"sec1","role":"content","rows":[{"id":"r1","blocks":[{"id":"q","type":"textInput","fieldName":"qty"}]}]}]}"""
    private val bar = """{"format":"fixed","color":"#123456"}"""

    // START -> A "Enter qty" (UI, fixed bar, Button "Next") -> B "Decide" (YES_NO, fixed, Back + Stop) -> END,
    // plus an Operator Stop cleanup network (CATCH -> SCRIPT -> RETURN).
    private val screens: JsonElement = spec(
        "wf-read-models",
        listOf(
            step("s1", "START"),
            stepL("Enter qty", "A", "USER_INTERACTION",
                """"button_bar":$bar,"form_document":$form,"ui_parameter_specifications":[{"type":"Text","value":"x"},{"type":"Button","value":"Next"}]"""),
            stepL("Decide", "B", "YES_NO",
                """"button_bar":$bar,"allow_back":true,"allow_stop":true,"yes_no_config":{"yes_label":"Approve","no_label":"Reject"}"""),
            step("e1", "END"),
            step("c", "CATCH", """"catch_id":"cleanup""""), step("safe", "SCRIPT", SAFE_SRC), step("ret", "RETURN", ret("ABANDON")),
        ),
        chain("s1", "A", "B", "e1") + chain("c", "safe", "ret"),
        """"try_specifications":[{"mode":"OPERATOR_STOP","catch_id":"cleanup"}]""",
    )

    private val oneScreen: JsonElement = spec("wf-one-screen", listOf(step("s1", "START"), step("A", "USER_INTERACTION"), step("e1", "END")), chain("s1", "A", "e1"))

    private fun qty(n: Int) = UserAction("submit", formValues = mapOf("qty" to JsonPrimitive(n)))

    @Test
    fun stepViewOfAYesNoScreenWithBackAndStop() {
        val id = start(screens)
        val a = row(id, "A")!!
        val viewA = engine.stepView(id, a.id)!!
        assertEquals("Enter qty", viewA.stepName)
        assertEquals(StepType.USER_INTERACTION, viewA.stepType)
        assertEquals("Next", viewA.continueLabel)
        assertEquals(engine.deliveredForm(id, a.id), viewA.formDocument)
        assertNotNull(viewA.formDocument)
        assertFalse(viewA.backAvailable, "A has no Back")
        assertFalse(viewA.allowStop)
        assertNull(viewA.prefill)
        assertEquals(a.startedAt, viewA.startedAt)

        accepted(engine.submit(id, "A", qty(3), expectedStepRowId = a.id, expectedStartedAt = a.startedAt))
        pump()
        val b = row(id, "B")!!
        val viewB = engine.stepView(id, b.id)!!
        assertEquals("Decide", viewB.stepName)
        assertEquals("B", viewB.stepOid)
        assertEquals(StepType.YES_NO, viewB.stepType)
        assertEquals("Approve", viewB.yesLabel)
        assertEquals("Reject", viewB.noLabel)
        assertNull(viewB.continueLabel)
        assertTrue(viewB.allowStop)
        assertTrue(viewB.backAvailable)
        assertFalse(viewB.paused)
        assertEquals(Json.parseToJsonElement(bar), viewB.buttonBar)
        assertNull(viewB.formDocument, "B has no form_document")
        assertEquals(emptyList<String>(), viewB.workflowPath)

        accepted(engine.back(id, b.id))
        pump()
        val again = row(id, "A")!!
        val prefilled = engine.stepView(id, again.id)!!
        assertEquals(Json.parseToJsonElement("""{"qty":3}"""), prefilled.prefill)
        assertNull(engine.stepView(id, "no-such-row"))
        assertNull(engine.stepView("no-such-instance", again.id))
    }

    @Test
    fun liveRunsShowTheWaitingStepThenItsPausedState() {
        val id = start(screens)
        val run = engine.liveRuns().single()
        assertEquals(id, run.instanceId)
        assertEquals("running", run.status)
        assertEquals("wf-read-models", run.masterOid)
        assertEquals(inst(id).runtimeLabel, run.runtimeLabel)
        assertTrue(run.hasStopCleanup)
        assertFalse(run.hasAbortCleanup)
        val step = run.activeSteps.single()
        assertEquals("A", step.stepOid)
        assertEquals("Enter qty", step.stepName)
        assertEquals(StepState.WAITING_USER, step.state)
        assertTrue(step.isUserWaiting)

        accepted(engine.submit(id, "A", UserAction("pause")))
        pump()
        val paused = engine.liveRuns().single().activeSteps.single()
        assertEquals(StepState.PAUSED, paused.state)
        assertTrue(paused.isUserWaiting, "a paused user step still waits for the user")
        assertTrue(engine.stepView(id, paused.stepRowId)!!.paused)
    }

    @Test
    fun liveRunsOldestQueuedFirst() {
        val first = start(oneScreen)
        advance(5)
        val second = start(oneScreen)
        assertEquals(listOf(first, second), engine.liveRuns().map { it.instanceId })
        val r = engine.liveRuns().first()
        assertFalse(r.hasStopCleanup)
        assertFalse(r.hasAbortCleanup)
        assertEquals("A", r.activeSteps.single().stepName, "local_id is the name")
    }

    @Test
    fun aTimerGateShowsInActiveStepsWithItsWakeAt() {
        val id = start(spec("wf-gate", listOf(step("s1", "START"), step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":60}"""), step("e1", "END")), chain("s1", "g", "e1")))
        val g = engine.activeSteps(id).single()
        assertEquals("g", g.stepOid)
        assertEquals(StepType.GATE, g.stepType)
        assertEquals(StepState.WAITING_GATE, g.state)
        assertEquals(T0 + 60_000, g.wakeAt)
        assertFalse(g.isUserWaiting)
        assertNull(engine.stepView(id, g.stepRowId), "no step view for a gate")
        assertEquals(listOf(g), engine.liveRuns().single().activeSteps)
    }

    @Test
    fun historyNewestFirstWithFiltersAndRecords() {
        val done = start(oneScreen)
        submit(done, "A")
        pump()
        assertEquals("completed", status(done))
        advance(10)
        val stopped = start(oneScreen)
        accepted(engine.stop(stopped, reason = "line down"))
        pump()
        assertEquals("stopped", status(stopped))

        val all = engine.history(HistoryQuery())
        assertEquals(listOf(stopped, done), all.map { it.instanceId })
        assertEquals(listOf("stopped", "completed"), all.map { it.finalState })
        assertEquals(listOf(stopped), engine.history(HistoryQuery(finalStates = setOf("stopped"))).map { it.instanceId })
        assertEquals(emptyList<String>(), engine.history(HistoryQuery(masterOids = setOf("other"))).map { it.instanceId })
        assertEquals(listOf(stopped), engine.history(HistoryQuery(limit = 1)).map { it.instanceId })
        assertEquals(all[0], engine.historyOfInstance(stopped))
        assertNull(engine.historyOfInstance("no-such-instance"))
        assertTrue(engine.liveRuns().isEmpty())

        val rec = engine.historyRecord(all[0].id)!!
        assertEquals(stopped, rec.row.instanceId)
        assertEquals(listOf("line down"), rec.controlEvents.map { it.reason })
        assertEquals(setOf("s1" to "completed", "A" to "stopped"), rec.stepRuns.map { it.stepOid to it.result }.toSet())
        val doneRec = engine.historyRecord(all[1].id)!!
        assertEquals(setOf("s1" to "completed", "A" to "completed", "e1" to "completed"), doneRec.stepRuns.map { it.stepOid to it.result }.toSet())
        assertTrue(doneRec.controlEvents.isEmpty())
        assertTrue(doneRec.signatures.isEmpty())
        assertNull(engine.historyRecord("no-such-history"))
    }
}
