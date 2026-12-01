package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/child-workflows.test.ts (C.3.8, C.4.8, A.3.15): WORKFLOW PROXY
 * activation, starting-param / output mapping, per-context trace counters, delegated submits, nested
 * children, the shared resource manager, teardown on ABANDON / RESTART, the parked-proxy guards and
 * the shared per-context cascade queue. Every case is ported. The reference's
 * `submitUserAction(..., n, deps)` is [MissionEngine.submit] with action index n.
 */
internal class ChildWorkflowsTest : ControlTestBase() {

    private fun traceRows(id: String) = store.transaction { trace(id) }.sortedBy { it.id }
    private fun traceOf(id: String) = traceRows(id).map { Triple(it.stepOid, it.state, it.afterAction) }
    private fun props(id: String): Map<String, String> = engine.properties(id)

    private val envI1 = """"environment_specifications":[{"local_id":"env","oid":"env-i1","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[{"action_oid":"act-i1","action_name":"DoThing","action_library":"lib-1"}]}]"""
    private val actionI1 = """"action_proxy_config":{"action_oid":"act-i1","environment_oid":"env-i1"}"""

    // ── parent -> child starting-param mapping, outputs, per-context trace counters ──

    private fun paramMappingSpec(oid: String) = spec(
        oid,
        listOf(
            stepL("start", "p-start", "START"),
            stepL("ChildRef", "proxy", "WORKFLOW PROXY",
                """"input_parameter_specifications":[{"id":"literalParam","default_value":"literal-value","value_type":"literal"},{"id":"propParam","default_value":"Input.Value","value_type":"property"}],""" +
                    """"output_parameter_specifications":[{"id":"result","target":"Output.Result"}]"""),
            stepL("end", "p-end", "END"),
        ),
        listOf(conn("p-start", "proxy"), conn("proxy", "p-end")),
        """"value_property_specifications":[{"name":"Input","entries":[{"name":"Value","value":"hello-from-parent"}]}],""" + children(
            childSpec(
                "ChildRef", "child-param-mapping",
                listOf(
                    stepL("c-start", "c-start", "START"),
                    stepL("c-script", "c-script", "SCRIPT",
                        """"script_config":{"source":"output.result = literalParam + '|' + propParam;"},""" +
                            """"input_parameter_specifications":[{"id":"literalParam","default_value":"literalParam","value_type":"property"},{"id":"propParam","default_value":"propParam","value_type":"property"}],""" +
                            """"output_parameter_specifications":[{"id":"result","target":"result"}]"""),
                    stepL("c-end", "c-end", "END"),
                ),
                listOf(edge("c-start", "c-script"), edge("c-script", "c-end")),
                """"starting_parameter_specifications":[{"id":"literalParam","default_value":""},{"id":"propParam","default_value":""}],"output_parameter_specifications":[{"id":"result","target":"result"}]""",
            ),
        ),
    )

    @Test
    fun parentInputParamsMapToChildStartingParamsByIdResolvedThroughTheParentStore() {
        val id = start(paramMappingSpec("wf-param-mapping"))
        assertEquals("completed", status(id))
        assertEquals("literal-value|hello-from-parent", props(id)["Output.Result"])
    }

    @Test
    fun childExecutesAndReturnsOutputsToParentTargets() {
        val id = start(paramMappingSpec("wf-param-mapping-2"))
        assertEquals(StepState.COMPLETED, state(id, "proxy"))
        assertEquals(StepState.COMPLETED, state(id, "c-end"))
        assertEquals("child-param-mapping", row(id, "c-end")!!.nodeOid)
        assertEquals(StepState.COMPLETED, state(id, "p-end"))
        assertEquals("wf-param-mapping-2", row(id, "p-end")!!.nodeOid)
    }

