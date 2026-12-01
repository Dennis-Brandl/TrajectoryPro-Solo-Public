package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.EngineDeps
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.UnsupportedActionGateway
import com.trajectorypro.solo.engine.core.WorkflowContext
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/env-resources-cancel.test.ts, every case: an operator-cancelled wait
 * is delivered in band (the blocked step fails ERROR on its next pump, TRY-catchable), a granted
 * token is not mistaken for a cancelled one, and the environment Release is guarded by the
 * revoked-hold markers (exact/any, interleaved; by amount; as a multiset; cleared at terminal).
 * Where the reference reduces an operator verb "to its registry effect" by editing tables, the
 * test edits the registry document the same way ([editRegistry]).
 */
internal class EnvResourcesCancelTest : EngineTestBase() {
    private val envPrinter = """{"local_id":"env-printer-lib","oid":"env-printer","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Printer","resource_type":"binary exclusive use"}]}"""
    private val envSlots = """{"local_id":"env-slots-lib","oid":"env-slots","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Slots","resource_type":"countable use with pool limits","use_limit":3}]}"""
    private val envPool = """{"local_id":"env-pool-lib","oid":"env-pool","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Pool","resource_type":"binary shared use with pool limits","use_limit":2}]}"""
    private val printer = "env-printer:Printer"
    private val slotsKey = "env-slots:Slots"
    private val poolKey = "env-pool:Pool"

    private fun pcmd(type: String) = """{"command_type":"$type","resource_name":"Printer","resource_source_oid":"env-printer"}"""
    private fun poolCmd(type: String, amount: Int) = """{"command_type":"$type","resource_name":"Slots","resource_source_oid":"env-slots","amount":$amount}"""
    private fun binCmd(type: String) = """{"command_type":"$type","resource_name":"Pool","resource_source_oid":"env-pool"}"""
    private fun cmds(vararg c: String) = """"resource_command_specifications":[${c.joinToString(",")}]"""
    private fun envOf(e: String) = """"environment_specifications":[$e]"""

    private fun acquirePark(oid: String = "wf-acquire-park") = wf(
        oid, listOf(step("s1", "START"), step("ui", "USER_INTERACTION", cmds(pcmd("Acquire"))), step("e1", "END")),
        listOf(conn("s1", "ui"), conn("ui", "e1")), envOf(envPrinter),
    )
    private val acquireReleasePark = wf(
        "wf-acquire-release-park", listOf(step("s1", "START"), step("ui", "USER_INTERACTION", cmds(pcmd("Acquire"), pcmd("Release"))), step("e1", "END")),
        listOf(conn("s1", "ui"), conn("ui", "e1")), envOf(envPrinter),
    )
    private val acquireHoldReleaseLater = wf(
        "wf-acquire-hold-release-later",
        listOf(step("s1", "START"), step("acq", "MATH", cmds(pcmd("Acquire"))), step("ui", "USER_INTERACTION"),
            step("rel", "MATH", cmds(pcmd("Release"))), step("e1", "END")),
        listOf(conn("s1", "acq"), conn("acq", "ui"), conn("ui", "rel"), conn("rel", "e1")), envOf(envPrinter),
    )
    private val poolAcquireReleaseThrice = wf(
        "wf-pool-release-thrice",
        listOf(step("s1", "START"), step("acq", "MATH", cmds(poolCmd("Acquire Pool Amount", 3))), step("ui", "USER_INTERACTION"),
            step("r1", "MATH", cmds(poolCmd("Release Pool Amount", 1))), step("r2", "MATH", cmds(poolCmd("Release Pool Amount", 1))),
            step("r3", "MATH", cmds(poolCmd("Release Pool Amount", 1))), step("e1", "END")),
        listOf(conn("s1", "acq"), conn("acq", "ui"), conn("ui", "r1"), conn("r1", "r2"), conn("r2", "r3"), conn("r3", "e1")), envOf(envSlots),
    )
    private val poolPark = wf(
        "wf-pool-park", listOf(step("s1", "START"), step("ui", "USER_INTERACTION", cmds(poolCmd("Acquire Pool Amount", 3))), step("e1", "END")),
        listOf(conn("s1", "ui"), conn("ui", "e1")), envOf(envSlots),
    )
    private val grabPrinter = wf(
        "wf-grab-printer", listOf(step("s1", "START"), step("grab", "MATH", cmds(pcmd("Acquire"))), step("e1", "END")),
        listOf(conn("s1", "grab"), conn("grab", "e1")), envOf(envPrinter),
    )
    private val grabWithCatch = wf(
        "wf-grab-catch",
        listOf(step("s1", "START"),
            step("grab", "SCRIPT", """"script_config":{"source":"// no-op"},${cmds(pcmd("Acquire"))},"try_specifications":[{"mode":"ERROR","catch_id":"c1"}]"""),
            step("catch", "CATCH", """"catch_id":"c1","output_parameter_specifications":[{"id":"Message","target":"FailureContext.Message"}]"""),
            step("r1", "RETURN", """"return_config":{"command":"COMPLETE"}"""), step("e1", "END")),
        listOf(conn("s1", "grab"), conn("grab", "e1"), conn("catch", "r1")),
        """${envOf(envPrinter)},"value_property_specifications":[{"name":"FailureContext","entries":[{"name":"Message","value":""}]}]""",
    )
    private val cancelError = "Resource \"Printer\": wait cancelled by an operator"

