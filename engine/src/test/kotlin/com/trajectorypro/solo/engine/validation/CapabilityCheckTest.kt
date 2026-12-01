package com.trajectorypro.solo.engine.validation

import com.trajectorypro.solo.engine.spec.SpecJson
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CapabilityCheckTest {
    private fun step(oid: String, type: String, extra: String = "") =
        """{"local_id":"$oid","oid":"$oid","version":"1","last_modified_date":"2026-01-01T00:00:00.000Z","step_type":"$type"$extra}"""

    private fun wf(steps: List<String>, connections: String, extra: String = "") =
        """{"local_id":"wf","oid":"wf","version":"1","last_modified_date":"2026-01-01T00:00:00.000Z",
            "steps":[${steps.joinToString(",")}],"connections":[$connections]$extra}"""

    private val conn = """{"from_step_id":"s","to_step_id":"e"}"""
    private val start = step("s", "START")
    private val end = step("e", "END")

    private fun check(json: String) = CapabilityCheck.check(SpecJson.parse(json))

    @Test
    fun minimalSpecIsSupported() {
        assertEquals(Capability.Supported, check(wf(listOf(start, end), conn)))
    }

    @Test
    fun actionProxyStepNeedsV2() {
        val ap = step("act", "ACTION PROXY")
        val r = check(wf(listOf(start, ap, end), conn)) as Capability.NeedsV2
        assertEquals(listOf("Step 'act' uses an environment action"), r.reasons)
    }

    @Test
    fun actionProxyOnlyInChildNeedsV2() {
        val child = wf(listOf(start, step("childAct", "ACTION PROXY"), end), conn)
        val r = check(wf(listOf(start, end), conn, ""","children":[$child]""")) as Capability.NeedsV2
        assertEquals(listOf("Step 'childAct' uses an environment action"), r.reasons)
    }

    @Test
    fun actionPropertyBindingsNeedV2() {
        val bound = step("m", "MATH", ""","action_property_bindings":[{"parameter_id":"p"}]""")
        val r = check(wf(listOf(start, bound, end), conn)) as Capability.NeedsV2
        assertEquals(listOf("Step 'm' reads action properties"), r.reasons)
    }

    @Test
    fun gateActionPropertyBindingsNeedV2() {
        val gate = step("g", "GATE", ""","gate_config":{"action_property_bindings":[{"parameter_id":"p"}]}""")
        val r = check(wf(listOf(start, gate, end), conn)) as Capability.NeedsV2
        assertEquals(listOf("Step 'g' reads action properties"), r.reasons)
    }

    @Test
    fun sampleUserInputElementsIsSupported() {
        val f = File("src/testFixtures/resources/samples") // the test kit's source resources
            .listFiles { x -> x.name.startsWith("Test_Of_User_Input_Elements") }!!.single()
        assertTrue(check(f.readText()) === Capability.Supported)
    }
}