    @Test
    fun childTraceRestartsItsOwnPerContextOrderCounterAtOne() {
        val id = start(paramMappingSpec("wf-param-mapping-3"))
        val rows = traceRows(id)
        assertEquals(
            listOf(Triple("c-start", "COMPLETED", 1), Triple("c-script", "COMPLETED", 2), Triple("c-end", "COMPLETED", 3)),
            rows.filter { it.stepOid in setOf("c-start", "c-script", "c-end") }.map { Triple(it.stepOid, it.state, it.orderIndex) },
        )
        assertEquals(
            listOf(Triple("p-start", "COMPLETED", 1), Triple("proxy", "EXECUTING", 2), Triple("proxy", "COMPLETED", 3), Triple("p-end", "COMPLETED", 4)),
            rows.filter { it.stepOid in setOf("p-start", "proxy", "p-end") }.map { Triple(it.stepOid, it.state, it.orderIndex) },
        )
    }

    @Test
    fun workflowProxyWithNoMatchingChildAutoCompletesAsANoOp() {
        val id = start(spec(
            "wf-missing-child",
            listOf(stepL("start", "s1", "START"), stepL("NoSuchChild", "proxy", "WORKFLOW PROXY"), stepL("end", "e1", "END")),
            listOf(conn("s1", "proxy"), conn("proxy", "e1")),
        ))
        assertEquals("completed", status(id))
        assertEquals(StepState.COMPLETED, state(id, "proxy"))
        assertEquals(listOf(Triple<String?, String, Int?>("proxy", "COMPLETED", null)), traceOf(id).filter { it.first == "proxy" })
    }

    // ── a UI step inside the child parks and completes via a delegated submit ──

    private fun uiChildSpec(oid: String) = spec(
        oid,
        listOf(
            stepL("start", "p-start", "START"),
            stepL("ChildRef", "proxy", "WORKFLOW PROXY", """"output_parameter_specifications":[{"id":"answer","target":"Result.Answer"}]"""),
            stepL("end", "p-end", "END"),
        ),
        listOf(conn("p-start", "proxy"), conn("proxy", "p-end")),
        children(childSpec(
            "ChildRef", "child-ui",
            listOf(
                stepL("c-start", "c-start", "START"),
                stepL("c-form", "c-form", "USER_INTERACTION",
                    """"form_layout_config":[{"deviceType":"phone","canvasWidth":390,"canvasHeight":844,"elements":[{"type":"textInput","x":0,"y":0,"width":300,"height":40,"fieldName":"response","outputParameter":"answer"}]}],""" +
                        """"output_parameter_specifications":[{"id":"answer","target":"answer"}]"""),
                stepL("c-end", "c-end", "END"),
            ),
            listOf(edge("c-start", "c-form"), edge("c-form", "c-end")),
            """"output_parameter_specifications":[{"id":"answer","target":"answer"}]""",
        )),
    )

    private fun answer(v: String) = UserAction("submit", formValues = mapOf("response" to JsonPrimitive(v)))