    private fun waiterPairs() = waiterRows().map { it.instanceId to it.granted }

    /** Holder parked on Printer, contender queued behind it — the registry has one waiter row. */
    private fun holderAndQueuedContender(contender: kotlinx.serialization.json.JsonElement): Pair<String, String> {
        importEnv(envPrinter)
        val h = run(acquirePark())
        val c = run(contender)
        assertEquals(listOf(c to false), waiterPairs())
        return h to c
    }

    /** The operator's release-holder reduced to its registry effect: [holderRowIds] go, [grantee]'s waiter row is granted. */
    private fun operatorReleaseHolder(holderRowIds: (List<com.trajectorypro.solo.engine.store.EnvHolderRow>) -> List<Long>, grantee: String) = editRegistry {
        val ids = holderRowIds(holders).toSet()
        copy(holders = holders.filter { it.id !in ids }, waiters = waiters.map { if (it.instanceId == grantee) it.copy(granted = true) else it })
    }

    @Test
    fun aWaiterRowDeletedOutOfBandFailsTheBlockedStepAsAnUncaughtErrorOnTheNextPump() {
        val (holder, contender) = holderAndQueuedContender(grabPrinter)
        editRegistry { copy(waiters = emptyList()) }
        pump()

        assertEquals(StepState.ERRORED, state(contender, "grab"))
        assertEquals(cancelError, row(contender, "grab")!!.error)
        assertEquals("errored", status(contender))
        assertTrue(traceErrors(contender).any { it.second == "ERRORED" && it.third == cancelError })
        assertEquals(StepState.WAITING_USER, state(holder, "ui"))
        assertEquals("running", status(holder))
        assertEquals(1, resourceRow(printer).inUse)
        assertEquals(listOf(holder to "ui"), holderRows().map { it.instanceId to it.stepOid })
    }

    @Test
    fun aCancelledWaitRoutesThroughAStepLevelTryOfModeError() {
        val (_, contender) = holderAndQueuedContender(grabWithCatch)
        editRegistry { copy(waiters = emptyList()) }
        pump()

        assertEquals("completed", status(contender))
        assertEquals(cancelError, props(contender)["FailureContext.Message"])
        val trace = allTrace(contender)
        assertTrue(trace.any { it.first == "catch" })
        assertTrue(trace.any { it.first == "grab" && it.second == "IDLE" })
        assertFalse(trace.any { it.first == "grab" && it.second == "ERRORED" })
        assertEquals(StepState.COMPLETED, state(contender, "grab"))
    }

    @Test
    fun aGrantedButUnconsumedTokenIsNotTreatedAsCancelled() {
        val (_, contender) = holderAndQueuedContender(grabPrinter)
        editRegistry { copy(waiters = waiters.map { it.copy(granted = true) }) }
        pump()
        assertEquals("completed", status(contender))
        assertNotEquals(StepState.ERRORED, state(contender, "grab") ?: StepState.COMPLETED)
    }

    @Test
    fun aHolderWhoseRowAnOperatorDeletedDoesNotDoubleReleaseOnItsOwnRelease() {
        importEnv(envPrinter)
        val holder = run(acquireReleasePark)
        val contender = run(acquirePark())
        assertEquals(1, holdersOf(holder).size)

        operatorReleaseHolder({ hs -> hs.filter { it.instanceId == holder }.map { it.id } }, contender)
        pump()
        assertEquals(StepState.WAITING_USER, state(contender, "ui"))

        submit(holder, "ui", idx = 0)
        assertEquals(1, resourceRow(printer).inUse)
        assertEquals(listOf(contender to "ui"), holderRows().map { it.instanceId to it.stepOid })
        assertEquals(emptyList<Any>(), waiterRows())
        assertEquals("completed", status(holder))
        assertEquals(StepState.WAITING_USER, state(contender, "ui"))
    }

