package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/workflow-try-fallback.test.ts (workflow-level TRY fallback,
 * release_on_catch, the releasedOnCatch marker), including the nine child-workflow escalation
 * cases (D3 bubbling, escalated catch context, RETRY of a child, escalation mid-cascade / into an
 * active catch / mid-parent-drain), ported with Task 13. Every case is ported.
 */
internal class WorkflowTryFallbackTest : EngineTestBase() {
    private val envSpecs = """"environment_specifications":[{"local_id":"env","oid":"env-1","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[{"action_oid":"act-1","action_name":"DoThing","action_library":"lib-1"}]}]"""
    private val action = """"action_proxy_config":{"action_oid":"act-1","environment_oid":"env-1"}"""
    private val lockCmds = """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Lock"},{"command_type":"Release","resource_name":"Lock"}]"""
    private val lockSpec = """"resource_property_specifications":[{"name":"Lock","resource_type":"binary exclusive use"}]"""

    private fun lockInUse(id: String): Int = pool(id, "${engine.instance(id)!!.masterOid}:Lock").int("inUse")
    private fun releasedOnCatch(id: String): JsonObject = obj(id, "releasedOnCatch")

    @Test
    fun workflowLevelTryTriggerIdledWithAfterActionAndCatchOutputsCarryTheFailingStep() {
        val spec = wf(
            "wf-lvl-out",
            listOf(
                step("s1", "START"), step("s2", "ACTION PROXY", action), step("s3", "END"),
                step("c1", "CATCH", """"catch_id":"WF","output_parameter_specifications":[{"id":"Reason","target":"FailureContext.Mode"},{"id":"Message","target":"FailureContext.Message"},{"id":"Step","target":"FailureContext.Step"},{"id":"StepID","target":"FailureContext.StepID"}]"""),
                step("r1", "RETURN", """"return_config":{"command":"ABANDON"}"""),
            ),
            listOf(conn("s1", "s2"), conn("s2", "s3"), conn("c1", "r1")),
            """$envSpecs,"try_specifications":[{"mode":"ERROR","catch_id":"WF"}],"value_property_specifications":[{"name":"FailureContext","entries":[{"name":"Mode","value":""},{"name":"Message","value":""},{"name":"Step","value":""},{"name":"StepID","value":""}]}]""",
        )
        val id = run(spec)
        fail(id, "s2", "ERROR", "valve stuck", 5)

        val trace = allTrace(id)
        assertTrue(Triple("s2", "IDLE", 5) in trace)
        assertFalse(trace.any { it.first == "s2" && it.second == "ERRORED" })
        assertEquals("aborted", status(id))
        val p = props(id)
        assertEquals("ERROR", p["FailureContext.Mode"]); assertEquals("valve stuck", p["FailureContext.Message"])
        assertEquals("s2", p["FailureContext.Step"]); assertEquals("s2", p["FailureContext.StepID"])
    }

