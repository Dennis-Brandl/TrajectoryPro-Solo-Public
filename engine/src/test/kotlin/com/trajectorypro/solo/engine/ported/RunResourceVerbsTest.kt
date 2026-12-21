package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.ResourceVerbException
import com.trajectorypro.solo.engine.core.RunResource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Workflow-level resources seen and freed by hand (operator-verbs.ts `runInstanceResourceVerb`, workflow tier):
 * each run's own copy is listed while the run lives, and Release / Reset / Clear / Cancel wait act on it.
 */
internal class RunResourceVerbsTest : EngineTestBase() {
    private fun cmds(name: String, vararg types: String, extra: String = "") =
        """"resource_command_specifications":[${types.joinToString(",") { """{"command_type":"$it","resource_name":"$name"$extra}""" }}]"""

    /** `holder` takes [name] and waits for the user; `waiter` (a script) queues for it. */
    private fun twoBranches(
        resource: String, name: String, oid: String = "wf-run-res", extra: String = "", acquire: String = "Acquire", release: String = "Release",
    ) = wf(
        oid,
        listOf(step("s1", "START"), step("p1", "PARALLEL"),
            step("holder", "USER_INTERACTION", cmds(name, acquire, release, extra = extra)),
            step("waiter", "SCRIPT", """"script_config":{"source":"output.w = 'done';"},""" + cmds(name, acquire, release, extra = extra)),
            step("wa", "WAIT ALL"), step("e1", "END")),
        listOf(conn("s1", "p1"), conn("p1", "holder"), conn("p1", "waiter"), conn("holder", "wa"), conn("waiter", "wa"), conn("wa", "e1")),
        """"resource_property_specifications":[$resource]""",
    )

    private val press = """{"name":"Press","resource_type":"binary exclusive use"}"""

    private fun res(id: String, name: String): RunResource =
        engine.runResources().first { it.instanceId == id }.resources.first { it.name == name }

    private fun code(block: () -> Unit): String = assertThrows(ResourceVerbException::class.java) { block() }.code

    @Test
    fun aRunListsItsOwnResourcesWithTheirStateAndWaitingSteps() {
        val id = run(twoBranches(press, "Press"))
        val runs = engine.runResources()
        assertEquals(listOf(id), runs.map { it.instanceId })
        val r = runs[0].resources.single()
        assertEquals("wf-run-res:Press", r.key)
        assertEquals("Press", r.name)
        assertEquals("binary exclusive use", r.type)
        assertEquals(1, r.inUse)
        assertEquals(null, r.ownerName)
        assertEquals(listOf("waiter" to "acquire"), r.waiters.map { it.stepOid to it.kind })
    }

    @Test
    fun twoRunsOfOneWorkflowEachHaveTheirOwnCopy() {
        val a = run(twoBranches(press, "Press"))
        val b = run(twoBranches(press, "Press"))
        engine.runResourceVerb(a, "wf-run-res:Press", "release", actor = "Ada")
        assertEquals(1, res(b, "Press").inUse)
        assertEquals(listOf("waiter"), res(b, "Press").waiters.map { it.stepOid })
    }

    @Test
    fun aFinishedRunIsNoLongerListed() {
        val id = run(twoBranches(press, "Press"))
        submit(id, "holder", idx = 0)
        assertEquals("completed", status(id))
        assertEquals(emptyList<String>(), engine.runResources().map { it.instanceId })
    }

    @Test
    fun aRunWithoutWorkflowResourcesIsNotListed() {
        run(wf("wf-none", listOf(step("s1", "START"), step("ui", "USER_INTERACTION"), step("e1", "END")), listOf(conn("s1", "ui"), conn("ui", "e1"))))
        assertEquals(emptyList<String>(), engine.runResources().map { it.instanceId })
    }

    @Test
    fun releaseFreesTheUnitAndTheWaitingStepRunsAtOnce() {
        val id = run(twoBranches(press, "Press"))
        assertRowState("READY", id, "waiter")
        val out = engine.runResourceVerb(id, "wf-run-res:Press", "release", actor = "Ada")
        assertEquals(listOf(id), out.affectedInstanceIds)
        engine.pumpUntilQuiet()
        assertRowState("COMPLETED", id, "waiter")
        assertEquals("done", props(id)["w"])
        assertEquals(0, res(id, "Press").inUse)
        assertEquals(emptyList<String>(), res(id, "Press").waiters.map { it.stepOid })
        assertTrue(traceErrors(id).any { it.second == "OPERATOR" && it.third == "release \"Press\" [by Ada]" }, traceErrors(id).toString())
        val log = registry().log.last()
        assertEquals("release", log.verb)
        assertEquals("$id:wf-run-res:Press", log.key)
        assertEquals("Ada", log.actor)
        assertEquals(listOf(id), log.affectedInstanceIds)
    }

