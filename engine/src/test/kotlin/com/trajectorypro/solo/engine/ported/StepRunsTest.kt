package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.store.StepRunRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/step-runs.test.ts (C.2.4, E.2.6): one step_run row per execution —
 * loops, submissions, failures (caught and uncaught), sub-workflow node paths, stop, abort, the
 * give-up path, force-complete and settle-time `cancelled` rows.
 *
 * Adapted: "a claimed submit records the claimant's login name" and "the actor is credited only
 * once" — standalone has no claims, so the submitting operator is [MissionEngine.submit]'s `actor`
 * name (the reference's claimant login name); there is no `performed_by_user_id`. The runtime label
 * is the engine-minted one, not the reference's seeded `RW-1`. Every case is ported.
 */
internal class StepRunsTest : ControlTestBase() {

    private fun runsOf(id: String, oid: String): List<StepRunRow> =
        store.transaction { stepRuns(id) }.filter { it.stepOid == oid }.sortedBy { it.runNumber }

    private fun JsonObject?.str(k: String): String? = (this?.get(k) as? JsonPrimitive)?.content
    private fun path(proxyRun: Int, proxy: String = "proxy", name: String = "Kid"): JsonArray = JsonArray(listOf(JsonObject(linkedMapOf(
        "proxyStepOid" to JsonPrimitive(proxy), "proxyRun" to JsonPrimitive(proxyRun), "workflowName" to JsonPrimitive(name),
    ))))
    private val noPath = JsonArray(emptyList())
    private fun obj(vararg kv: Pair<String, String>): JsonObject = JsonObject(kv.associate { it.first to JsonPrimitive(it.second) as JsonElement })

    private val yesNo = """"yes_no_config":{"yes_value":"true","no_value":"false"}"""
    private fun press(v: String) = UserAction("button_press", buttonOutput = v)
    private fun failBoom() = UserAction("fail", failureMode = "ERROR", error = "boom")

    private val bump = step(
        "bump", "SCRIPT",
        """"script_config":{"source":"output.n = String(Number(n) + 1);"},"input_parameter_specifications":[{"id":"n","default_value":"N.Value","value_type":"property"}],"output_parameter_specifications":[{"id":"n","target":"N.Value"}]""",
    )
    private val nProp = """"value_property_specifications":[{"name":"N","entries":[{"name":"Value","value":"0"}]}]"""

    /** START -> bump (n = n + 1) -> ask -> [true] bump | [false] END */
    private fun loopSpec(oid: String = "wf-sr-loop") = spec(
        oid,
        listOf(step("start", "START"), bump, step("ask", "YES_NO", yesNo), step("end", "END")),
        listOf(conn("start", "bump"), conn("bump", "ask"), conn("ask", "bump", "true"), conn("ask", "end", "false")),
        nProp,
    )

    @Test
    fun aLoopRecordsOneRowPerExecutionWithRunNumbersAndDistinctParameters() {
        val id = start(loopSpec())
        listOf("true", "true", "false").forEachIndexed { i, a -> submit(id, "ask", press(a), i); pump() }
        assertEquals("completed", status(id))
        val label = inst(id).runtimeLabel

        val bumps = runsOf(id, "bump")
        assertEquals(listOf(1, 2, 3), bumps.map { it.runNumber })
        assertEquals(listOf("0", "1", "2"), bumps.map { it.inputParameters.str("n") })
        assertEquals(listOf("1", "2", "3"), bumps.map { it.outputParameters.str("n") })
        assertTrue(bumps.all { it.result == "completed" && it.performedByKind == "script" && it.stepType == "SCRIPT" })
        assertTrue(bumps.all { it.runtimeLabel == label && it.stepName == "bump" && it.nodePath == noPath })

        val asks = runsOf(id, "ask")
        assertEquals(3, asks.size)
        assertTrue(asks.all { it.performedByKind == "user" && it.performedByLoginName == null })
        assertEquals(listOf(1, 2, 3), asks.map { it.runNumber })

        for (oid in listOf("start", "end")) {
            val rows = runsOf(id, oid)
            assertEquals(1, rows.size)
            assertEquals("system", rows[0].performedByKind)
        }
        for (r in bumps + runsOf(id, "start")) {
            assertNotNull(r.startedAt)
            assertEquals(r.finishedAt, r.startedAt)
        }
    }

    @Test
    fun aSubmitWithAnOperatorNameRecordsIt() {
        val id = start(spec("wf-sr-claim",
            listOf(step("start", "START"), step("ui", "USER_INTERACTION"), step("sc", "SCRIPT", """"script_config":{"source":"output.x = 'y';"}"""), step("end", "END")),
            chain("start", "ui", "sc", "end")))
        val ui = row(id, "ui")!!
        accepted(engine.submit(id, "ui", UserAction("submit"), null, actor = "jdoe"))
        pump()
        assertEquals("completed", status(id))
        val uiRun = runsOf(id, "ui").single()
        assertEquals("jdoe", uiRun.performedByLoginName)
        assertEquals("user", uiRun.performedByKind)
        assertEquals("completed", uiRun.result)
        assertEquals(ui.id, uiRun.stepInstanceId)
        assertNotNull(uiRun.startedAt)
        val scRun = runsOf(id, "sc").single()
        assertEquals("script", scRun.performedByKind)
        assertEquals(null, scRun.performedByLoginName)
    }

    @Test
    fun aFailedScriptRecordsResultFailedWithTheError() {
        val id = start(spec("wf-sr-fail",
            listOf(step("start", "START"), step("sc", "SCRIPT", """"script_config":{"source":"throw new Error('kaboom');"}"""), step("end", "END")),
            chain("start", "sc", "end")))
        assertEquals("errored", status(id))
        val rows = runsOf(id, "sc")
        assertEquals(1, rows.size)
        assertEquals("failed", rows[0].result)
        assertTrue(rows[0].error!!.contains("kaboom"))
    }

    private fun caughtSpec(oid: String) = spec(oid,
        listOf(
            step("start", "START"), step("trig", "USER_INTERACTION", """"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
            step("end", "END"), step("c1", "CATCH", """"catch_id":"C1""""), step("r1", "RETURN", ret("COMPLETE")),
        ),
        listOf(conn("start", "trig"), conn("trig", "end"), conn("c1", "r1")))

    @Test
    fun aCaughtFailureRecordsResultCaught() {
        val id = start(caughtSpec("wf-sr-caught"))
        submit(id, "trig", failBoom(), 0)
        pump()
        assertEquals("completed", status(id))
        val caught = runsOf(id, "trig").filter { it.result == "caught" }
        assertEquals(1, caught.size)
        assertEquals(1, caught[0].runNumber)
        assertEquals("boom", caught[0].error)
        assertEquals("user", caught[0].performedByKind)
    }

    /** START -> proxy (child Kid parks on its own form) -> ask -> [true] proxy | [false] END. */
    private fun childLoopSpec(oid: String = "wf-sr-child") = spec(oid,
        listOf(stepL("start", "p-start", "START"), stepL("Kid", "proxy", "WORKFLOW PROXY"), stepL("ask", "ask", "YES_NO", yesNo), stepL("end", "p-end", "END")),
        listOf(conn("p-start", "proxy"), conn("proxy", "ask"), conn("ask", "proxy", "true"), conn("ask", "p-end", "false")),
        children(childSpec("Kid", "child-kid",
            listOf(stepL("c-start", "c-start", "START"), stepL("c-form", "c-form", "USER_INTERACTION"), stepL("c-end", "c-end", "END")),
            listOf(edge("c-start", "c-form"), edge("c-form", "c-end")))))

    @Test
    fun childStepsCarryNodePathWithTheProxyRun() {
        val id = start(childLoopSpec())
        // The reference runs on the wall clock; each pass must start strictly later (proxyRun counts earlier starts).
        advance(1); submit(id, "c-form", UserAction("submit"), 0); pump()
        advance(1); submit(id, "ask", press("true"), 1); pump()
        advance(1); submit(id, "c-form", UserAction("submit"), 2); pump()
        advance(1); submit(id, "ask", press("false"), 3); pump()
        assertEquals("completed", status(id))
        for (oid in listOf("c-start", "c-form", "c-end")) {
            val rows = runsOf(id, oid)
            assertEquals(listOf(1, 2), rows.map { it.runNumber }, oid)
            assertEquals(listOf(path(1), path(2)), rows.map { it.nodePath }, oid)
        }
        val proxy = runsOf(id, "proxy")
        assertEquals(listOf(1, 2), proxy.map { it.runNumber })
        assertTrue(proxy.all { it.nodePath == noPath && it.performedByKind == "system" })
    }

    @Test
    fun stopRecordsStoppedRowsForActiveSteps() {
        val id = start(loopSpec("wf-sr-stop"))
        assertEquals(StepState.WAITING_USER, state(id, "ask"))
        accepted(engine.stop(id))
        pump()
        assertEquals("stopped", status(id))
        assertEquals(listOf("stopped"), runsOf(id, "ask").map { it.result })
    }

    @Test
    fun forceCompleteRecordsTheOperator() {
        val id = start(spec("wf-sr-fc",
            listOf(step("s", "START"), step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":600}"""), step("e", "END")),
            chain("s", "g", "e"), """"schemaVersion":"5.0""""))
        val g = row(id, "g")!!
        accepted(engine.forceComplete(id, g.id, actor = "fcop"))
        pump()
        assertEquals("completed", status(id))
        val rows = runsOf(id, "g")
        assertEquals(1, rows.size)
        assertEquals("completed", rows[0].result)
        assertEquals("user", rows[0].performedByKind)
        assertEquals("fcop", rows[0].performedByLoginName)
    }

    @Test
    fun returnAbandonRecordsCancelledForAnActiveSibling() {
        val id = start(spec("wf-sr-abandon",
            listOf(
                step("start", "START"), step("p1", "PARALLEL"),
                step("trig", "USER_INTERACTION", """"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                step("sibling", "USER_INTERACTION"), step("wa", "WAIT ALL"), step("end", "END"),
                step("c1", "CATCH", """"catch_id":"C1""""), step("r1", "RETURN", ret("ABANDON")),
            ),
            listOf(conn("start", "p1"), conn("p1", "trig"), conn("p1", "sibling"), conn("trig", "wa"), conn("sibling", "wa"), conn("wa", "end"), conn("c1", "r1"))))
        submit(id, "trig", failBoom(), 0)
        pump()
        assertEquals("aborted", status(id))
        assertEquals(listOf("cancelled"), runsOf(id, "sibling").map { it.result })
        assertEquals(listOf("caught"), runsOf(id, "trig").map { it.result })
    }

    @Test
    fun anEscalatedChildFailureRecordsCancelledForTheTornDownChildStepsWithTheirNodePath() {
        val id = start(spec("wf-sr-escalate",
            listOf(stepL("start", "p-start", "START"), stepL("Kid", "proxy", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "proxy"), conn("proxy", "p-end")),
            children(childSpec("Kid", "child-esc",
                listOf(
                    stepL("c-start", "c-start", "START"), stepL("c-par", "c-par", "PARALLEL"), stepL("c-form", "c-form", "USER_INTERACTION"),
                    stepL("c-bad", "c-bad", "SCRIPT", """"script_config":{"source":"throw new Error('kaboom');"}"""),
                    stepL("c-wa", "c-wa", "WAIT ALL"), stepL("c-end", "c-end", "END"),
                ),
                listOf(edge("c-start", "c-par"), edge("c-par", "c-form"), edge("c-par", "c-bad"), edge("c-form", "c-wa"), edge("c-bad", "c-wa"), edge("c-wa", "c-end"))))))
        assertEquals("errored", status(id))
        val form = runsOf(id, "c-form").single()
        assertEquals("cancelled", form.result)
        assertEquals(path(1), form.nodePath)
        val bad = runsOf(id, "c-bad").single()
        assertEquals("failed", bad.result)
        assertEquals(path(1), bad.nodePath)
        assertEquals(listOf("failed" to noPath), runsOf(id, "proxy").map { it.result to it.nodePath })
    }

    /** The child loop, parked inside the child on [pass]. */
    private fun parkChildOnPass(pass: Int): String {
        val id = start(childLoopSpec("wf-sr-child-p$pass"))
        if (pass == 2) {
            advance(1); submit(id, "c-form", UserAction("submit"), 0); pump()
            advance(1); submit(id, "ask", press("true"), 1); pump()
        }
        assertEquals(StepState.WAITING_USER, state(id, "c-form"))
        return id
    }

    @Test
    fun abortWithTheChildParkedOnPass1RecordsProxyRun1OnTheChild() = abortWithChildParked(1)

    @Test
    fun abortWithTheChildParkedOnPass2RecordsProxyRun2OnTheChild() = abortWithChildParked(2)

    private fun abortWithChildParked(pass: Int) {
        val id = parkChildOnPass(pass)
        accepted(engine.abort(id))
        pump()
        assertEquals("aborted", status(id))
        val last = runsOf(id, "c-form").last()
        assertEquals("aborted", last.result)
        assertEquals(path(pass), last.nodePath)
        assertEquals(if (pass == 1) listOf("aborted") else listOf("completed", "aborted"), runsOf(id, "proxy").map { it.result })
    }

    @Test
    fun theGiveUpPathRecordsFailedRunsWithTheRightProxyRun() {
        val id = parkChildOnPass(2)
        engine.settleFailedInstance(id, RuntimeException("poisoned"))
        assertEquals("errored", status(id))
        val last = runsOf(id, "c-form").last()
        assertEquals("failed", last.result)
        assertEquals("poisoned", last.error)
        assertEquals(path(2), last.nodePath)
        assertEquals(listOf("completed", "failed"), runsOf(id, "proxy").map { it.result })
    }

    @Test
    fun theActorIsCreditedOnlyOncePerTransaction() {
        val id = start(caughtSpec("wf-sr-actor-once"))
        accepted(engine.submit(id, "trig", failBoom(), null, actor = "jroe"))
        pump()
        assertEquals("completed", status(id))
        assertEquals(listOf("caught" to "jroe", "completed" to null), runsOf(id, "trig").map { it.result to it.performedByLoginName })
    }

    @Test
    fun anUncaughtFailureOnOneBranchRecordsCancelledForTheStepParkedOnAnother() {
        val id = start(spec("wf-sr-settle-cancel",
            listOf(
                step("start", "START"), step("p1", "PARALLEL"), step("bad", "SCRIPT", """"script_config":{"source":"throw new Error('kaboom');"}"""),
                step("ask", "YES_NO", yesNo), step("wa", "WAIT ALL"), step("end", "END"),
            ),
            listOf(conn("start", "p1"), conn("p1", "ask"), conn("p1", "bad"), conn("bad", "wa"), conn("ask", "wa"), conn("wa", "end"))))
        assertEquals("errored", status(id))
        assertEquals(listOf("failed"), runsOf(id, "bad").map { it.result })
        assertEquals(listOf("cancelled"), runsOf(id, "ask").map { it.result })
    }

    private fun uiSpec(oid: String) = spec(oid, listOf(step("start", "START"), step("g", "USER_INTERACTION"), step("end", "END")), chain("start", "g", "end"))

    @Test
    fun aCompletedRunRecordsNoCancelledRows() {
        val id = start(uiSpec("wf-sr-no-cancel"))
        submit(id, "g", UserAction("submit"), 0)
        pump()
        assertEquals("completed", status(id))
        assertEquals(0, store.transaction { stepRuns(id) }.count { it.result == "cancelled" })
    }

    @Test
    fun anAbortedRunKeepsItsAbortedRowsAndGetsNoExtraCancelledOnes() {
        val id = start(uiSpec("wf-sr-abort-no-extra"))
        accepted(engine.abort(id))
        pump()
        assertEquals("aborted", status(id))
        assertEquals(listOf("aborted"), runsOf(id, "g").map { it.result })
    }

    @Test
    fun aReEnteredGateThatOpensAtOnceRecordsItsOwnStartNotThePreviousRuns() {
        val startAt = clock.nowMs
        val id = start(spec("wf-sr-gate-loop",
            listOf(
                step("start", "START"), bump,
                step("gate", "GATE", """"gate_config":{"mode":"condition_or_timer","delay_seconds":60,"cycle_seconds":10,"source":"return Number(n) >= 2;"},"input_parameter_specifications":[{"id":"n","default_value":"N.Value","value_type":"property"}]"""),
                step("ask", "YES_NO", yesNo), step("end", "END"),
            ),
            listOf(conn("start", "bump"), conn("bump", "gate"), conn("gate", "ask"), conn("ask", "bump", "true"), conn("ask", "end", "false")),
            """"schemaVersion":"5.0",$nProp"""))
        assertEquals(StepState.WAITING_GATE, state(id, "gate"))
        advance(60)
        pump()
        assertEquals(StepState.WAITING_USER, state(id, "ask"))

        advance(3600)
        val pass2At = clock.nowMs
        submit(id, "ask", press("true"), 0); pump()
        submit(id, "ask", press("false"), 1); pump()
        assertEquals("completed", status(id))

        val gate = runsOf(id, "gate")
        assertEquals(listOf(1, 2), gate.map { it.runNumber })
        assertEquals(startAt, gate[0].startedAt)
        assertTrue(gate[1].startedAt!! >= gate[0].finishedAt)
        assertEquals(pass2At, gate[1].startedAt)
    }

    @Test
    fun theFirstStepRecordsOnlyItsOwnDeclaredInputsNotTheRunsStartingParameters() {
        val id = start(spec("wf-sr-first-inputs",
            listOf(
                step("start", "START"),
                step("first", "SCRIPT", """"script_config":{"source":"output.out = size;"},"input_parameter_specifications":[{"id":"size","default_value":"Size","value_type":"property"}],"output_parameter_specifications":[{"id":"out","target":"Out"}]"""),
                step("none", "SCRIPT", """"script_config":{"source":""}"""), step("end", "END"),
            ),
            chain("start", "first", "none", "end"),
            """"starting_parameter_specifications":[{"id":"Size","default_value":"large"},{"id":"OrderNumber","default_value":"7"}]"""))
        assertEquals("completed", status(id))
        val first = runsOf(id, "first").single()
        assertEquals(obj("size" to "large"), first.inputParameters)
        assertEquals(obj("out" to "large"), first.outputParameters)
        assertEquals(JsonObject(emptyMap()), runsOf(id, "none").single().inputParameters)
    }
}
