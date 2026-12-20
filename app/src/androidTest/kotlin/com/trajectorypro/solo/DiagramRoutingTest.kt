package com.trajectorypro.solo

import androidx.compose.ui.geometry.Offset
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.core.BPMN
import com.trajectorypro.solo.engine.core.DiagramEdge
import com.trajectorypro.solo.engine.core.DiagramNode
import com.trajectorypro.solo.engine.core.IDLE_STATE
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.WorkflowDiagram
import com.trajectorypro.solo.engine.spec.Point
import com.trajectorypro.solo.run.isActiveState
import com.trajectorypro.solo.run.layoutDiagram
import com.trajectorypro.solo.run.routeDiagram
import com.trajectorypro.solo.run.routePoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Second phone pass: the diagram's lines follow Mission Pilot's routing (`calculatePathPoints` in
 * MissionPilot/src/screens/workflows/WorkflowGraph.tsx) — vertical and horizontal runs between connection points.
 */
@RunWith(AndroidJUnit4::class)
class DiagramRoutingTest {
    private fun node(oid: String, type: String, x: Double, y: Double) = DiagramNode(oid, oid, type, x, y, IDLE_STATE, false)

    private fun assertOrthogonal(points: List<Offset>) {
        for ((a, b) in points.zipWithNext()) assertTrue("$a → $b is diagonal", a.x == b.x || a.y == b.y)
    }

    @Test
    fun aStepStraightBelowIsAStraightLineFromBottomCentreToTopCentre() {
        val d = WorkflowDiagram("w", listOf(node("a", "USER_INTERACTION", 100.0, 0.0), node("b", "USER_INTERACTION", 100.0, 120.0)), listOf(DiagramEdge("a", "b")))
        val line = routeDiagram(d, layoutDiagram(d)).single()
        // Pilot: bottom centre of a's 120 x 50 slot, a 5 px jog row, top centre of b.
        assertEquals(listOf(Offset(160f, 50f), Offset(160f, 55f), Offset(160f, 55f), Offset(160f, 120f)), line)
    }

    @Test
    fun aStepBelowAndAsideTurnsAtTheMidpointMovedByTheWaypoint() {
        assertEquals(
            listOf(Offset(160f, 50f), Offset(160f, 85f), Offset(290f, 85f), Offset(290f, 120f)),
            routePoints(Offset(160f, 50f), Offset(290f, 120f), vertical = true, wp = Offset.Zero),
        )
        assertEquals(
            listOf(Offset(160f, 50f), Offset(160f, 95f), Offset(290f, 95f), Offset(290f, 120f)),
            routePoints(Offset(160f, 50f), Offset(290f, 120f), vertical = true, wp = Offset(0f, 10f)),
        )
    }

    @Test
    fun aLineBackUpLoopsRoundTheRight() {
        val line = routePoints(Offset(160f, 300f), Offset(160f, 100f), vertical = true, wp = Offset.Zero)
        assertEquals(listOf(Offset(160f, 300f), Offset(160f, 320f), Offset(210f, 320f), Offset(210f, 80f), Offset(160f, 80f), Offset(160f, 100f)), line)
        assertOrthogonal(line)
    }

    @Test
    fun yesAndNoLeaveFromTheirOwnHandles() {
        val d = WorkflowDiagram(
            "w",
            listOf(node("q", "YES_NO", 100.0, 0.0), node("y", "USER_INTERACTION", 30.0, 150.0), node("n", "USER_INTERACTION", 170.0, 150.0)),
            listOf(DiagramEdge("q", "y", sourceHandle = "yes"), DiagramEdge("q", "n", sourceHandle = "no", waypoints = listOf(Point(0.0, 0.0)))),
        )
        val (yes, no) = routeDiagram(d, layoutDiagram(d))
        assertEquals(Offset(140f, 50f), yes.first())
        assertEquals(Offset(180f, 50f), no.first())
        assertOrthogonal(yes); assertOrthogonal(no)
    }

    @Test
    fun bpmnFlowsLeftToRightBetweenTheSides() {
        val d = WorkflowDiagram("w", listOf(node("a", "USER_INTERACTION", 0.0, 0.0), node("b", "USER_INTERACTION", 200.0, 80.0)), listOf(DiagramEdge("a", "b")), BPMN)
        val line = routeDiagram(d, layoutDiagram(d)).single()
        // Right side of a's drawn 102-wide box (centre 60 + 51), left side of b's.
        assertEquals(Offset(111f, 25f), line.first())
        assertEquals(Offset(209f, 105f), line.last())
        assertOrthogonal(line)
    }

    @Test
    fun activeStatesAreTheOnesStillInPlay() {
        listOf(StepState.READY, StepState.EXECUTING, StepState.WAITING_ACTION, StepState.WAITING_USER, StepState.PAUSED,
            StepState.WAITING_GATE, StepState.WAITING_PROPERTIES, StepState.WAITING_SCRIPT).forEach { assertTrue(it, isActiveState(it)) }
        listOf(IDLE_STATE, StepState.COMPLETED, StepState.CANCELLED, StepState.ERRORED, StepState.ABORTED).forEach { assertFalse(it, isActiveState(it)) }
    }
}