    @Test
    fun aCrossStepReleaseIsGuardedByTheRevokedHoldMarker() {
        importEnv(envPrinter)
        val holder = run(acquireHoldReleaseLater)
        assertEquals(StepState.WAITING_USER, state(holder, "ui"))
        assertEquals(listOf("acq"), holdersOf(holder).map { it.stepOid })
        val contender = run(acquirePark())

        operatorReleaseHolder({ hs -> hs.filter { it.instanceId == holder }.map { it.id } }, contender)
        pump()
        assertEquals(StepState.WAITING_USER, state(contender, "ui"))

        submit(holder, "ui", idx = 0)
        assertEquals(1, resourceRow(printer).inUse)
        assertEquals(listOf(contender to "ui"), holderRows().map { it.instanceId to it.stepOid })
        assertEquals(emptyList<Any>(), waiterRows())
        assertEquals("completed", status(holder))
        assertEquals(StepState.WAITING_USER, state(contender, "ui"))
    }

    @Test
    fun aRevokedMarkerIsConsumedByAmountThreePartialPoolReleasesFreeNothing() {
        importEnv(envSlots)
        val holder = run(poolAcquireReleaseThrice)
        assertEquals(3, resourceRow(slotsKey).inUse)
        assertEquals(listOf("acq" to 3), holdersOf(holder).map { it.stepOid to it.amount })
        val contender = run(poolPark)

        operatorReleaseHolder({ hs -> hs.filter { it.instanceId == holder }.map { it.id } }, contender)
        pump()
        assertEquals(StepState.WAITING_USER, state(contender, "ui"))

        submit(holder, "ui", idx = 0)
        assertEquals(3, resourceRow(slotsKey).inUse)
        assertEquals(listOf(Triple(contender, "ui", 3)), holderRows().map { Triple(it.instanceId, it.stepOid, it.amount) })
        assertEquals(emptyList<Any>(), waiterRows())
        assertEquals("completed", status(holder))
        assertEquals(StepState.WAITING_USER, state(contender, "ui"))
    }

    // ── I1 / I2 / §12.5 item 10 ──

    private val twoBranchHold = wf(
        "wf-two-branch-hold",
        listOf(step("s1", "START"), step("p", "PARALLEL"),
            step("ui-a", "USER_INTERACTION", cmds(binCmd("Acquire"), binCmd("Release"))),
            step("ui-b", "USER_INTERACTION", cmds(binCmd("Acquire"), binCmd("Release"))),
            step("wa", "WAIT ALL"), step("e1", "END")),
        listOf(conn("s1", "p"), conn("p", "ui-a"), conn("p", "ui-b"), conn("ui-a", "wa"), conn("ui-b", "wa"), conn("wa", "e1")), envOf(envPool),
    )
    private val twoBranchPark = wf(
        "wf-two-branch-park",
        listOf(step("s1", "START"), step("p", "PARALLEL"),
            step("ui-a", "USER_INTERACTION", cmds(binCmd("Acquire"))), step("ui-b", "USER_INTERACTION", cmds(binCmd("Acquire"))),
            step("wa", "WAIT ALL"), step("e1", "END")),
        listOf(conn("s1", "p"), conn("p", "ui-a"), conn("p", "ui-b"), conn("ui-a", "wa"), conn("ui-b", "wa"), conn("wa", "e1")), envOf(envPool),
    )
    private val doubleHold = wf(
        "wf-double-hold",
        listOf(step("s1", "START"), step("acq", "MATH", cmds(binCmd("Acquire"), binCmd("Acquire"))),
            step("ui", "USER_INTERACTION", cmds(binCmd("Release"), binCmd("Release"))), step("e1", "END")),
        listOf(conn("s1", "acq"), conn("acq", "ui"), conn("ui", "e1")), envOf(envPool),
    )
    private fun poolParkSpec(oid: String) = wf(
        oid, listOf(step("s1", "START"), step("ui", "USER_INTERACTION", cmds(binCmd("Acquire"))), step("e1", "END")),
        listOf(conn("s1", "ui"), conn("ui", "e1")), envOf(envPool),
    )

    /** pumpUntilQuiet stops at the first cycle that only rotates a blocked instance; drain with one pump per blocked instance plus one. */
    private fun pumpAll(rounds: Int = 3) = repeat(rounds) { pump() }

