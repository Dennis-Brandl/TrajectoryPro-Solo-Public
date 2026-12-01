package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Design §5.2 / Review Focus 4: the environment-tier registry is shared by every run on the
 * device, keyed by environment oid; the first import sets the count and names, and a re-import of the same type
 * keeps them (reference 78c5cb9b) along with holds and waiters; the D.4.5 verbs work through the engine API.
 */
internal class EnvResourceSharingTest : EngineTestBase() {
    private val envPrinter = """{"local_id":"env-lib","oid":"env-p","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Printer","resource_type":"binary exclusive use"}]}"""
    private fun envPool(limit: Int, version: String = "1.0.0") =
        """{"local_id":"env-pool-lib","oid":"env-pool","version":"$version","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Pool","resource_type":"binary shared use with pool limits","use_limit":$limit}]}"""
    private val printer = "env-p:Printer"
    private val poolKey = "env-pool:Pool"

    private fun cmd(type: String, name: String, env: String) = """{"command_type":"$type","resource_name":"$name","resource_source_oid":"$env"}"""

    /** START -> hold (screen; Acquire + Release Printer) -> write (SCRIPT: Result.Who = Who) -> END. */
    private val shareSpec = wf(
        "wf-share",
        listOf(
            step("s1", "START"),
            step("hold", "USER_INTERACTION", """"resource_command_specifications":[${cmd("Acquire", "Printer", "env-p")},${cmd("Release", "Printer", "env-p")}]"""),
            step("write", "SCRIPT", """"script_config":{"source":"output.who = who;"},"input_parameter_specifications":[{"id":"who","default_value":"Who","value_type":"property"}],"output_parameter_specifications":[{"id":"who","target":"Result.Who"}]"""),
            step("e1", "END"),
        ),
        listOf(conn("s1", "hold"), conn("hold", "write"), conn("write", "e1")),
        """"environment_specifications":[$envPrinter],"starting_parameter_specifications":[{"id":"Who","default_value":""}]""",
    )

    @Test
    fun twoInstancesShareOneExclusiveEnvironmentResourceTheSecondAcquiresWithinTheSamePumpAfterTheFirstCompletes() {
        importEnv(envPrinter)
        val a = run(shareSpec, mapOf("Who" to "A"))
        val b = run(shareSpec, mapOf("Who" to "B"))

        assertEquals(StepState.WAITING_USER, state(a, "hold"))
        assertEquals(StepState.READY, state(b, "hold"), "the second run's step stays waiting")
        assertEquals(listOf("WAITING" to null), traceOf(b, "hold"))
        assertEquals(listOf(b to "hold"), waiterRows().map { it.instanceId to it.stepOid })
        assertEquals(listOf(a to "hold"), holderRows(printer).map { it.instanceId to it.stepOid })

        assertTrue(engine.submit(a, "hold", UserAction("submit")) is SubmitOutcome.Accepted)
        assertEquals("completed", status(a))
        assertEquals(StepState.READY, state(b, "hold"), "not resumed before the pump")

        engine.pumpUntilQuiet() // ONE pump: B consumes the handed-off grant
        assertEquals(StepState.WAITING_USER, state(b, "hold"))
        assertEquals(listOf("WAITING" to null, "EXECUTING" to null), traceOf(b, "hold"))
        assertEquals(listOf(b to "hold"), holderRows(printer).map { it.instanceId to it.stepOid })
        assertEquals(emptyList<Any>(), waiterRows())
        assertEquals(1, resourceRow(printer).inUse)

        submit(b, "hold")
        assertEquals("completed", status(b))
        assertEquals(0, resourceRow(printer).inUse)

        val pa = props(a); val pb = props(b)
        assertEquals("A", pa["Who"]); assertEquals("A", pa["Result.Who"])
        assertEquals("B", pb["Who"]); assertEquals("B", pb["Result.Who"])
        assertFalse("B" in pa.values, "A's properties contain only A's writes: $pa")
        assertFalse("A" in pb.values, "B's properties contain only B's writes: $pb")
    }

    private fun poolPark(oid: String) = wf(
        oid,
        listOf(step("s1", "START"), step("ui", "USER_INTERACTION", """"resource_command_specifications":[${cmd("Acquire", "Pool", "env-pool")},${cmd("Release", "Pool", "env-pool")}]"""), step("e1", "END")),
        listOf(conn("s1", "ui"), conn("ui", "e1")),
        """"environment_specifications":[${envPool(2)}]""",
    )