    @Test
    fun aUiStepInsideTheChildParksAndCompletesViaADelegatedSubmitCarryingAfterAction() {
        val id = start(uiChildSpec("wf-ui-child"))
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))
        assertNull(row(id, "proxy")!!.actionInstanceId)
        assertEquals(StepState.WAITING_USER, state(id, "c-form"))
        assertEquals("child-ui", row(id, "c-form")!!.nodeOid)
        assertEquals("running", status(id))

        submit(id, "c-form", answer("user-typed-this"), 9)
        pump()

        val trace = traceOf(id)
        assertTrue(Triple<String?, String, Int?>("c-form", "COMPLETED", 9) in trace)
        assertEquals(listOf(Triple<String?, String, Int?>("proxy", "COMPLETED", null)), trace.filter { it.first == "proxy" && it.second == "COMPLETED" })
        assertEquals("completed", status(id))
        assertEquals("user-typed-this", props(id)["Result.Answer"])
    }

    // ── nested child-in-child ──

    @Test
    fun nestedChildInChildCompletesThreadingAPropertyValueThroughBothLevels() {
        val inner = childSpec(
            "InnerRef", "inner-child",
            listOf(
                stepL("i-start", "i-start", "START"),
                stepL("i-script", "i-script", "SCRIPT",
                    """"script_config":{"source":"output.out = seed + '-processed';"},"input_parameter_specifications":[{"id":"seed","default_value":"Seed.Value","value_type":"property"}],"output_parameter_specifications":[{"id":"out","target":"out"}]"""),
                stepL("i-end", "i-end", "END"),
            ),
            listOf(edge("i-start", "i-script"), edge("i-script", "i-end")),
            """"output_parameter_specifications":[{"id":"out","target":"out"}]""",
        )
        val mid = childSpec(
            "OuterRef", "mid-child",
            listOf(
                stepL("m-start", "m-start", "START"),
                stepL("InnerRef", "inner-proxy", "WORKFLOW PROXY", """"output_parameter_specifications":[{"id":"out","target":"out"}]"""),
                stepL("m-end", "m-end", "END"),
            ),
            listOf(edge("m-start", "inner-proxy"), edge("inner-proxy", "m-end")),
            """"output_parameter_specifications":[{"id":"out","target":"out"}],${children(inner)}""",
        )
        val id = start(spec(
            "wf-nested",
            listOf(
                stepL("start", "p-start", "START"),
                stepL("OuterRef", "outer-proxy", "WORKFLOW PROXY", """"output_parameter_specifications":[{"id":"out","target":"Final.Result"}]"""),
                stepL("end", "p-end", "END"),
            ),
            listOf(conn("p-start", "outer-proxy"), conn("outer-proxy", "p-end")),
            """"value_property_specifications":[{"name":"Seed","entries":[{"name":"Value","value":"deep-seed"}]}],${children(mid)}""",
        ))
        assertEquals("completed", status(id))
        assertEquals("deep-seed-processed", props(id)["Final.Result"])
        assertEquals(StepState.COMPLETED, state(id, "outer-proxy"))
        assertEquals("wf-nested", row(id, "outer-proxy")!!.nodeOid)
        assertEquals(StepState.COMPLETED, state(id, "inner-proxy"))
        assertEquals("mid-child", row(id, "inner-proxy")!!.nodeOid)
        assertEquals(StepState.COMPLETED, state(id, "i-end"))
        assertEquals("inner-child", row(id, "i-end")!!.nodeOid)
        assertEquals(emptyMap<String, String>(), childActiveOf(engineState(id)))
    }

    // ── child shares the parent resource manager ──

    @Test
    fun childSharesTheParentResourceManagerParentHoldBlocksTheChildAcquireUntilReleased() {
        val lock = """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Lock"},{"command_type":"Release","resource_name":"Lock"}]"""
        val id = start(spec(
            "wf-shared-resource",
            listOf(
                stepL("start", "s1", "START"), stepL("p1", "p1", "PARALLEL"), stepL("holder", "holder", "USER_INTERACTION", lock),
                stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("wa", "wa", "WAIT ALL"), stepL("end", "e1", "END"),
            ),
            listOf(conn("s1", "p1"), conn("p1", "holder"), conn("p1", "proxy"), conn("holder", "wa"), conn("proxy", "wa"), conn("wa", "e1")),
            """"resource_property_specifications":[{"name":"Lock","resource_type":"binary exclusive use"}],""" + children(childSpec(
                "ChildRef", "child-shared-resource",
                listOf(
                    stepL("c-start", "c-start", "START"),
                    stepL("c-acquire", "c-acquire", "MATH", """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Lock","resource_source_oid":"wf-shared-resource"}]"""),
                    stepL("c-end", "c-end", "END"),
                ),
                listOf(edge("c-start", "c-acquire"), edge("c-acquire", "c-end")),
            )),
        ))
        assertEquals(StepState.WAITING_USER, state(id, "holder"))
        assertEquals(StepState.READY, state(id, "c-acquire"))
        assertEquals("child-shared-resource", row(id, "c-acquire")!!.nodeOid)
        assertTrue(Triple<String?, String, Int?>("c-acquire", "WAITING", null) in traceOf(id))
        assertEquals("running", status(id))

        submit(id, "holder", UserAction("submit"), 0)
        pump()
        assertEquals("completed", status(id))
        for (oid in listOf("c-acquire", "c-end", "proxy", "wa")) assertEquals(StepState.COMPLETED, state(id, oid), oid)
    }

    // ── C1 regression: no view aliasing across a release -> resume inside the same child ──

    @Test
    fun c1ReleasingCAResumesCB2InTheSameChildWithoutLosingItsScriptWrite() {
        val cmd = { type: String -> """{"command_type":"$type","resource_name":"Lock","resource_source_oid":"wf-c1-regression"}""" }
        val id = start(spec(
            "wf-c1-regression",
            listOf(
                stepL("start", "p-start", "START"),
                stepL("ChildRef", "proxy", "WORKFLOW PROXY", """"output_parameter_specifications":[{"id":"result","target":"Final.Result"}]"""),
                stepL("end", "p-end", "END"),
            ),
            listOf(conn("p-start", "proxy"), conn("proxy", "p-end")),
            """"resource_property_specifications":[{"name":"Lock","resource_type":"binary exclusive use"}],""" + children(childSpec(
                "ChildRef", "child-c1-regression",
                listOf(
                    stepL("c-start", "c-start", "START"), stepL("c-p1", "c-p1", "PARALLEL"),
                    stepL("c-a", "c-a", "USER_INTERACTION", """"resource_command_specifications":[${cmd("Acquire")},${cmd("Release")}]"""),
                    stepL("c-b", "c-b", "USER_INTERACTION"),
                    stepL("c-b2", "c-b2", "SCRIPT",
                        """"resource_command_specifications":[${cmd("Acquire")}],"script_config":{"source":"output.result = 'child-value';"},"output_parameter_specifications":[{"id":"result","target":"result"}]"""),
                    stepL("c-wa", "c-wa", "WAIT ALL"), stepL("c-end", "c-end", "END"),
                ),
                listOf(edge("c-start", "c-p1"), edge("c-p1", "c-a"), edge("c-p1", "c-b"), edge("c-b", "c-b2"), edge("c-a", "c-wa"), edge("c-b2", "c-wa"), edge("c-wa", "c-end")),
                """"output_parameter_specifications":[{"id":"result","target":"result"}]""",
            )),
        ))
        assertEquals(StepState.WAITING_USER, state(id, "c-a"))
        assertEquals(StepState.WAITING_USER, state(id, "c-b"))
        assertEquals("running", status(id))

        submit(id, "c-b", UserAction("submit"), 0)
        assertEquals(StepState.READY, state(id, "c-b2"))
        assertTrue(Triple<String?, String, Int?>("c-b2", "WAITING", null) in traceOf(id))

        submit(id, "c-a", UserAction("submit"), 1)
        pump()
        assertEquals("completed", status(id))
        assertEquals("child-value", props(id)["Final.Result"])
        assertEquals(StepState.COMPLETED, state(id, "c-b2"))
    }

    // ── I1 regression: ABANDON inside a child clears a parked WAIT ALL row ──

    @Test
    fun i1AbandonInsideAChildClearsAParkedWaitAllRowLettingTheChildAndInstanceComplete() {
        val id = start(spec(
            "wf-i1-regression",
            listOf(stepL("start", "p-start", "START"), stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "proxy"), conn("proxy", "p-end")),
            children(childSpec(
                "ChildRef", "child-i1-regression",
                listOf(
                    stepL("c-start", "c-start", "START"), stepL("c-p1", "c-p1", "PARALLEL"), stepL("c-main", "c-main", "MATH"),
                    stepL("c-end", "c-end", "END"),
                    stepL("c-b1", "c-b1", "ACTION PROXY", """$actionI1,"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                    stepL("c-b2", "c-b2", "MATH"), stepL("c-wa", "c-wa", "WAIT ALL"), stepL("c-after", "c-after", "MATH"),
                    stepL("c-c1", "c-c1", "CATCH", """"catch_id":"C1""""),
                    stepL("c-r1", "c-r1", "RETURN", ret("ABANDON")),
                ),
                listOf(
                    edge("c-start", "c-p1"), edge("c-p1", "c-main"), edge("c-main", "c-end"), edge("c-p1", "c-b1"), edge("c-b1", "c-wa"),
                    edge("c-p1", "c-b2"), edge("c-b2", "c-wa"), edge("c-wa", "c-after"), edge("c-c1", "c-r1"),
                ),
                envI1,
            )),
        ))
        assertEquals(StepState.COMPLETED, state(id, "c-end"))
        assertEquals(StepState.EXECUTING, state(id, "c-wa"))
        assertEquals(StepState.WAITING_ACTION, state(id, "c-b1"))
        assertEquals("running", status(id))

        submit(id, "c-b1", UserAction("fail", failureMode = "ERROR", error = "boom"), 0)
        pump()
        assertNull(row(id, "c-wa"))
        assertTrue(Triple<String?, String, Int?>("c-wa", "IDLE", null) in traceOf(id))
        assertEquals("completed", status(id))
        assertEquals(StepState.COMPLETED, state(id, "proxy"))
    }

    // ── I2a regression: mid-child ABANDON recursively tears down an active grandchild ──

    @Test
    fun i2aMidChildAbandonRecursivelyTearsDownAnActiveGrandchild() {
        val inner = childSpec(
            "InnerRef", "inner-child-i2a",
            listOf(stepL("i-start", "i-start", "START"), stepL("i-form", "i-form", "USER_INTERACTION"), stepL("i-end", "i-end", "END")),
            listOf(edge("i-start", "i-form"), edge("i-form", "i-end")),
        )
        val mid = childSpec(
            "OuterRef", "mid-child-i2a",
            listOf(
                stepL("m-start", "m-start", "START"), stepL("m-p1", "m-p1", "PARALLEL"), stepL("m-main", "m-main", "MATH"), stepL("m-end", "m-end", "END"),
                stepL("m-b1", "m-b1", "ACTION PROXY", """$actionI1,"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                stepL("InnerRef", "m-innerproxy", "WORKFLOW PROXY"),
                stepL("m-c1", "m-c1", "CATCH", """"catch_id":"C1""""), stepL("m-r1", "m-r1", "RETURN", ret("ABANDON")),
            ),
            listOf(edge("m-start", "m-p1"), edge("m-p1", "m-main"), edge("m-main", "m-end"), edge("m-p1", "m-b1"), edge("m-p1", "m-innerproxy"), edge("m-c1", "m-r1")),
            "$envI1,${children(inner)}",
        )
        val id = start(spec(
            "wf-i2a-regression",
            listOf(stepL("start", "p-start", "START"), stepL("OuterRef", "outer-proxy", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "outer-proxy"), conn("outer-proxy", "p-end")),
            children(mid),
        ))
        assertEquals(StepState.COMPLETED, state(id, "m-end"))
        assertEquals(StepState.WAITING_USER, state(id, "i-form"))
        assertEquals("inner-child-i2a", row(id, "i-form")!!.nodeOid)
        assertEquals(StepState.WAITING_ACTION, state(id, "m-innerproxy"))
        assertEquals(StepState.WAITING_ACTION, state(id, "m-b1"))
        assertEquals("running", status(id))

        submit(id, "m-b1", UserAction("fail", failureMode = "ERROR", error = "boom"), 0)
        pump()
        assertNull(row(id, "i-form"))
        assertNull(row(id, "m-innerproxy"))
        assertEquals(emptyMap<String, String>(), childActiveOf(engineState(id)))
        assertEquals("completed", status(id))
        assertEquals(StepState.COMPLETED, state(id, "outer-proxy"))
    }

    // ── I2b regression ("PROBE6"): mid-child RESTART tears down the grandchild's row and view ──

    @Test
    fun i2bMidChildRestartTearsDownTheGrandchildSoAttempt1FormCannotSatisfyAttempt2() {
        val inner = childSpec(
            "InnerRef", "inner-child-i2b",
            listOf(
                stepL("i-start", "i-start", "START"),
                stepL("i-form", "i-form", "USER_INTERACTION",
                    """"form_layout_config":[{"deviceType":"phone","canvasWidth":390,"canvasHeight":844,"elements":[{"type":"textInput","x":0,"y":0,"width":300,"height":40,"fieldName":"response","outputParameter":"answer"}]}],""" +
                        """"output_parameter_specifications":[{"id":"answer","target":"answer"}]"""),
                stepL("i-end", "i-end", "END"),
            ),
            listOf(edge("i-start", "i-form"), edge("i-form", "i-end")),
            """"output_parameter_specifications":[{"id":"answer","target":"answer"}]""",
        )
        val mid = childSpec(
            "OuterRef", "mid-child-i2b",
            listOf(
                stepL("m-start", "m-start", "START"), stepL("m-p1", "m-p1", "PARALLEL"),
                stepL("m-b1", "m-b1", "ACTION PROXY", """$actionI1,"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                stepL("InnerRef", "m-innerproxy", "WORKFLOW PROXY", """"output_parameter_specifications":[{"id":"answer","target":"answer"}]"""),
                stepL("m-end", "m-end", "END"), stepL("m-c1", "m-c1", "CATCH", """"catch_id":"C1""""),
                stepL("m-r1", "m-r1", "RETURN", ret("RESTART", """"restart_mode":"KEEP"""")),
            ),
            listOf(edge("m-start", "m-p1"), edge("m-p1", "m-b1"), edge("m-p1", "m-innerproxy"), edge("m-innerproxy", "m-end"), edge("m-c1", "m-r1")),
            "$envI1,${children(inner)}",
        )
        val id = start(spec(
            "wf-i2b-regression",
            listOf(stepL("start", "p-start", "START"), stepL("OuterRef", "outer-proxy", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "outer-proxy"), conn("outer-proxy", "p-end")),
            children(mid),
        ))
        val attempt1 = row(id, "i-form")!!
        assertEquals(StepState.WAITING_USER, attempt1.state)
        assertEquals(StepState.WAITING_ACTION, state(id, "m-b1"))

        submit(id, "m-b1", UserAction("fail", failureMode = "ERROR", error = "boom"), 0)
        pump()
        val iForms = store.transaction { steps(id) }.filter { it.stepOid == "i-form" }
        assertEquals(1, iForms.size)
        assertNotEquals(attempt1.id, iForms[0].id)
        assertEquals(StepState.WAITING_USER, iForms[0].state)
        assertEquals("running", status(id))

        submit(id, "i-form", answer("attempt-2-answer"), 1)
        pump()
        assertEquals(StepState.COMPLETED, state(id, "i-end"))
        assertEquals(StepState.COMPLETED, state(id, "m-innerproxy"))
        assertEquals("attempt-2-answer", childPropsOf(engineState(id), "mid-child-i2b")["answer"])
    }

    // ── M1 / M2: the parked proxy row itself ──

    @Test
    fun m1SubmittingDirectlyAgainstAParkedWorkflowProxyRowIsRejected() {
        val id = start(uiChildSpec("wf-m1-regression"))
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))
        val r = engine.submit(id, "proxy", UserAction("submit"), 0) as SubmitOutcome.Rejected
        assertTrue(r.message.contains("is not EXECUTING"))
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))
        assertEquals(0, traceOf(id).count { it.first == "proxy" && it.second == "COMPLETED" })
    }

    @Test
    fun m2ResumingAPausedWorkflowProxyRowRestoresWaitingAction() {
        val id = start(uiChildSpec("wf-m2-regression"))
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))
        submit(id, "proxy", UserAction("pause"), 0)
        assertEquals(StepState.PAUSED, state(id, "proxy"))
        submit(id, "proxy", UserAction("resume"), 1)
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))

        assertEquals(StepState.WAITING_USER, state(id, "c-form"))
        submit(id, "c-form", answer("still-works"), 2)
        pump()
        assertEquals("completed", status(id))
    }

    // ── I1: nested drains share one queue per context ──

    @Test
    fun i1NestedDrainsShareOneQueuePerContextNineEntryRootTrace() {
        val id = start(spec(
            "wf-i1-shared-queue",
            listOf(
                stepL("start", "s1", "START"), stepL("p1", "p1", "PARALLEL"), stepL("a", "a", "MATH"), stepL("a2", "a2", "MATH"),
                stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("x2", "x2", "MATH"), stepL("wa", "wa", "WAIT ALL"), stepL("end", "e1", "END"),
            ),
            listOf(conn("s1", "p1"), conn("p1", "a"), conn("p1", "proxy"), conn("a", "a2"), conn("a2", "wa"), conn("proxy", "x2"), conn("x2", "wa"), conn("wa", "e1")),
            children(childSpec("ChildRef", "child-i1-shared-queue", listOf(stepL("c-start", "c-start", "START"), stepL("c-end", "c-end", "END")), listOf(edge("c-start", "c-end")))),
        ))
        assertEquals("completed", status(id))
        val rows = traceRows(id)
        assertEquals(
            listOf("s1" to "COMPLETED", "p1" to "COMPLETED", "a" to "COMPLETED", "proxy" to "EXECUTING", "proxy" to "COMPLETED",
                "a2" to "COMPLETED", "x2" to "COMPLETED", "wa" to "COMPLETED", "e1" to "COMPLETED"),
            rows.filter { it.stepOid in setOf("s1", "p1", "a", "a2", "proxy", "x2", "wa", "e1") }.map { it.stepOid to it.state },
        )
        assertEquals(listOf("c-start" to "COMPLETED", "c-end" to "COMPLETED"), rows.filter { it.stepOid in setOf("c-start", "c-end") }.map { it.stepOid to it.state })
    }

    // ── F2: RESTART re-activating a proxy resets the child's trace order ──

    @Test
    fun f2RestartReActivatingAWorkflowProxyResetsTheChildTraceOrderBackToOne() {
        val id = start(spec(
            "wf-f2-restart-child",
            listOf(
                stepL("start", "p-start", "START"), stepL("p1", "p1", "PARALLEL"),
                stepL("trigger", "trigger", "ACTION PROXY", """"action_proxy_config":{"action_oid":"act-f2","environment_oid":"env-f2"},"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("wa", "wa", "WAIT ALL"), stepL("end", "p-end", "END"),
                stepL("c1", "c1", "CATCH", """"catch_id":"C1""""), stepL("r1", "r1", "RETURN", ret("RESTART", """"restart_mode":"KEEP"""")),
            ),
            listOf(conn("p-start", "p1"), conn("p1", "trigger"), conn("p1", "proxy"), conn("trigger", "wa"), conn("proxy", "wa"), conn("wa", "p-end"), conn("c1", "r1")),
            """"environment_specifications":[{"local_id":"env","oid":"env-f2","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[{"action_oid":"act-f2","action_name":"DoThing","action_library":"lib-1"}]}],""" +
                children(childSpec(
                    "ChildRef", "child-f2-restart",
                    listOf(stepL("c-start", "c-start", "START"), stepL("c-m1", "c-m1", "MATH"), stepL("c-m2", "c-m2", "MATH"), stepL("c-end", "c-end", "END")),
                    listOf(edge("c-start", "c-m1"), edge("c-m1", "c-m2"), edge("c-m2", "c-end")),
                )),
        ))
        val childOids = setOf("c-start", "c-m1", "c-m2", "c-end")
        assertEquals(
            listOf("c-start" to 1, "c-m1" to 2, "c-m2" to 3, "c-end" to 4),
            traceRows(id).filter { it.stepOid in childOids }.map { it.stepOid to it.orderIndex },
        )
        val proxy1 = row(id, "proxy")!!
        assertEquals(StepState.COMPLETED, proxy1.state)
        assertEquals(StepState.WAITING_ACTION, state(id, "trigger"))

        submit(id, "trigger", UserAction("fail", failureMode = "ERROR", error = "boom"), 0)
        pump()
        assertEquals("running", status(id))
        val proxy2 = row(id, "proxy")!!
        assertEquals(StepState.COMPLETED, proxy2.state)
        assertNotEquals(proxy1.id, proxy2.id)
        val child2 = traceRows(id).filter { it.stepOid in childOids }.map { Triple(it.stepOid, it.state, it.orderIndex) }
        assertEquals(8, child2.size)
        assertEquals(
            listOf(Triple("c-start", "COMPLETED", 1), Triple("c-m1", "COMPLETED", 2), Triple("c-m2", "COMPLETED", 3), Triple("c-end", "COMPLETED", 4)),
            child2.drop(4),
        )
    }

    // ── child-declared resources register at proxy activation ──

    @Test
    fun aChildDeclaredResourceRegistersAtProxyActivation() {
        val id = start(spec(
            "wf-child-res",
            listOf(stepL("start", "p-start", "START"), stepL("ChildRes", "proxy-res", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "proxy-res"), conn("proxy-res", "p-end")),
            children(childSpec(
                "ChildRes", "child-res",
                listOf(
                    stepL("c-start", "cr-start", "START"),
                    stepL("c-ui", "cr-ui", "USER_INTERACTION", """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"LibrarySingleUse","resource_source_type":"workflow","resource_source_oid":"child-res"}]"""),
                    stepL("c-end", "cr-end", "END"),
                ),
                listOf(edge("cr-start", "cr-ui"), edge("cr-ui", "cr-end")),
                """"resource_property_specifications":[{"name":"LibrarySingleUse","resource_type":"binary exclusive use"}]""",
            )),
        ))
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "cr-ui"))
        submit(id, "cr-ui", UserAction("button_press", buttonOutput = "done", formValues = emptyMap()), null)
        pump()
        assertEquals("completed", status(id))
    }

    // ── a child finishing inside the activation cascade, then a parking parent step ──

    @Test
    fun aChildThatCompletesDuringProxyActivationDoesNotSettleWhileTheNextParentStepWaits() {
        val id = start(spec(
            "wf-instant-child-form",
            listOf(stepL("start", "p-start", "START"), stepL("Kid", "proxy", "WORKFLOW PROXY"), stepL("ask", "ask", "USER_INTERACTION"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "proxy"), conn("proxy", "ask"), conn("ask", "p-end")),
            children(childSpec("Kid", "child-instant", listOf(stepL("c-start", "c-start", "START"), stepL("c-end", "c-end", "END")), listOf(edge("c-start", "c-end")))),
        ))
        assertEquals(StepState.COMPLETED, state(id, "proxy"))
        assertEquals(StepState.WAITING_USER, state(id, "ask"))
        assertEquals("running", status(id))
        submit(id, "ask", UserAction("submit"), 0)
        pump()
        assertEquals(StepState.COMPLETED, state(id, "p-end"))
        assertEquals("completed", status(id))
    }
}