    @Test
    fun releaseWithNothingInUseIsRefusedAndChangesNothing() {
        val id = run(twoBranches(press, "Press"))
        engine.runResourceVerb(id, "wf-run-res:Press", "release")
        engine.pumpUntilQuiet()
        val before = registry().log.size
        assertEquals("NOTHING_TO_RELEASE", code { engine.runResourceVerb(id, "wf-run-res:Press", "release") })
        assertEquals(before, registry().log.size)
    }

    @Test
    fun aCountableReleaseFreesTheAmountAskedAndNoMoreThanIsInUse() {
        val pool = """{"name":"Seats","resource_type":"countable use with pool limits","use_limit":5}"""
        val id = run(twoBranches(pool, "Seats", extra = ""","amount":3""", acquire = "Acquire Pool Amount", release = "Release Pool Amount"))
        assertEquals(3, res(id, "Seats").inUse)
        assertEquals(5, res(id, "Seats").useLimit)
        assertEquals(listOf(3), res(id, "Seats").waiters.map { it.amount })
        assertEquals("NOTHING_TO_RELEASE", code { engine.runResourceVerb(id, "wf-run-res:Seats", "release", amount = 4) })
        assertEquals("VALIDATION", code { engine.runResourceVerb(id, "wf-run-res:Seats", "release", amount = 0) })
        engine.runResourceVerb(id, "wf-run-res:Seats", "release", amount = 1)
        engine.pumpUntilQuiet()
        assertRowState("COMPLETED", id, "waiter") // 2 in use + 3 fits in 5; the script then gave its 3 back
        assertEquals(2, res(id, "Seats").inUse)
    }

    @Test
    fun aNamedPoolReleaseReturnsTheChosenName() {
        val pool = """{"name":"Bays","resource_type":"named pool","names":["RED"]}"""
        val id = run(twoBranches(pool, "Bays"))
        assertEquals(listOf("RED"), res(id, "Bays").poolNames)
        assertEquals(emptyList<String>(), res(id, "Bays").availableNames)
        assertEquals("VALIDATION", code { engine.runResourceVerb(id, "wf-run-res:Bays", "release") })
        assertEquals("NOTHING_TO_RELEASE", code { engine.runResourceVerb(id, "wf-run-res:Bays", "release", poolName = "BLUE") })
        engine.runResourceVerb(id, "wf-run-res:Bays", "release", poolName = "RED")
        engine.pumpUntilQuiet()
        assertRowState("COMPLETED", id, "waiter")
        // The script was given RED and, with no target to name it, never gave it back: the stuck case this is for.
        assertEquals(emptyList<String>(), res(id, "Bays").availableNames)
        engine.runResourceVerb(id, "wf-run-res:Bays", "release", poolName = "RED")
        assertEquals(listOf("RED"), res(id, "Bays").availableNames)
    }

    @Test
    fun resetPutsItBackAndGrantsTheQueue() {
        val id = run(twoBranches(press, "Press"))
        engine.runResourceVerb(id, "wf-run-res:Press", "reset", actor = "Ada")
        engine.pumpUntilQuiet()
        assertRowState("COMPLETED", id, "waiter")
        assertEquals(0, res(id, "Press").inUse)
        assertTrue(traceErrors(id).any { it.third == "reset \"Press\" [by Ada]" })
    }

    @Test
    fun cancelWaitFailsThatStepAndLeavesTheHolderAlone() {
        val id = run(twoBranches(press, "Press"))
        engine.runResourceVerb(id, "wf-run-res:Press", "cancel-waiter", waiterStepOid = "waiter", actor = "Ada")
        engine.pumpUntilQuiet()
        assertEquals("errored", status(id)) // nothing catches it
        assertTrue(traceErrors(id).any { it.first == "waiter" && it.third == "Resource \"Press\": wait cancelled by an operator" }, traceErrors(id).toString())
    }

