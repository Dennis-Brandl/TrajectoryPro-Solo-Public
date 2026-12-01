package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.EngineDeps
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.UnsupportedActionGateway
import com.trajectorypro.solo.engine.core.WorkflowContext
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/env-cross-workflow-release.test.ts (user ruling 2026-11-10: an
 * environment hold survives its workflow; another workflow's Release takes it over). Not ported:
 * the retention-sweep case — the sweep (C.8.4) is not part of the engine core yet; when it lands it
 * must keep a finished instance that still owns a holder row. Registry keys are `env-x:<name>`.
 */
internal class EnvCrossWorkflowReleaseTest : EngineTestBase() {
    private val env = """{"local_id":"env-lib","oid":"env-x","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Printer","resource_type":"binary exclusive use"},{"name":"Slots","resource_type":"countable use with pool limits","use_limit":9},{"name":"Bays","resource_type":"named pool","names":["Bay 1","Bay 2"]}]}"""

    private fun cmd(type: String, name: String, extra: String = "") =
        """{"command_type":"$type","resource_name":"$name","resource_source_oid":"env-x"${if (extra.isEmpty()) "" else ",$extra"}}"""

    /** START -> one step carrying [cmds] -> END; [park] makes it a USER_INTERACTION. */
    private fun oneStep(oid: String, cmds: List<String>, park: Boolean = false, extra: String = "") = wf(
        oid,
        listOf(step("s1", "START"), step("x", if (park) "USER_INTERACTION" else "MATH", """"resource_command_specifications":[${cmds.joinToString(",")}]"""), step("e1", "END")),
        listOf(conn("s1", "x"), conn("x", "e1")),
        """"environment_specifications":[$env]${if (extra.isEmpty()) "" else ",$extra"}""",
    )

    private fun setup() { importEnv(env) }

    @Test
    fun singleUseAAcquiresAndCompletesHoldingItBsReleaseTakesTheHoldOverCCanThenAcquire() {
        setup()
        val a = run(oneStep("wf-a", listOf(cmd("Acquire", "Printer"))))
        assertEquals("completed", status(a))
        assertEquals(listOf(Triple(a, 1, null)), holders("env-x:Printer"))
        assertEquals(1, resourceRow("env-x:Printer").inUse)

        val b = run(oneStep("wf-b", listOf(cmd("Release", "Printer"))))
        assertEquals("completed", status(b))
        assertEquals(emptyList<Any>(), holders("env-x:Printer"))
        assertEquals(0, resourceRow("env-x:Printer").inUse)

        val c = run(oneStep("wf-c", listOf(cmd("Acquire", "Printer")), park = true))
        assertEquals(StepState.WAITING_USER, state(c, "x"))
        assertEquals(listOf(Triple(c, 1, null)), holders("env-x:Printer"))
        assertEquals(1, resourceRow("env-x:Printer").inUse)
    }

    @Test
    fun aHoldsStillRunningBReleasesItCAcquiresItAsOwnLaterReleaseIsSkippedAndCKeepsIt() {
        setup()
        val a = run(oneStep("wf-a", listOf(cmd("Acquire", "Printer"), cmd("Release", "Printer")), park = true))
        assertEquals(StepState.WAITING_USER, state(a, "x"))
        run(oneStep("wf-b", listOf(cmd("Release", "Printer"))))
        assertEquals(emptyList<Any>(), holders("env-x:Printer"))
        val c = run(oneStep("wf-c", listOf(cmd("Acquire", "Printer")), park = true))
        assertEquals(listOf(Triple(c, 1, null)), holders("env-x:Printer"))

        submit(a, "x", idx = 0)
        assertEquals("completed", status(a))
        assertEquals(JsonArray(emptyList()), engineState(a)["envHoldsRevoked"])
        assertEquals(listOf(Triple(c, 1, null)), holders("env-x:Printer"))
        assertEquals(1, resourceRow("env-x:Printer").inUse)
    }

    @Test
    fun countPoolAForeignReleaseConsumesHolderRowsOldestFirstDecrementingReleasingMoreThanIsHeldEmptiesThemAll() {
        setup()
        val a = run(oneStep("wf-a", listOf(cmd("Acquire Pool Amount", "Slots", """"amount":3"""))))
        val d = run(oneStep("wf-d", listOf(cmd("Acquire Pool Amount", "Slots", """"amount":2"""))))
        assertEquals(listOf(Triple(a, 3, null), Triple(d, 2, null)), holders("env-x:Slots"))
        assertEquals(5, resourceRow("env-x:Slots").inUse)

        run(oneStep("wf-b4", listOf(cmd("Release Pool Amount", "Slots", """"amount":4"""))))
        assertEquals(listOf(Triple(d, 1, null)), holders("env-x:Slots"))
        assertEquals(1, resourceRow("env-x:Slots").inUse)

        run(oneStep("wf-b9", listOf(cmd("Release Pool Amount", "Slots", """"amount":9"""))))
        assertEquals(emptyList<Any>(), holders("env-x:Slots"))
        assertEquals(0, resourceRow("env-x:Slots").inUse)
    }

    @Test
    fun countPoolAPartlyTakenOverHoldLeavesAMarkerForTheTakenPartOnly() {
        setup()
        val a = run(oneStep("wf-a", listOf(cmd("Acquire Pool Amount", "Slots", """"amount":5"""), cmd("Release Pool Amount", "Slots", """"amount":5""")), park = true))
        assertEquals(listOf(Triple(a, 5, null)), holders("env-x:Slots"))

        run(oneStep("wf-b", listOf(cmd("Release Pool Amount", "Slots", """"amount":3"""))))
        assertEquals(listOf(Triple(a, 2, null)), holders("env-x:Slots"))
        assertEquals(2, resourceRow("env-x:Slots").inUse)

        // A's next hydration: the row shrank 5 -> 2, a PARTIAL revocation.
        val deps = EngineDeps(clock, GraalScriptRunner(), UnsupportedActionGateway, ZoneOffset.UTC, null)
        store.transaction {
            val ctx = WorkflowContext.open(this, instance(a)!!, deps)
            assertEquals(listOf(hold("env-x:Slots", "x", 2)), holdsOf(ctx.state.envHolds))
            assertEquals(listOf(hold("env-x:Slots", "x", 3)), holdsOf(ctx.state.envHoldsRevoked))
        }

        val c = run(oneStep("wf-c", listOf(cmd("Acquire Pool Amount", "Slots", """"amount":3""")), park = true))
        assertEquals(5, resourceRow("env-x:Slots").inUse)

        submit(a, "x", idx = 0)
        assertEquals("completed", status(a))
        assertEquals(listOf(Triple(c, 3, null)), holders("env-x:Slots"))
        assertEquals(3, resourceRow("env-x:Slots").inUse)
    }

    @Test
    fun namedPoolAForeignReleaseOfBay2TakesOverOnlyTheRowHoldingBay2() {
        setup()
        val order = { v: String -> """"value_property_specifications":[{"name":"Order","entries":[{"name":"Bay","value":"$v"}]}]""" }
        val a = run(oneStep("wf-a", listOf(cmd("Acquire", "Bays", """"target":"Order.Bay"""")), extra = order("")))
        val d = run(oneStep("wf-d", listOf(cmd("Acquire", "Bays", """"target":"Order.Bay"""")), extra = order("")))
        assertEquals(listOf(Triple(a, 1, "Bay 1"), Triple(d, 1, "Bay 2")), holders("env-x:Bays"))

        run(oneStep("wf-b", listOf(cmd("Release", "Bays", """"target":"Order.Bay"""")), extra = order("Bay 2")))
        assertEquals(listOf(Triple(a, 1, "Bay 1")), holders("env-x:Bays"))
        assertEquals(listOf("Bay 2"), resourceRow("env-x:Bays").availableNames)
    }

    @Test
    fun aWorkflowTierResourceIsUnchangedItNeverReachesTheRegistryAndDiesWithItsInstance() {
        setup()
        val spec = wf(
            "wf-ink",
            listOf(step("s1", "START"), step("x", "MATH", """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Ink"}]"""), step("e1", "END")),
            listOf(conn("s1", "x"), conn("x", "e1")),
            """"resource_property_specifications":[{"name":"Ink","resource_type":"binary exclusive use"}]""",
        )
        val a = run(spec)
        assertEquals("completed", status(a))
        assertEquals(emptyList<Any>(), holds(a))
        assertEquals(emptyList<Any>(), holdersOf(a))
    }

    private fun holdsOf(a: JsonArray): List<List<Any?>> = a.map { e ->
        val o = e as kotlinx.serialization.json.JsonObject
        listOf(
            (o["name"] as kotlinx.serialization.json.JsonPrimitive).content, (o["stepOid"] as kotlinx.serialization.json.JsonPrimitive).content,
            o.int("amount"), (o["heldName"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content,
        )
    }
}