    private fun holderPairsSortedByStep() = holderRows().map { it.instanceId to it.stepOid }.sortedBy { it.second }

    private data class Three(val holder: String, val c1: String, val c2: String)

    private fun poolHolderAndTwoContenders(holderSpec: kotlinx.serialization.json.JsonElement): Three {
        importEnv(envPool)
        val holder = engine.createInstance(holderSpec, emptyMap()); pumpAll()
        assertEquals(2, resourceRow(poolKey).inUse)
        val c1 = engine.createInstance(poolParkSpec("wf-pool-park-1"), emptyMap()); pumpAll()
        val c2 = engine.createInstance(poolParkSpec("wf-pool-park-2"), emptyMap()); pumpAll()
        assertEquals(listOf(c1 to false, c2 to false), waiterPairs())
        return Three(holder, c1, c2)
    }

    private fun operatorReleaseHolderRow(rowId: Long, grantee: String) {
        editRegistry { copy(holders = holders.filter { it.id != rowId }, waiters = waiters.map { if (it.instanceId == grantee) it.copy(granted = true) else it }) }
        pumpAll()
        assertEquals(StepState.WAITING_USER, state(grantee, "ui"))
    }

    @Test
    fun i1ARevokedMarkerForThisStepOutranksALiveHoldOfTheSameResourceOnAnotherStep() {
        val (holder, c1, c2) = poolHolderAndTwoContenders(twoBranchHold)
        assertEquals(StepState.WAITING_USER, state(holder, "ui-a")); assertEquals(StepState.WAITING_USER, state(holder, "ui-b"))
        val held = holdersOf(holder)
        assertEquals(listOf("ui-a", "ui-b"), held.map { it.stepOid }.sorted())
        operatorReleaseHolderRow(held.first { it.stepOid == "ui-a" }.id, c1)

        engine.submit(holder, "ui-a", com.trajectorypro.solo.engine.core.UserAction("submit"), 0); pumpAll()

        assertEquals(2, resourceRow(poolKey).inUse)
        assertEquals(listOf(c1 to "ui", holder to "ui-b"), holderPairsSortedByStep())
        assertEquals(listOf(c2 to false), waiterPairs())
        assertEquals(StepState.WAITING_USER, state(holder, "ui-b"))
        assertEquals("running", status(holder))
    }

    @Test
    fun i2TwoIdenticalHoldsOnOneStepAreDiffedAsAMultisetOneRevokedRowLeavesOneMarker() {
        val (holder, c1, c2) = poolHolderAndTwoContenders(doubleHold)
        assertEquals(StepState.WAITING_USER, state(holder, "ui"))
        val held = holdersOf(holder)
        assertEquals(listOf("acq" to 1, "acq" to 1), held.map { it.stepOid to it.amount })
        operatorReleaseHolderRow(held[0].id, c1)

        engine.submit(holder, "ui", com.trajectorypro.solo.engine.core.UserAction("submit"), 0); pumpAll()

        assertEquals(2, resourceRow(poolKey).inUse)
        assertEquals(listOf(c1 to "ui", c2 to "ui"), holderPairsSortedByStep().sortedBy { if (it.first == c1) 0 else 1 })
        assertEquals(emptyList<Any>(), waiterRows())
        assertEquals("completed", status(holder))
        assertEquals(StepState.WAITING_USER, state(c2, "ui"))
    }

    @Test
    fun aTerminalInstanceClearsItsRevokedMarkersButKeepsItsLiveHold() {
        val (holder, c1, c2) = poolHolderAndTwoContenders(twoBranchPark)
        operatorReleaseHolderRow(holdersOf(holder).first { it.stepOid == "ui-a" }.id, c1)

        engine.submit(holder, "ui-a", com.trajectorypro.solo.engine.core.UserAction("submit"), 0); pumpAll()
        assertEquals(listOf(hold(poolKey, "ui-a")), holds(holder, "envHoldsRevoked"))

        engine.submit(holder, "ui-b", com.trajectorypro.solo.engine.core.UserAction("submit"), 1); pumpAll()
        assertEquals("completed", status(holder))
        assertEquals(listOf(hold(poolKey, "ui-b")), holds(holder))
        assertEquals(emptyList<Any>(), holds(holder, "envHoldsRevoked"))
        assertEquals(2, resourceRow(poolKey).inUse)
        assertEquals(listOf(c1 to "ui", holder to "ui-b"), holderPairsSortedByStep())
        assertEquals(listOf(c2 to false), waiterPairs())
    }

