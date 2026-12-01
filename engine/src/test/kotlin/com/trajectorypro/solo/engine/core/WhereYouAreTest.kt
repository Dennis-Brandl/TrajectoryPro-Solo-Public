package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.ControlTestBase
import com.trajectorypro.solo.engine.ported.childSpec
import com.trajectorypro.solo.engine.ported.children
import com.trajectorypro.solo.engine.ported.edge
import com.trajectorypro.solo.engine.ported.stepL
import com.trajectorypro.solo.engine.spec.SpecJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Plan 5 Task 1: "Where you are" (port of MissionPilot src/task/where.ts). */
internal class WhereYouAreTest : ControlTestBase() {

    private fun where(id: String, oid: String) = engine.whereYouAre(id, row(id, oid)!!.id)

    @Test
    fun linearRunWithADoneStepAndTheCurrentOne() {
        val id = start(spec(
            "wf-where-linear",
            listOf(step("s1", "START"), step("A", "USER_INTERACTION"), step("B", "USER_INTERACTION"), step("e1", "END")),
            chain("s1", "A", "B", "e1"),
        ))
        submit(id, "A")
        assertEquals(
            listOf(WhereItem("A", "A", StepState.COMPLETED, current = false), WhereItem("B", "B", StepState.WAITING_USER, current = true)),
            where(id, "B"),
        )
        assertEquals(emptyList<WhereItem>(), engine.whereYouAre(id, "no-such-row"))
        assertEquals(emptyList<WhereItem>(), engine.whereYouAre("no-such-instance", "x"))
    }

    @Test
    fun aStepInsideAChildWorkflowListsTheChildsStepsOnly() {
        val id = start(spec(
            "wf-where-child",
            listOf(stepL("start", "p-start", "START"), stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("Later", "later", "USER_INTERACTION"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "proxy"), conn("proxy", "later"), conn("later", "p-end")),
            children(childSpec(
                "ChildRef", "child-1",
                listOf(stepL("c-start", "c-start", "START"), stepL("Inner", "inner", "USER_INTERACTION"), stepL("Next", "next", "USER_INTERACTION"), stepL("c-end", "c-end", "END")),
                listOf(edge("c-start", "inner"), edge("inner", "next"), edge("next", "c-end")),
            )),
        ))
        assertEquals("child-1", row(id, "inner")!!.nodeOid)
        assertEquals(
            listOf(WhereItem("inner", "Inner", StepState.WAITING_USER, current = true), WhereItem("next", "Next", "IDLE", current = false)),
            where(id, "inner"),
        )
        assertEquals(listOf("ChildRef"), engine.stepView(id, row(id, "inner")!!.id)!!.workflowPath)
    }

    @Test
    fun unreachedStepsComeAfterTheWalkByPositionThenSpecOrder() {
        // START -> A -> (B | C) -> END; D, E, F, G are not reached from START. G -> H is reached only from G.
        val spec = SpecJson.parseElement(spec(
            "wf-where-order",
            listOf(
                step("s1", "START"), step("A", "USER_INTERACTION"), step("B", "MATH"), step("C", "MATH"), step("e1", "END"),
                step("D", "MATH", """"position":{"x":10,"y":50}"""),
                step("G", "MATH"),
                step("E", "MATH", """"position":{"x":90,"y":10}"""),
                step("F", "MATH", """"position":{"x":20,"y":10}"""),
                step("H", "MATH"),
            ),
            listOf(conn("s1", "A"), conn("A", "B"), conn("A", "C"), conn("B", "e1"), conn("C", "e1"), conn("G", "H")),
        ))
        val items = whereItems(spec, mapOf("A" to StepState.COMPLETED, "B" to StepState.WAITING_USER), "B")
        assertEquals(listOf("A", "B", "C", "F", "E", "D", "G", "H"), items.map { it.stepOid })
        assertEquals(listOf("B"), items.filter { it.current }.map { it.stepOid })
        assertEquals(listOf(StepState.COMPLETED, StepState.WAITING_USER, "IDLE"), items.take(3).map { it.state })
    }
}
