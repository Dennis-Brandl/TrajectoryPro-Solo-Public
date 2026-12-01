package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.EngineState
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.carriedBackTarget
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/back-target.test.ts (fixed button row, spec 2026-11-11, C.7.1).
 * Every case is ported ("sub-workflow boundary" with Task 13).
 */
internal class BackTargetTest : ControlTestBase() {

    private fun backFrom(id: String): JsonObject = engineState(id)["backFrom"] as JsonObject
    private fun send(id: String, oid: String, form: Map<String, JsonElement> = emptyMap()) = submit(id, oid, UserAction("submit", formValues = form), null)
    private fun script(oid: String) = step(oid, "SCRIPT", """"script_config":{"source":"output.done = '$oid';"}""")

    @Test
    fun carriedBackTargetTable() {
        assertEquals("s", carriedBackTarget("USER_INTERACTION", "s", null, 1))
        assertEquals("s", carriedBackTarget("SCRIPT", "x", "s", 1))
        assertEquals(null, carriedBackTarget("SCRIPT", "x", "s", 2))
        assertEquals(null, carriedBackTarget("PARALLEL", "p", "s", 2))
        assertEquals(null, carriedBackTarget("WORKFLOW PROXY", "w", "s", 1))
        assertEquals(null, carriedBackTarget("START", "st", null, 1))
    }

    @Test
    fun straightLineThroughAutomatedSteps() {
        val s = spec("wf-bt-line", listOf(step("s1", "START"), step("A", "USER_INTERACTION"), script("x1"), script("x2"), step("B", "USER_INTERACTION"), step("e1", "END")),
            chain("s1", "A", "x1", "x2", "B", "e1"))
        val id = start(s)
        assertEquals(JsonNull, backFrom(id)["A"])
        send(id, "A")
        assertEquals(JsonPrimitive("A"), backFrom(id)["B"])
    }

    @Test
    fun clearedAtASplitKeptInsideABranchClearedAfterAJoin() {
        val s = spec("wf-bt-split", listOf(step("s1", "START"), step("A", "USER_INTERACTION"), step("p1", "PARALLEL"),
            step("B", "USER_INTERACTION"), step("B2", "USER_INTERACTION"), step("C", "USER_INTERACTION"),
            step("wa", "WAIT ALL"), step("D", "USER_INTERACTION"), step("e1", "END")),
            listOf(conn("s1", "A"), conn("A", "p1"), conn("p1", "B"), conn("p1", "C"), conn("B", "B2"), conn("B2", "wa"), conn("C", "wa"), conn("wa", "D"), conn("D", "e1")))
        val id = start(s)
        send(id, "A")
        assertEquals(JsonNull, backFrom(id)["B"])
        assertEquals(JsonNull, backFrom(id)["C"])
        send(id, "B")
        assertEquals(JsonPrimitive("B"), backFrom(id)["B2"])
        send(id, "B2")
        send(id, "C")
        assertTrue("D" in backFrom(id))
        assertEquals(JsonNull, backFrom(id)["D"])
    }

    @Test
    fun loopSetsTheTargetToTheMostRecentScreen() {
        val s = spec("wf-bt-loop", listOf(
            step("s1", "START"), step("A", "USER_INTERACTION"),
            step("B", "USER_INTERACTION", """"form_layout_config":[{"deviceType":"phone","canvasWidth":390,"canvasHeight":844,"elements":[{"type":"textInput","x":0,"y":0,"width":300,"height":40,"fieldName":"done","label":"Done","outputParameter":"Loop.Done"}]}],"output_parameter_specifications":[{"id":"Loop.Done","target":"Loop.Done"}]"""),
            step("sel", "SELECT_1", """"select1_config":{"input_name":"Loop.Done","input_value_type":"property","options":[{"id":"opt-again","label":"Again","operator":"==","value":"no","value_type":"literal","is_default":false},{"id":"opt-exit","label":"Exit","operator":"==","value":"yes","value_type":"literal","is_default":false}]}"""),
            step("e1", "END"),
        ), listOf(conn("s1", "A"), conn("A", "B"), conn("B", "sel"),
            """{"from_step_id":"sel","to_step_id":"A","connection_id":"opt-again"}""", """{"from_step_id":"sel","to_step_id":"e1","connection_id":"opt-exit"}"""),
            """"value_property_specifications":[{"name":"Loop","entries":[{"name":"Done","value":"no"}]}]""")
        val id = start(s)
        assertEquals(JsonNull, backFrom(id)["A"])
        send(id, "A")
        assertEquals(JsonPrimitive("A"), backFrom(id)["B"])
        send(id, "B", mapOf("done" to JsonPrimitive("no")))
        assertEquals(JsonPrimitive("B"), backFrom(id)["A"]) // A's second visit: the most recent screen
        send(id, "A")
        assertEquals(JsonPrimitive("A"), backFrom(id)["B"])
        send(id, "B", mapOf("done" to JsonPrimitive("yes")))
        assertEquals("completed", status(id))
    }

    @Test
    fun legacyEngineStateWithoutBackFromOffersNoBack() {
        val st = EngineState.fromJson(Json.parseToJsonElement("""{"routingContext":{}}"""))
        assertEquals(JsonObject(emptyMap()), st.backFrom)
        assertEquals(JsonObject(emptyMap()), st.lastFormValues)
        assertEquals(JsonObject(emptyMap()), st.backPrefill)
    }

    @Test
    fun submitRecordsLastFormValues() {
        val s = spec("wf-bt-lfv", listOf(step("s1", "START"), step("A", "USER_INTERACTION"), step("B", "USER_INTERACTION"), step("e1", "END")), chain("s1", "A", "B", "e1"))
        val id = start(s)
        send(id, "A", mapOf("qty" to JsonPrimitive(3)))
        assertEquals(Json.parseToJsonElement("""{"qty":3}"""), (engineState(id)["lastFormValues"] as JsonObject)["A"])
    }

    @Test
    fun aSecondPathIntoALiveScreenKeepsItsBackTarget() {
        val s = spec("wf-bt-merge", listOf(step("s1", "START"), step("p1", "PARALLEL"), step("B", "USER_INTERACTION"), step("C", "USER_INTERACTION"),
            step("T", "USER_INTERACTION"), step("wa", "WAIT ALL"), step("e1", "END")),
            listOf(conn("s1", "p1"), conn("p1", "B"), conn("p1", "C"), conn("B", "T"), conn("C", "T"), conn("T", "wa"), conn("wa", "e1")))
        val id = start(s)
        send(id, "B")
        assertEquals(JsonPrimitive("B"), backFrom(id)["T"])
        send(id, "C")
        assertEquals(JsonPrimitive("B"), backFrom(id)["T"])
    }

    @Test
    fun subWorkflowBoundary() {
        val s = spec("wf-bt-child",
            listOf(step("s1", "START"), step("A", "USER_INTERACTION"), stepL("ChildRef", "proxy", "WORKFLOW PROXY"), step("B", "USER_INTERACTION"), step("e1", "END")),
            chain("s1", "A", "proxy", "B", "e1"),
            children(childSpec("ChildRef", "child-bt",
                listOf(step("c-start", "START"), step("C1", "USER_INTERACTION"), step("c-end", "END")),
                chain("c-start", "C1", "c-end"))))
        val id = start(s)
        send(id, "A")
        assertTrue("C1" in backFrom(id))
        assertEquals(JsonNull, backFrom(id)["C1"])
        send(id, "C1")
        assertTrue("B" in backFrom(id))
        assertEquals(JsonNull, backFrom(id)["B"])
    }
}