    @Test
    fun reImportWithTheSameTypeKeepsTheCountHoldsAndWaitersAndIsNoConflict() {
        importEnv(envPool(2))
        val a = run(poolPark("wf-a"))
        val b = run(poolPark("wf-b"))
        val c = run(poolPark("wf-c"))
        assertEquals(2, resourceRow(poolKey).inUse)
        assertEquals(listOf(c), waiterRows().map { it.instanceId }, "limit 2 is full")

        // Reference 78c5cb9b: after the first load the count is the device's own; a re-import does not change it.
        val result = importEnv(envPool(1, "2.0.0"))
        assertEquals(emptyList<Any>(), result.conflicts, "a different count on the same type is no conflict")
        assertEquals(emptyList<String>(), result.warnings)
        val row = resourceRow(poolKey)
        assertEquals(2, row.useLimit, "the count is kept")
        assertEquals(2, row.inUse, "holds kept")
        assertEquals(listOf(a, b), holderRows(poolKey).map { it.instanceId })
        assertEquals(listOf(c), waiterRows().map { it.instanceId }, "the waiter is kept")
        assertEquals("2.0.0", registry().definitions["env-pool"]!!.version, "the stored definition follows the latest import")
        assertEquals(
            "1",
            (registry().definitions["env-pool"]!!.resources.single()["use_limit"] as kotlinx.serialization.json.JsonPrimitive).content,
            "the imported value is kept as the definition's own (Designer's value on the Resources screen)",
        )

        submit(a, "ui")
        assertEquals(StepState.WAITING_USER, state(c, "ui"), "limit 2 still: the freed unit goes to the waiter")
        assertEquals(listOf(b, c), holderRows(poolKey).map { it.instanceId })
    }

    @Test
    fun reImportWithTheSameTypeKeepsANamedPoolsNames() {
        val bays = "env-n:Bays"
        fun envBays(version: String, names: String) =
            """{"local_id":"env-n-lib","oid":"env-n","version":"$version","last_modified_date":"2026-01-01","included_actions":[],""" +
                """"resource_property_specifications":[{"name":"Bays","resource_type":"named pool","names":[$names]}]}"""
        importEnv(envBays("1.0.0", "\"A\",\"B\""))
        // As a capacity change on this device leaves it: C added, B taken by a run.
        editRegistry {
            copy(resources = resources + (bays to resources.getValue(bays).copy(poolNames = listOf("A", "B", "C"), availableNames = listOf("A", "C"), capacitySetAt = 5L)))
        }
        val result = importEnv(envBays("2.0.0", "\"A\",\"D\""))
        assertEquals(emptyList<Any>(), result.conflicts)
        val row = resourceRow(bays)
        assertEquals(listOf("A", "B", "C"), row.poolNames)
        assertEquals(listOf("A", "C"), row.availableNames)
        assertEquals(5L, row.capacitySetAt, "the change stamp stays")
    }

    @Test
    fun aDescriptionChangeOnTheSameTypeIsAConflictThatLeavesTheCountOut() {
        importEnv(envPool(2).replace("\"use_limit\":2", "\"use_limit\":2,\"description\":\"old\""))
        val r = importEnv(envPool(4, "2.0.0").replace("\"use_limit\":4", "\"use_limit\":4,\"description\":\"new\""))
        val conflict = r.conflicts.single()
        assertEquals("binary shared use with pool limits, \"old\"", conflict.previous)
        assertEquals("binary shared use with pool limits, \"new\"", conflict.incoming)
        assertEquals(
            "Resource \"Pool\" of environment \"env-pool\" was declared as (binary shared use with pool limits, \"old\") and is now declared by " +
                "\"env-pool-lib\" v2.0.0 as (binary shared use with pool limits, \"new\"). The newer description is used; the count, " +
                "shares and names on this device are kept, and so are holds and waiters.",
            conflict.message,
        )
        assertEquals(listOf(conflict.message), r.warnings)
        assertEquals("new", resourceRow(poolKey).description)
        assertEquals(2, resourceRow(poolKey).useLimit)
    }

    @Test
    fun importWarnsAndSkipsAnUnknownResourceType() {
        val w = importEnv("""{"local_id":"e","oid":"env-bad","version":"1","last_modified_date":"2026-01-01","resource_property_specifications":[{"name":"X","resource_type":"binary exclusiv use"},{"name":"Y","resource_type":"sync"}]}""")
        assertEquals(listOf("Resource \"X\" was not loaded: unknown resource_type \"binary exclusiv use\"."), w.warnings)
        assertEquals(emptyList<Any>(), w.conflicts)
        assertEquals(setOf("env-bad:Y"), registry().resources.keys)
    }

