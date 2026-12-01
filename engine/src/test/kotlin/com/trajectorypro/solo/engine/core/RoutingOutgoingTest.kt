package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.SpecJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RoutingOutgoingTest {
    private fun step(oid: String, type: String) =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"}"""

    private val spec = SpecJson.parse(
        """{"local_id":"wf","oid":"wf","version":"1.0.0","last_modified_date":"2026-01-01",""" +
            """"steps":[${step("a", "YES_NO")},${step("b", "SELECT_1")},${step("x", "END")},${step("y", "END")}],""" +
            """"connections":[{"from_step_id":"a","to_step_id":"x","source_handle_id":"true"},""" +
            """{"from_step_id":"a","to_step_id":"y","condition":"NO"},{"from_step_id":"a","to_step_id":"y"},""" +
            """{"from_step_id":"b","to_step_id":"x","connection_id":"c1"},{"from_step_id":"b","to_step_id":"y","connection_id":"c2"}]}""",
    )
    private val props = PropertyStore()

    private fun to(stepOid: String, v: String?) =
        Routing.outgoing(spec, spec.steps.first { it.oid == stepOid }, v, props).map { it.toStepId }

    @Test
    fun outgoingFiltersByStepType() {
        assertEquals(listOf("x"), to("a", "true"))
        assertEquals(listOf("y"), to("a", "no"))          // YES_NO: case-folded condition, unconditional excluded
        assertEquals(listOf("y"), to("b", "c2"))          // SELECT 1: connection id
        assertEquals(listOf("x", "y", "y"), to("a", null)) // no routed value: every edge
    }
}