    private fun releaseSpec(releaseOnCatch: Boolean) = wf(
        "wf-release-$releaseOnCatch",
        listOf(
            step("s1", "START"), step("p1", "PARALLEL"),
            step("holder", "ACTION PROXY", "$action,$lockCmds"),
            step("contender", "SCRIPT", """"script_config":{"language":"javascript","source":"return true;"},$lockCmds"""),
            step("wa", "WAIT ALL"), step("e1", "END"),
            step("c1", "CATCH", """"catch_id":"WF""""), step("ack", "USER_INTERACTION"),
            step("r1", "RETURN", """"return_config":{"command":"ABANDON"}"""),
        ),
        listOf(conn("s1", "p1"), conn("p1", "holder"), conn("p1", "contender"), conn("holder", "wa"), conn("contender", "wa"),
            conn("wa", "e1"), conn("c1", "ack"), conn("ack", "r1")),
        """$envSpecs,$lockSpec,"try_specifications":[{"mode":"ERROR","catch_id":"WF","release_on_catch":$releaseOnCatch}]""",
    )

    @Test
    fun releaseOnCatchDefaultTrueFailingHolderReleasesTheLockQueuedContenderCompletes() {
        val id = run(releaseSpec(true))
        assertEquals(StepState.WAITING_ACTION, state(id, "holder"))
        assertEquals(StepState.READY, state(id, "contender"))
        fail(id, "holder", "ERROR", "x", 0)
        assertEquals("running", status(id))
        assertEquals(StepState.COMPLETED, state(id, "contender"))
    }

    @Test
    fun releaseOnCatchFalseLockIsNotReleasedContenderStaysQueued() {
        val id = run(releaseSpec(false))
        fail(id, "holder", "ERROR", "x", 0)
        assertEquals("running", status(id))
        assertEquals(StepState.READY, state(id, "contender"))
    }

    @Test
    fun secondFailureIntoAnActiveWorkflowLevelCatchIsCatchReentryAndAborts() {
        val spec = wf(
            "wf-lvl-reentry",
            listOf(
                step("s1", "START"), step("p1", "PARALLEL"), step("a", "ACTION PROXY", action), step("b", "ACTION PROXY", action),
                step("wa", "WAIT ALL"), step("e1", "END"), step("c1", "CATCH", """"catch_id":"WF""""), step("ack", "USER_INTERACTION"),
                step("r1", "RETURN", """"return_config":{"command":"ABANDON"}"""),
            ),
            listOf(conn("s1", "p1"), conn("p1", "a"), conn("p1", "b"), conn("a", "wa"), conn("b", "wa"), conn("wa", "e1"),
                conn("c1", "ack"), conn("ack", "r1")),
            """$envSpecs,"try_specifications":[{"mode":"ERROR","catch_id":"WF"}]""",
        )
        val id = run(spec)
        fail(id, "a", "ERROR", "first", 0)
        assertEquals("running", status(id))
        fail(id, "b", "ERROR", "second", 1)
        assertEquals("aborted", status(id))
        assertTrue(allTrace(id).any { it.first == "b" && it.second == "ERRORED" })
    }

    // ── exactly ONE release per acquire when a catch-time release is followed by RETURN COMPLETE ──

    private fun netReleaseSpec(oid: String, command: String, contendsForLock: Boolean, releaseOnCatch: Boolean? = null, parkCatch: Boolean = false) =
        wf(
            oid,
            listOfNotNull(
                step("s1", "START"), step("p1", "PARALLEL"),
                step("holder", "ACTION PROXY", "$action,$lockCmds"),
                if (contendsForLock) step("contender", "USER_INTERACTION", lockCmds) else step("other", "USER_INTERACTION"),
                step("wa", "WAIT ALL"), step("e1", "END"), step("c1", "CATCH", """"catch_id":"WF""""),
                if (parkCatch) step("ack", "USER_INTERACTION") else null,
                step("r1", "RETURN", """"return_config":{"command":"$command"}"""),
            ),
            listOf(conn("s1", "p1"), conn("p1", "holder"), conn("p1", if (contendsForLock) "contender" else "other"), conn("holder", "wa"),
                conn(if (contendsForLock) "contender" else "other", "wa"), conn("wa", "e1")) +
                if (parkCatch) listOf(conn("c1", "ack"), conn("ack", "r1")) else listOf(conn("c1", "r1")),
            """$envSpecs,$lockSpec,"try_specifications":[{"mode":"ERROR","catch_id":"WF"${releaseOnCatch?.let { ",\"release_on_catch\":$it" } ?: ""}}]""",
        )

    @Test
    fun catchTimeReleaseAndReturnCompleteTheTriggerIsNotReleasedTwice() {
        val id = run(netReleaseSpec("wf-net-complete", "COMPLETE", contendsForLock = true))
        assertEquals(StepState.WAITING_ACTION, state(id, "holder"))
        assertEquals(StepState.READY, state(id, "contender"))
        assertEquals(1, lockInUse(id))

        fail(id, "holder", "ERROR", "x", 0)
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "contender"))
        assertEquals(StepState.COMPLETED, state(id, "holder"))
        assertEquals(1, lockInUse(id))
        assertEquals(JsonObject(emptyMap()), releasedOnCatch(id))

        submit(id, "contender", idx = 1)
        assertEquals("completed", status(id))
        assertEquals(0, lockInUse(id))
    }

    @Test
    fun catchTimeReleaseMarkerIsPersistedParkedCatchDispatchesReturnCompleteInALaterTransaction() {
        val id = run(netReleaseSpec("wf-net-park", "COMPLETE", contendsForLock = true, parkCatch = true))
        assertEquals(1, lockInUse(id))
        fail(id, "holder", "ERROR", "x", 0)
        assertEquals(StepState.WAITING_USER, state(id, "ack"))
        assertEquals(StepState.WAITING_USER, state(id, "contender"))
        assertEquals(1, lockInUse(id))
        assertEquals(j("""{"holder":true}"""), releasedOnCatch(id))

        submit(id, "ack", idx = 1)
        assertEquals(StepState.COMPLETED, state(id, "holder"))
        assertEquals(1, lockInUse(id))
        assertEquals(JsonObject(emptyMap()), releasedOnCatch(id))

        submit(id, "contender", idx = 2)
        assertEquals("completed", status(id))
        assertEquals(0, lockInUse(id))
    }

    @Test
    fun catchTimeReleaseAndReturnRetryTheReRunHolderStillReleasesAtItsOwnCompletion() {
        val id = run(netReleaseSpec("wf-net-retry", "RETRY", contendsForLock = false))
        assertEquals(StepState.WAITING_ACTION, state(id, "holder"))
        assertEquals(StepState.WAITING_USER, state(id, "other"))
        assertEquals(1, lockInUse(id))

        fail(id, "holder", "ERROR", "x", 0)
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_ACTION, state(id, "holder"))
        assertEquals(1, lockInUse(id))
        assertEquals(JsonObject(emptyMap()), releasedOnCatch(id))

        submit(id, "holder", idx = 1)
        assertEquals("running", status(id))
        assertEquals(0, lockInUse(id))

        submit(id, "other", idx = 2)
        assertEquals("completed", status(id))
        assertEquals(0, lockInUse(id))
    }