    @Test
    fun aTypeChangeIsReportedAsAConflict() {
        importEnv(envPrinter)
        val r = importEnv(envPrinter.replace("binary exclusive use", "countable use with pool limits\",\"use_limit\":3,\"x\":\""))
        assertEquals("binary exclusive use", r.conflicts.single().previous)
        assertEquals("countable use with pool limits, use_limit 3", r.conflicts.single().incoming)
        assertEquals(ResourceType.COUNTABLE, resourceRow(printer).resourceType)
        assertEquals(3, resourceRow(printer).useLimit, "a type change takes the imported count")
        assertTrue(
            r.conflicts.single().message.endsWith(
                "The latest import now owns it; holds and waiters are kept. Its type changed, so its count, shares and names " +
                    "were reset to the values in the imported definition.",
            ),
            r.conflicts.single().message,
        )
    }

    @Test
    fun aTypeChangeClearsTheCapacityStamp() {
        importEnv(envPool(2))
        editRegistry { copy(resources = resources + (poolKey to resources.getValue(poolKey).copy(useLimit = 7, capacitySetAt = 5L))) }
        importEnv(envPool(3, "2.0.0").replace("binary shared use with pool limits", "countable use with pool limits"))
        assertEquals(3, resourceRow(poolKey).useLimit)
        assertEquals(null, resourceRow(poolKey).capacitySetAt)
    }

    @Test
    fun releaseHolderHandsTheUnitToTheQueuedRunTracesTheFormerHolderAndLogsTheVerb() {
        importEnv(envPrinter)
        val a = run(shareSpec, mapOf("Who" to "A"))
        val b = run(shareSpec, mapOf("Who" to "B"))
        val holder = holderRows(printer).single()

        val result = engine.releaseHolder(printer, holder.id, actor = "dennis")
        assertEquals(setOf(a, b), result.affectedInstanceIds.toSet())
        assertEquals(listOf(b to true), waiterRows().map { it.instanceId to it.granted })
        assertEquals(emptyList<Any>(), holderRows(printer).filter { it.instanceId == a })
        assertTrue(traceErrors(a).any { it.first == "hold" && it.second == "OPERATOR" && it.third == "release-holder \"$printer\" amount 1 [by dennis]" })
        val log = registry().log.single()
        assertEquals("release-holder", log.verb); assertEquals(printer, log.key); assertEquals("dennis", log.actor)

        pump()
        assertEquals(StepState.WAITING_USER, state(b, "hold"))
        // A's own Release is absorbed by its revoked marker: B keeps the unit.
        submit(a, "hold")
        assertEquals("completed", status(a))
        assertEquals(1, resourceRow(printer).inUse)
        assertEquals(listOf(b), holderRows(printer).map { it.instanceId })
    }

    @Test
    fun cancelWaiterFailsTheBlockedStepInBandAndClearSyncRefusesANonSyncResource() {
        importEnv(envPrinter)
        run(shareSpec, mapOf("Who" to "A"))
        val b = run(shareSpec, mapOf("Who" to "B"))
        val w = waiterRows().single()

        engine.cancelWaiter(printer, w.id)
        assertEquals(emptyList<Any>(), waiterRows())
        pump()
        assertEquals(StepState.ERRORED, state(b, "hold"))
        assertEquals("Resource \"Printer\": wait cancelled by an operator", row(b, "hold")!!.error)
        assertEquals("errored", status(b))

        val e = assertThrows<ResourceVerbException> { engine.clearSync(printer) }
        assertEquals("NOT_A_SYNC_RESOURCE", e.code)
        assertEquals("RESOURCE_NOT_FOUND", assertThrows<ResourceVerbException> { engine.resetResource("env-p:Nope") }.code)
    }

    @Test
    fun resetDropsTheHolderRowsAndGrantsThePreservedQueue() {
        importEnv(envPrinter)
        val a = run(shareSpec, mapOf("Who" to "A"))
        val b = run(shareSpec, mapOf("Who" to "B"))
        engine.resetResource(printer)
        assertEquals(1, resourceRow(printer).inUse, "re-granted to the queued run")
        assertEquals(listOf(b to true), waiterRows().map { it.instanceId to it.granted })
        assertEquals(emptyList<Any>(), holderRows(printer))
        assertTrue(traceErrors(a).any { it.second == "OPERATOR" && it.third!!.startsWith("reset \"$printer\" — hold dropped by an operator") })
        pump()
        assertEquals(StepState.WAITING_USER, state(b, "hold"))
    }
}