    // ── R1 / R2 / R3 ──

    @Test
    fun r1ASecondRevocationOfTheSameStepsIdenticalHoldRecordsASecondMarker() {
        val (holder, c1, c2) = poolHolderAndTwoContenders(doubleHold)
        val held = holdersOf(holder)
        assertEquals(listOf("acq" to 1, "acq" to 1), held.map { it.stepOid to it.amount })
        operatorReleaseHolderRow(held[0].id, c1)

        // A hydration + persist of the holder between the two revocations.
        val deps = EngineDeps(clock, GraalScriptRunner(), UnsupportedActionGateway, ZoneOffset.UTC, null)
        store.transaction { WorkflowContext.open(this, instance(holder)!!, deps).persist() }
        assertEquals(listOf(hold(poolKey, "acq")), holds(holder, "envHoldsRevoked"))
        assertEquals(listOf(hold(poolKey, "acq")), holds(holder))

        val stillHeld = holdersOf(holder)
        assertEquals(1, stillHeld.size)
        operatorReleaseHolderRow(stillHeld[0].id, c2)

        engine.submit(holder, "ui", com.trajectorypro.solo.engine.core.UserAction("submit"), 0); pumpAll()
        assertEquals(2, resourceRow(poolKey).inUse)
        assertEquals(setOf(c1 to "ui", c2 to "ui"), holderRows().map { it.instanceId to it.stepOid }.toSet())
        assertEquals(emptyList<Any>(), waiterRows())
        assertEquals("completed", status(holder))
    }

    private val twoBranchSplit = wf(
        "wf-two-branch-split",
        listOf(step("s1", "START"), step("p", "PARALLEL"),
            step("acq-a", "MATH", cmds(binCmd("Acquire"))), step("ui-a", "USER_INTERACTION", cmds(binCmd("Release"))),
            step("acq-b", "MATH", cmds(binCmd("Acquire"))), step("ui-b", "USER_INTERACTION", cmds(binCmd("Release"))),
            step("wa", "WAIT ALL"), step("e1", "END")),
        listOf(conn("s1", "p"), conn("p", "acq-a"), conn("p", "acq-b"), conn("acq-a", "ui-a"), conn("acq-b", "ui-b"),
            conn("ui-a", "wa"), conn("ui-b", "wa"), conn("wa", "e1")),
        envOf(envPool),
    )

    @Test
    fun r2AnAnyStepRevokedMarkerOutranksAnotherStepsLiveLedgerEntry() {
        val (holder, c1, c2) = poolHolderAndTwoContenders(twoBranchSplit)
        assertEquals(StepState.WAITING_USER, state(holder, "ui-a")); assertEquals(StepState.WAITING_USER, state(holder, "ui-b"))
        val held = holdersOf(holder)
        assertEquals(listOf("acq-a", "acq-b"), held.map { it.stepOid }.sorted())
        operatorReleaseHolderRow(held.first { it.stepOid == "acq-a" }.id, c1)

        engine.submit(holder, "ui-a", com.trajectorypro.solo.engine.core.UserAction("submit"), 0); pumpAll()

        assertEquals(2, resourceRow(poolKey).inUse)
        assertEquals(listOf(holder to "acq-b", c1 to "ui"), holderPairsSortedByStep())
        assertEquals(listOf(c2 to false), waiterPairs())
        assertEquals(StepState.WAITING_USER, state(holder, "ui-b"))
        assertEquals("running", status(holder))
    }

    @Test
    fun r3ATerminalInstanceWhoseOnlyEnvStateIsARevokedMarkerStillClearsIt() {
        val (holder, contender) = holderAndQueuedContender(acquirePark("wf-acquire-park-2"))
        editRegistry { copy(holders = holders.filter { it.instanceId != holder }, waiters = waiters.map { if (it.instanceId == contender) it.copy(granted = true) else it }) }
        pump()
        assertEquals(StepState.WAITING_USER, state(contender, "ui"))

        submit(holder, "ui", idx = 0)
        assertEquals("completed", status(holder))
        assertEquals(emptyList<Any>(), holds(holder))
        assertEquals(JsonArray(emptyList()), engineState(holder)["envHoldsRevoked"])
        assertEquals(1, resourceRow(printer).inUse)
        assertEquals(listOf(contender to "ui"), holderRows().map { it.instanceId to it.stepOid })
        assertEquals(emptyList<Any>(), waiterRows())
    }
}