    @Test
    fun releaseOnCatchFalseAndReturnCompleteTheDequeueTimeReleaseIsNotSuppressed() {
        val id = run(netReleaseSpec("wf-net-norelease", "COMPLETE", contendsForLock = true, releaseOnCatch = false, parkCatch = true))
        assertEquals(1, lockInUse(id))
        fail(id, "holder", "ERROR", "x", 0)
        assertEquals("running", status(id))
        assertEquals(StepState.READY, state(id, "contender"))
        assertEquals(1, lockInUse(id))
        assertEquals(JsonObject(emptyMap()), releasedOnCatch(id))

        submit(id, "ack", idx = 1)
        assertEquals(StepState.COMPLETED, state(id, "holder"))
        assertEquals(StepState.WAITING_USER, state(id, "contender"))
        assertEquals(1, lockInUse(id))

        submit(id, "contender", idx = 2)
        assertEquals("completed", status(id))
        assertEquals(0, lockInUse(id))
    }

    // ── D3 bubbling (Task 13). The child is matched by local_id === the proxy step's local_id. ──

    /** START -> ACTION PROXY ('c-act', failed by every bubbling test) -> END, plus its own CATCH/RETURN pair. */
    private fun bubbleChild(rootOid: String, tries: String? = null) = childSpec(
        "Child", "$rootOid-child",
        listOf(step("c-start", "START"), step("c-act", "ACTION PROXY", action), step("c-end", "END"),
            step("c-catch", "CATCH", """"catch_id":"CHILD""""), step("c-ret", "RETURN", """"return_config":{"command":"COMPLETE"}""")),
        listOf(conn("c-start", "c-act"), conn("c-act", "c-end"), conn("c-catch", "c-ret")),
        if (tries == null) "" else """"try_specifications":$tries""",
    )

    private fun bubbleSpec(
        oid: String, proxyTries: String? = null, rootTries: String? = null, childTries: String? = null,
        rootReturn: String = "ABANDON", extraRoot: String = "", c1Extra: String = "",
    ): JsonElement {
        val proxyExtra = if (proxyTries == null) "" else """"try_specifications":$proxyTries"""
        val rootTryJson = if (rootTries == null) "" else ""","try_specifications":$rootTries"""
        return wf(
            oid,
            listOf(
                step("s1", "START"),
                stepL("Child", "proxy", "WORKFLOW PROXY", proxyExtra),
                step("s3", "END"),
                step("c1", "CATCH", """"catch_id":"ROOT"$c1Extra"""),
                step("r1", "RETURN", """"return_config":{"command":"$rootReturn"}"""),
            ),
            listOf(conn("s1", "proxy"), conn("proxy", "s3"), conn("c1", "r1")),
            envSpecs + rootTryJson + extraRoot + "," + children(bubbleChild(oid, childTries)),
        )
    }