    @Test
    fun aCancelledWaitIsCatchable() {
        val spec = wf(
            "wf-run-res",
            listOf(step("s1", "START"), step("p1", "PARALLEL"),
                step("holder", "USER_INTERACTION", cmds("Press", "Acquire", "Release")),
                step("waiter", "SCRIPT", """"script_config":{"source":"output.w = 'done';"},""" + cmds("Press", "Acquire", "Release") +
                    ""","try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                step("c1", "CATCH", """"catch_id":"C1""""), step("r1", "RETURN", """"return_config":{"command":"COMPLETE"}"""),
                step("wa", "WAIT ALL"), step("e1", "END")),
            listOf(conn("s1", "p1"), conn("p1", "holder"), conn("p1", "waiter"), conn("holder", "wa"), conn("waiter", "wa"), conn("wa", "e1"), conn("c1", "r1")),
            """"resource_property_specifications":[$press]""",
        )
        val id = run(spec)
        engine.runResourceVerb(id, "wf-run-res:Press", "cancel-waiter", waiterStepOid = "waiter")
        engine.pumpUntilQuiet()
        assertEquals("running", status(id))
        assertRowState("WAITING_USER", id, "holder")
        assertEquals(1, res(id, "Press").inUse)
        assertEquals(emptyList<String>(), res(id, "Press").waiters.map { it.stepOid })
    }

    @Test
    fun cancelWaitOfAStepNotQueuedThereIsRefused() {
        val id = run(twoBranches(press, "Press"))
        assertEquals("WAITER_NOT_FOUND", code { engine.runResourceVerb(id, "wf-run-res:Press", "cancel-waiter", waiterStepOid = "holder") })
        assertEquals("WAITER_NOT_FOUND", code { engine.runResourceVerb(id, "wf-run-res:Press", "cancel-waiter") })
    }

    @Test
    fun clearDropsAPendingReceiveAndFailsItsStep() {
        val spec = wf(
            "wf-run-res",
            listOf(step("s1", "START"), step("p1", "PARALLEL"),
                step("ui", "USER_INTERACTION"),
                step("recv", "SCRIPT", """"script_config":{"source":"output.w = 'done';"},""" + cmds("Chan", "Receive")),
                step("wa", "WAIT ALL"), step("e1", "END")),
            listOf(conn("s1", "p1"), conn("p1", "ui"), conn("p1", "recv"), conn("ui", "wa"), conn("recv", "wa"), conn("wa", "e1")),
            """"resource_property_specifications":[{"name":"Chan","resource_type":"sync"}]""",
        )
        val id = run(spec)
        assertEquals(listOf("recv" to "receive"), res(id, "Chan").waiters.map { it.stepOid to it.kind })
        assertEquals("NOT_SUPPORTED", code { engine.runResourceVerb(id, "wf-run-res:Chan", "release") })
        engine.runResourceVerb(id, "wf-run-res:Chan", "clear-sync", actor = "Ada")
        engine.pumpUntilQuiet()
        assertEquals("errored", status(id))
        assertTrue(traceErrors(id).any { it.first == "recv" && it.third == "Resource \"Chan\": wait cancelled by an operator" }, traceErrors(id).toString())
    }

    @Test
    fun refusals() {
        val id = run(twoBranches(press, "Press"))
        assertEquals("RUNTIME_NOT_FOUND", code { engine.runResourceVerb("no-such-run", "wf-run-res:Press", "release") })
        assertEquals("RESOURCE_NOT_FOUND", code { engine.runResourceVerb(id, "wf-run-res:Nope", "release") })
        assertEquals("NOT_A_SYNC_RESOURCE", code { engine.runResourceVerb(id, "wf-run-res:Press", "clear-sync") })
        assertEquals("VALIDATION", code { engine.runResourceVerb(id, "wf-run-res:Press", "release-holder") })
        submit(id, "holder", idx = 0)
        assertEquals("RUNTIME_INVALID_STATE", code { engine.runResourceVerb(id, "wf-run-res:Press", "release") })
    }

    @Test
    fun aPausedRunRefusesEveryVerbAndChangesNothing() {
        val id = run(twoBranches(press, "Press"))
        engine.pause(id)
        engine.pumpUntilQuiet()
        assertEquals("paused", status(id))
        assertEquals("INSTANCE_PAUSED", code { engine.runResourceVerb(id, "wf-run-res:Press", "cancel-waiter", waiterStepOid = "waiter") })
        assertEquals("INSTANCE_PAUSED", code { engine.runResourceVerb(id, "wf-run-res:Press", "release") })
        assertEquals(1, res(id, "Press").inUse)
        assertEquals(listOf("waiter"), res(id, "Press").waiters.map { it.stepOid })
    }

    @Test
    fun cancelWaitOfAStepThatIsNotReadyIsRefusedAndItStaysQueued() {
        val id = run(twoBranches(press, "Press"))
        store.transaction { upsertStep(steps(id).first { it.stepOid == "waiter" }.copy(state = "EXECUTING")) }
        assertEquals("WAITER_NOT_FOUND", code { engine.runResourceVerb(id, "wf-run-res:Press", "cancel-waiter", waiterStepOid = "waiter") })
        assertEquals(listOf("waiter"), res(id, "Press").waiters.map { it.stepOid })
    }
}
