package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.BPMN
import com.trajectorypro.solo.engine.core.DiagramEdge
import com.trajectorypro.solo.engine.core.FLOWCHART
import com.trajectorypro.solo.engine.core.IDLE_STATE
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.spec.Point
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Phone pass: the workflow diagram (Designer positions, connections, row states, the step on screen). */
internal class DiagramTest : EngineTestBase() {
    private fun at(x: Int, y: Int) = """"position":{"x":$x,"y":$y}"""

    @Test
    fun theDiagramHasEveryStepWithItsPositionStateAndTheCurrentOne() {
        val spec = wf(
            "wf-diagram",
            listOf(step("s1", "START", at(100, 0)), step("a", "USER_INTERACTION", at(100, 120)), step("b", "USER_INTERACTION", at(100, 240)), step("e1", "END")),
            listOf(conn("s1", "a"), conn("a", "b"), conn("b", "e1")),
        )
        val id = run(spec)
        val row = engine.activeSteps(id).single { it.stepOid == "a" }.stepRowId
        val d = engine.diagram(id, row)!!
        assertEquals(listOf("s1", "a", "b", "e1"), d.nodes.map { it.stepOid })
        assertEquals(listOf("START", "USER_INTERACTION", "USER_INTERACTION", "END"), d.nodes.map { it.type })
        val a = d.nodes.single { it.stepOid == "a" }
        assertEquals(100.0, a.x); assertEquals(120.0, a.y)
        assertEquals(StepState.WAITING_USER, a.state)
        assertEquals(listOf("a"), d.nodes.filter { it.current }.map { it.stepOid })
        assertEquals(IDLE_STATE, d.nodes.single { it.stepOid == "s1" }.state, "START never gets a row")
        assertEquals(IDLE_STATE, d.nodes.single { it.stepOid == "b" }.state)
        assertNull(d.nodes.single { it.stepOid == "e1" }.x)
        assertEquals(listOf(DiagramEdge("s1", "a"), DiagramEdge("a", "b"), DiagramEdge("b", "e1")), d.edges)
    }

    @Test
    fun aGoneRunOrRowHasNoDiagram() {
        assertNull(engine.diagram("no-such-run", "r"))
        val spec = wf("wf-d2", listOf(step("s1", "START"), step("a", "USER_INTERACTION"), step("e1", "END")), listOf(conn("s1", "a"), conn("a", "e1")))
        val id = run(spec)
        assertNull(engine.diagram(id, "no-such-row"))
    }

    @Test
    fun edgesCarryTheirHandleAndWaypointsAndTheDiagramItsNotation() {
        val spec = wf(
            "wf-d3",
            listOf(step("s1", "START"), step("q", "YES_NO"), step("a", "USER_INTERACTION"), step("e1", "END")),
            listOf(
                conn("s1", "q"),
                """{"from_step_id":"q","to_step_id":"a","source_handle_id":"yes","waypoints":[{"x":12,"y":-8}]}""",
                """{"from_step_id":"q","to_step_id":"e1","source_handle_id":"no"}""",
                conn("a", "e1"),
            ),
            extra = """"display_style":"bpmn"""",
        )
        val id = run(spec)
        val row = engine.activeSteps(id).first().stepRowId
        val d = engine.diagram(id, row)!!
        assertEquals(BPMN, d.notation)
        val yes = d.edges.single { it.from == "q" && it.to == "a" }
        assertEquals("yes", yes.sourceHandle)
        assertEquals(listOf(Point(12.0, -8.0)), yes.waypoints)
        assertEquals("no", d.edges.single { it.to == "e1" && it.from == "q" }.sourceHandle)
        assertEquals(emptyList<Point>(), d.edges.first().waypoints)
    }

    @Test
    fun noRowDrawsTheTopLevelWorkflowWithNothingCurrent() {
        val spec = wf("wf-d5", listOf(step("s1", "START"), step("a", "USER_INTERACTION"), step("e1", "END")), listOf(conn("s1", "a"), conn("a", "e1")))
        val id = run(spec)
        val d = engine.diagram(id, null)!!
        assertEquals(listOf("s1", "a", "e1"), d.nodes.map { it.stepOid })
        assertEquals(StepState.WAITING_USER, d.nodes.single { it.stepOid == "a" }.state)
        assertEquals(emptyList<String>(), d.nodes.filter { it.current }.map { it.stepOid })
        assertNull(engine.diagram("no-such-run", null))
    }

    @Test
    fun noDisplayStyleIsAFlowchart() {
        val spec = wf("wf-d4", listOf(step("s1", "START"), step("a", "USER_INTERACTION"), step("e1", "END")), listOf(conn("s1", "a"), conn("a", "e1")))
        val id = run(spec)
        assertEquals(FLOWCHART, engine.diagram(id, engine.activeSteps(id).single().stepRowId)!!.notation)
    }
}