    private val errorRoot = """[{"mode":"ERROR","catch_id":"ROOT"}]"""

    private fun runToFailure(spec: JsonElement): String {
        val id = run(spec)
        assertEquals(StepState.WAITING_ACTION, state(id, "c-act")) // child parked
        fail(id, "c-act", "ERROR", "child boom", 0)
        return id
    }

    @Test
    fun childOwnWorkflowLevelTryCatchesBeforeAnyEscalation() {
        val id = runToFailure(bubbleSpec("wf-bub-child", childTries = """[{"mode":"ERROR","catch_id":"CHILD"}]"""))
        assertEquals("completed", status(id))
    }

    @Test
    fun childUncaughtEscalatesToTheParentProxyStepTry() {
        val id = runToFailure(bubbleSpec("wf-bub-proxy", proxyTries = errorRoot))
        assertEquals("aborted", status(id))
        val trace = allTrace(id)
        assertTrue(trace.any { it.first == "c-act" && it.second == "ERRORED" })
        assertTrue(Triple<String?, String, Int?>("proxy", "IDLE", null) in trace)
        assertFalse(store.transaction { steps(id) }.any { it.nodeOid == "wf-bub-proxy-child" })
    }

    @Test
    fun childUncaughtProxyHasNoRowForTheModeParentWorkflowLevelTry() {
        val id = runToFailure(bubbleSpec("wf-bub-root", rootTries = errorRoot))
        assertEquals("aborted", status(id))
    }

    @Test
    fun nothingCatchesAnywhereInstanceErrored() {
        val id = runToFailure(bubbleSpec("wf-bub-none"))
        assertEquals("errored", status(id))
        assertTrue(allTrace(id).any { it.first == "proxy" && it.second == "ERRORED" })
    }

    @Test
    fun escalatedCatchContextTriggerIsTheProxyStepAndMessageWrapsTheChildDetail() {
        val id = runToFailure(bubbleSpec(
            "wf-bub-msg", proxyTries = errorRoot,
            extraRoot = ""","value_property_specifications":[{"name":"FC","entries":[{"name":"Step","value":""},{"name":"StepID","value":""},{"name":"Message","value":""}]}]""",
            c1Extra = ""","output_parameter_specifications":[{"id":"Step","target":"FC.Step"},{"id":"StepID","target":"FC.StepID"},{"id":"Message","target":"FC.Message"}]""",
        ))
        val p = props(id)
        assertEquals("Child", p["FC.Step"]) // the proxy step's local_id — the failing step in the CATCHING flow
        assertEquals("proxy", p["FC.StepID"])
        assertEquals("Uncaught ERROR in child workflow 'Child' at step 'c-act': child boom", p["FC.Message"])
    }

    @Test
    fun retryFromAnEscalatedCatchReRunsTheChildFromScratch() {
        val id = runToFailure(bubbleSpec("wf-bub-retry", proxyTries = errorRoot, rootReturn = "RETRY"))
        assertEquals(StepState.WAITING_ACTION, state(id, "c-act"))
        assertEquals("running", status(id))
        submit(id, "c-act", idx = 1)
        assertEquals("completed", status(id))
    }

    private val throwMidCascade = """"script_config":{"language":"javascript","source":"throw new Error(\"mid-cascade\");"}"""
    private val throwChildB = """"script_config":{"language":"javascript","source":"throw new Error(\"child B\");"}"""

