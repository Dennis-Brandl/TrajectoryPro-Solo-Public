package com.trajectorypro.solo.engine.ported

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Phone pass: the run screen names the resource a run waits for instead of showing `Working…`. */
internal class ResourceWaitsTest : EngineTestBase() {
    private val press = """{"name":"Press","resource_type":"binary exclusive use"}"""

    /** Two branches: `holder` takes the press and waits for the user, `waiter` (a script) queues for it. */
    private fun twoBranches() = wf(
        "wf-waits",
        listOf(step("s1", "START"), step("p1", "PARALLEL"),
            step("holder", "USER_INTERACTION", """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Press"},{"command_type":"Release","resource_name":"Press"}]"""),
            step("waiter", "SCRIPT", """"script_config":{"source":"output.w = 'done';"},"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Press"},{"command_type":"Release","resource_name":"Press"}]"""),
            step("wa", "WAIT ALL"), step("e1", "END")),
        listOf(conn("s1", "p1"), conn("p1", "holder"), conn("p1", "waiter"), conn("holder", "wa"), conn("waiter", "wa"), conn("wa", "e1")),
        """"resource_property_specifications":[$press]""",
    )

    @Test
    fun aStepQueuedForAResourceNamesIt() {
        val id = run(twoBranches())
        assertEquals(listOf("Press"), engine.resourceWaits(id))
        submit(id, "holder", idx = 0)
        assertEquals("completed", status(id))
        assertEquals(emptyList<String>(), engine.resourceWaits(id))
    }

    @Test
    fun nothingWaitsOrTheRunIsGone() {
        val spec = wf("wf-free", listOf(step("s1", "START"), step("ui", "USER_INTERACTION"), step("e1", "END")), listOf(conn("s1", "ui"), conn("ui", "e1")))
        val id = run(spec)
        assertEquals(emptyList<String>(), engine.resourceWaits(id))
        assertEquals(emptyList<String>(), engine.resourceWaits("no-such-run"))
    }
}