    @Test
    fun escalationMidCascadeDeadChildCascadeStopsNoChildRowsResurrected() {
        val spec = wf(
            "wf-bub-dead",
            listOf(
                step("s1", "START"), stepL("Child", "proxy", "WORKFLOW PROXY"), step("s3", "END"),
                step("c1", "CATCH", """"catch_id":"ROOT""""), step("ack", "USER_INTERACTION"),
                step("r1", "RETURN", """"return_config":{"command":"ABANDON"}"""),
            ),
            listOf(conn("s1", "proxy"), conn("proxy", "s3"), conn("c1", "ack"), conn("ack", "r1")),
            """$envSpecs,"try_specifications":$errorRoot,""" + children(childSpec(
                "Child", "wf-bub-dead-child",
                listOf(
                    step("c-start", "START"), step("c-par", "PARALLEL"), step("c-boom", "SCRIPT", throwMidCascade),
                    step("c-park", "USER_INTERACTION"), step("c-wa", "WAIT ALL"), step("c-end", "END"),
                ),
                listOf(conn("c-start", "c-par"), conn("c-par", "c-boom"), conn("c-par", "c-park"), conn("c-boom", "c-wa"), conn("c-park", "c-wa"), conn("c-wa", "c-end")),
            )),
        )
        val id = run(spec)
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "ack"))
        assertEquals(emptyList<String>(), store.transaction { steps(id) }.filter { it.nodeOid == "wf-bub-dead-child" }.map { it.stepOid })
        assertEquals(JsonObject(emptyMap()), obj(id, "childActive"))
    }

    @Test
    fun escalationIntoAnActiveCatchIsCatchReentryAndAborts() {
        val spec = wf(
            "wf-bub-reentry",
            listOf(
                step("s1", "START"), step("p0", "PARALLEL"),
                stepL("Child", "proxy", "WORKFLOW PROXY", """"try_specifications":$errorRoot"""),
                step("a2", "ACTION PROXY", """$action,"try_specifications":$errorRoot"""),
                step("wa2", "WAIT ALL"), step("s3", "END"),
                step("c1", "CATCH", """"catch_id":"ROOT""""), step("ack", "USER_INTERACTION"),
                step("r1", "RETURN", """"return_config":{"command":"ABANDON"}"""),
            ),
            listOf(conn("s1", "p0"), conn("p0", "proxy"), conn("p0", "a2"), conn("proxy", "wa2"), conn("a2", "wa2"), conn("wa2", "s3"),
                conn("c1", "ack"), conn("ack", "r1")),
            "$envSpecs," + children(bubbleChild("wf-bub-reentry")),
        )
        val id = run(spec)
        fail(id, "a2", "ERROR", "first", 0)
        assertEquals("running", status(id)) // catch armed, parked at ack
        fail(id, "c-act", "ERROR", "second", 1)
        assertEquals("aborted", status(id))
    }

    @Test
    fun escalationMidParentDrainQueuedCatchNetworkIsNotPreEmptedByAStaleCompletionCheck() {
        val spec = wf(
            "wf-bub-seq",
            listOf(
                step("s1", "START"), stepL("ChildA", "proxyA", "WORKFLOW PROXY"), stepL("ChildB", "proxyB", "WORKFLOW PROXY"), step("e2", "END"),
                step("c1", "CATCH", """"catch_id":"ROOT""""), step("ack", "USER_INTERACTION"),
                step("r1", "RETURN", """"return_config":{"command":"ABANDON"}"""),
            ),
            listOf(conn("s1", "proxyA"), conn("proxyA", "proxyB"), conn("proxyB", "e2"), conn("c1", "ack"), conn("ack", "r1")),
            """$envSpecs,"try_specifications":$errorRoot,""" + children(
                childSpec("ChildA", "wf-bub-seq-a",
                    listOf(step("a-start", "START"), step("a-ui", "USER_INTERACTION"), step("a-end", "END")),
                    listOf(conn("a-start", "a-ui"), conn("a-ui", "a-end"))),
                childSpec("ChildB", "wf-bub-seq-b",
                    listOf(step("b-start", "START"), step("b-boom", "SCRIPT", throwChildB), step("b-end", "END")),
                    listOf(conn("b-start", "b-boom"), conn("b-boom", "b-end"))),
            ),
        )
        val id = run(spec)
        assertEquals(StepState.WAITING_USER, state(id, "a-ui"))
        submit(id, "a-ui", idx = 0)
        assertNotEquals("completed", status(id))
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "ack"))
        assertEquals(StepState.COMPLETED, state(id, "a-end"))
        submit(id, "ack", idx = 1)
        assertEquals("aborted", status(id))
    }
}
