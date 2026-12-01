package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of the non-action-server cases of MissionEngine/test/controls.test.ts (control passes, C.1.6-C.1.8,
 * C.1.10). The reference's `runControlPass(db, deps)` is one [MissionEngine.runOnce] here (the control
 * pass is the last unit; the seeded instances have no other work).
 *
 * v1 has no action client. Ported as the reference wrote them: abort from queued / from running /
 * from paused / from stopping, the three DAO round trips, the bounded control-pass retry and its two
 * follow-up fixes, the resume drains (deferred routing exactly once, Critical 3), the deferred-failure
 * replays and the stop's resolution of an already-deferred failure. Where a reference case hand-seeds a
 * deferred failure through `applyActionTerminal` (an action terminal arriving mid-pause, v2), the
 * same engine_state.deferredFailures entry is seeded directly; where it poisons a PAUSING pass with an
 * action row (only an action row makes runPausing resolve a node), a STOPPING pass with a user row on
 * a bogus node is poisoned instead — the recovery under test is the same.
 *
 * Not ported (v2 — action server: PAUSE/RESUME/STOP/ABORT commands, capabilities, unreachable servers,
 * send-failure undo, invoke races, action timeouts): every pause test with an action
 * (supporting/unsupporting, unreachable, retried, refused, undo, failed RESUME), "mid-pause completion",
 * "stop: ... commands supporting actions", "Critical 2 fix", every STOP-to-unknown-server test, "I2
 * heartbeat", "M2 fix", "Critical 4 fix", "Important 2 fix" (the paused-duration shift of `started_at`
 * is covered below without the timeout), and "stop with a live child action" (a dispatched child
 * action whose terminal arrives through the action client). Ported with Task 13 (WORKFLOW PROXY):
 * "deferred failure inside a child context" (the deferred failure seeded directly, as above),
 * "Critical 3 fix, child variant", pause / abort / stop over an active child, stop over nested
 * children, and stop over a proxy row with no childActive entry.
 */
internal class ControlsTest : ControlTestBase() {

    private val actionCfg = """"action_proxy_config":{"action_oid":"act-1","environment_oid":"env-1"}"""
    private val uiOnly = spec("wf-ui-only", listOf(step("start", "START"), step("ui", "USER_INTERACTION"), step("end", "END")), chain("start", "ui", "end"))

    @Test
    fun midPauseFailureIsDeferredThenReplayedThroughTheRealTryCatchOnResume() {
        val s = spec("wf-midpause-fail", listOf(
            step("start", "START"),
            step("act-b", "ACTION PROXY", """$actionCfg,"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
            step("end", "END"),
            step("c1", "CATCH", """"catch_id":"C1","output_parameter_specifications":[{"id":"Reason","target":"Ctx.Mode"}]"""),
            step("r1", "RETURN", ret("ABANDON")),
        ), listOf(conn("start", "act-b"), conn("c1", "r1")),
            """$ENV_SPECS,"value_property_specifications":[{"name":"Ctx","entries":[{"name":"Mode","value":""}]}]""")
        val id = seedInstance(s, "paused", """{"deferredFailures":[{"stepOid":"act-b","mode":"ERROR","message":"boom"}]}""")
        insertStep(id, "wf-midpause-fail", "act-b", "ACTION PROXY", StepState.WAITING_ACTION)

        accepted(engine.resume(id))
        assertTrue(engine.runOnce())

        assertNull(row(id, "act-b")) // caught: idled-and-deleted, not ERRORED
        assertFalse(trace(id).any { it.first == "act-b" && it.second == "ERRORED" })
        assertEquals("aborted", status(id)) // ABANDON's own settle
        assertEquals("ERROR", prop(id, "Ctx.Mode")) // CATCH ran for real
        assertEquals(JsonArray(emptyList()), engineState(id)["deferredFailures"])
    }

    @Test
    fun multipleSimultaneousDeferredFailuresAllReplayThroughTheirOwnRealTryCatchOnOneResume() {
        val s = spec("wf-multi-fail", listOf(
            step("start", "START"),
            step("act-x", "ACTION PROXY", """$actionCfg,"try_specifications":[{"mode":"ERROR","catch_id":"CX"}]"""),
            step("act-y", "ACTION PROXY", """$actionCfg,"try_specifications":[{"mode":"ERROR","catch_id":"CY"}]"""),
            step("cx", "CATCH", """"catch_id":"CX","output_parameter_specifications":[{"id":"Reason","target":"Ctx.X"}]"""),
            step("rx", "RETURN", ret("COMPLETE")),
            step("cy", "CATCH", """"catch_id":"CY","output_parameter_specifications":[{"id":"Reason","target":"Ctx.Y"}]"""),
            step("ry", "RETURN", ret("COMPLETE")),
            step("tail-x", "SCRIPT", """"script_config":{"source":""}"""),
            step("tail-y", "SCRIPT", """"script_config":{"source":""}"""),
            step("end", "END"),
        ), listOf(conn("start", "act-x"), conn("start", "act-y"), conn("act-x", "tail-x"), conn("act-y", "tail-y"), conn("cx", "rx"), conn("cy", "ry")),
            """$ENV_SPECS,"value_property_specifications":[{"name":"Ctx","entries":[{"name":"X","value":""},{"name":"Y","value":""}]}]""")
        val id = seedInstance(s, "paused",
            """{"deferredFailures":[{"stepOid":"act-x","mode":"ERROR","message":"boom-x"},{"stepOid":"act-y","mode":"ERROR","message":"boom-y"}]}""")
        insertStep(id, "wf-multi-fail", "act-x", "ACTION PROXY", StepState.WAITING_ACTION)
        insertStep(id, "wf-multi-fail", "act-y", "ACTION PROXY", StepState.WAITING_ACTION)

        accepted(engine.resume(id))
        assertTrue(engine.runOnce())

        val t = trace(id)
        assertTrue(Triple("cx", "COMPLETED", null) in t)
        assertTrue(Triple("cy", "COMPLETED", null) in t)
        for (oid in listOf("act-x", "tail-x", "act-y", "tail-y")) assertEquals(StepState.COMPLETED, state(id, oid), oid)
        assertEquals("ERROR", prop(id, "Ctx.X"))
        assertEquals("ERROR", prop(id, "Ctx.Y"))
        assertEquals(JsonArray(emptyList()), engineState(id)["deferredFailures"])
    }

    @Test
    fun resumeDeferredSuccessorsMaterializeExactlyOnceAndAPausedRowResumesWithItsBudgetShifted() {
        val s = spec("wf-resume", listOf(
            step("start", "START"), step("act-a", "ACTION PROXY", actionCfg),
            step("tail-a", "SCRIPT", """"script_config":{"source":"output.done = 'yes';"},"output_parameter_specifications":[{"id":"done","target":"TailRan"}]"""),
            step("act-c", "ACTION PROXY", actionCfg), step("end", "END"),
        ), listOf(conn("start", "act-a"), conn("act-a", "tail-a"), conn("start", "act-c")), ENV_SPECS)
        // act-a already COMPLETED while paused (its routing deferred); act-c sat PAUSED for 10 s.
        val id = seedInstance(s, "resuming", """{"deferredRouting":["act-a"],"pausedAt":{"act-c":$T0}}""")
        insertStep(id, "wf-resume", "act-a", "ACTION PROXY", StepState.COMPLETED) { copy(completedAt = clock.nowMs) }
        insertStep(id, "wf-resume", "act-c", "ACTION PROXY", StepState.PAUSED)
        advance(10)

        assertTrue(engine.runOnce())

        val actC = row(id, "act-c")!!
        assertEquals(StepState.WAITING_ACTION, actC.state)
        assertNotNull(actC.wakeAt)
        assertEquals(T0 + 10_000, actC.startedAt) // controller Ruling B: suspended for the paused 10 s
        assertTrue(Triple("act-c", "EXECUTING", null) in trace(id))
        val tails = store.transaction { steps(id) }.filter { it.stepOid == "tail-a" }
        assertEquals(1, tails.size)
        assertEquals(StepState.COMPLETED, tails[0].state)
        assertEquals("running", status(id))
        assertEquals(JsonArray(emptyList()), engineState(id)["deferredRouting"])
    }

    @Test
    fun resumeDrainsADeferredCompletionAllTheWayThroughSettleIfComplete() {
        val s = spec("wf-c3", listOf(step("start", "START"), step("act", "ACTION PROXY", actionCfg), step("end", "END")), listOf(conn("act", "end")))
        val id = seedInstance(s, "resuming", """{"deferredRouting":["act"]}""")
        insertStep(id, "wf-c3", "act", "ACTION PROXY", StepState.COMPLETED) { copy(completedAt = clock.nowMs) }

        assertTrue(engine.runOnce())

        assertEquals(StepState.COMPLETED, state(id, "end"))
        assertEquals("completed", status(id))
        assertEquals("completed", inst(id).finalState)
        assertNotNull(inst(id).endedAt)
        assertFalse(engine.runOnce()) // nothing further anywhere
    }

    @Test
    fun stopResolvesAnAlreadyDeferredFailureAndCancelsANeverInvokedActionRowInsteadOfWedging() {
        val s = spec("wf-stop-wedge", listOf(step("start", "START"), step("act-deferred", "ACTION PROXY", actionCfg),
            step("act-never-invoked", "ACTION PROXY", actionCfg), step("end", "END")), emptyList(), ENV_SPECS)
        val id = seedInstance(s, "paused", """{"deferredFailures":[{"stepOid":"act-deferred","mode":"ERROR","message":"boom"}]}""")
        insertStep(id, "wf-stop-wedge", "act-deferred", "ACTION PROXY", StepState.WAITING_ACTION)
        insertStep(id, "wf-stop-wedge", "act-never-invoked", "ACTION PROXY", StepState.WAITING_ACTION)

        accepted(engine.stop(id))
        assertTrue(engine.runOnce())

        val deferred = row(id, "act-deferred")!!
        assertEquals(StepState.ERRORED, deferred.state) // resolved honestly, no TRY/CATCH
        assertNull(deferred.wakeAt)
        assertTrue(Triple("act-deferred", "ERRORED", "boom") in trace(id))
        assertEquals(StepState.CANCELLED, state(id, "act-never-invoked"))
        assertEquals("stopped", status(id))
        assertEquals("stopped", inst(id).finalState)
        assertEquals(JsonArray(emptyList()), engineState(id)["deferredFailures"])
    }

    @Test
    fun v1StopCancelsNeverStartedAndParkedStepsWithoutTraceAndDrainsToStopped() {
        val s = spec("wf-stop", listOf(step("start", "START"), step("ready-1", "SCRIPT", """"script_config":{"source":""}"""),
            step("ui-1", "USER_INTERACTION"), step("act-1", "ACTION PROXY", actionCfg), step("end", "END")), emptyList(), ENV_SPECS)
        val id = seedInstance(s, "stopping")
        insertStep(id, "wf-stop", "ready-1", "SCRIPT", StepState.READY)
        insertStep(id, "wf-stop", "ui-1", "USER_INTERACTION", StepState.WAITING_USER)
        insertStep(id, "wf-stop", "act-1", "ACTION PROXY", StepState.WAITING_ACTION)

        assertTrue(engine.runOnce())

        assertEquals(StepState.CANCELLED, state(id, "ready-1"))
        assertEquals(StepState.CANCELLED, state(id, "ui-1"))
        assertEquals(StepState.CANCELLED, state(id, "act-1"))
        assertFalse(trace(id).any { it.first == "ready-1" || it.first == "ui-1" })
        assertEquals("stopped", status(id))
        val runs = store.transaction { stepRuns(id) }.associate { it.stepOid to it.result }
        assertEquals(mapOf("ui-1" to "stopped", "act-1" to "stopped"), runs) // a READY step never started
    }

    @Test
    fun v1PauseLeavesANeverInvokedActionRowUntouchedAndSettlesPausedAtOnce() {
        val s = spec("wf-pause", listOf(step("start", "START"), step("act-a", "ACTION PROXY", actionCfg), step("end", "END")), chain("start", "act-a", "end"), ENV_SPECS)
        val id = start(s)
        assertEquals(StepState.WAITING_ACTION, state(id, "act-a"))
        accepted(engine.pause(id))
        assertEquals("pausing", status(id))
        pump()
        assertEquals("paused", status(id))
        assertEquals(StepState.WAITING_ACTION, state(id, "act-a"))
        assertFalse(trace(id).any { it.second == "PAUSED" })
    }

    @Test
    fun abortFromQueuedNeverStartedSettlesImmediatelyWithAnEmptyTrace() {
        val s = spec("wf-abort-q", listOf(step("start", "START"), step("end", "END")), emptyList())
        val id = seedInstance(s, "aborting", neverStarted = true)
        assertTrue(engine.runOnce())
        assertEquals("aborted", status(id))
        assertEquals("aborted", inst(id).finalState)
        assertNull(inst(id).startedAt)
        assertEquals(emptyList<Any>(), trace(id))
    }

    @Test
    fun abortFromRunningReadyCancelledActiveStepsAbortedInstanceSettlesAborted() {
        val s = spec("wf-abort-r", listOf(step("start", "START"), step("ready-1", "SCRIPT"), step("ui-1", "USER_INTERACTION"),
            step("act-1", "ACTION PROXY", actionCfg), step("done-1", "SCRIPT"), step("end", "END")), emptyList(), ENV_SPECS)
        val id = seedInstance(s, "aborting")
        insertStep(id, "wf-abort-r", "ready-1", "SCRIPT", StepState.READY)
        insertStep(id, "wf-abort-r", "ui-1", "USER_INTERACTION", StepState.WAITING_USER)
        insertStep(id, "wf-abort-r", "act-1", "ACTION PROXY", StepState.WAITING_ACTION)
        insertStep(id, "wf-abort-r", "done-1", "SCRIPT", StepState.COMPLETED) { copy(completedAt = clock.nowMs) }

        assertTrue(engine.runOnce())

        assertEquals(StepState.CANCELLED, state(id, "ready-1"))
        assertEquals(StepState.ABORTED, state(id, "ui-1"))
        assertEquals(StepState.ABORTED, state(id, "act-1"))
        assertEquals(StepState.COMPLETED, state(id, "done-1"))
        val t = trace(id)
        assertTrue(Triple("ui-1", "ABORTED", null) in t)
        assertTrue(Triple("act-1", "ABORTED", null) in t)
        assertFalse(t.any { it.first == "ready-1" })
        assertEquals("aborted", status(id))
        assertEquals("aborted", inst(id).finalState)
    }

    @Test
    fun abortFromPausedAPausedActionStepIsAborted() {
        val s = spec("wf-abort-p", listOf(step("start", "START"), step("act-2", "ACTION PROXY", actionCfg), step("end", "END")), emptyList(), ENV_SPECS)
        val id = seedInstance(s, "aborting")
        insertStep(id, "wf-abort-p", "act-2", "ACTION PROXY", StepState.PAUSED)
        engine.runOnce()
        assertEquals(StepState.ABORTED, state(id, "act-2"))
        assertEquals("aborted", status(id))
    }

    @Test
    fun abortFromStoppingAParkedWaitAllIsAborted() {
        val s = spec("wf-abort-s", listOf(step("start", "START"), step("wa", "WAIT ALL"), step("end", "END")), emptyList())
        val id = seedInstance(s, "aborting")
        insertStep(id, "wf-abort-s", "wa", "WAIT ALL", StepState.EXECUTING)
        assertTrue(engine.runOnce())
        assertEquals(StepState.ABORTED, state(id, "wa"))
        assertTrue(Triple("wa", "ABORTED", null) in trace(id))
        assertEquals("aborted", status(id))
    }

    @Test
    fun daoRoundTripPauseThenResumeInstanceStaysCompletable() {
        val id = start(uiOnly)
        assertEquals(StepState.WAITING_USER, state(id, "ui"))
        accepted(engine.pause(id))
        assertEquals("pausing", status(id))
        pump()
        assertEquals("paused", status(id))
        accepted(engine.resume(id))
        assertEquals("resuming", status(id))
        pump()
        assertEquals("running", status(id))
        submit(id, "ui")
        pump()
        assertEquals("completed", status(id))
    }

    @Test
    fun daoRoundTripStopCancelsTheParkedStepAndSettlesStopped() {
        val id = start(uiOnly)
        accepted(engine.stop(id))
        assertEquals("stopping", status(id))
        pump()
        assertEquals("stopped", status(id))
        assertEquals("stopped", inst(id).finalState)
        assertEquals(StepState.CANCELLED, state(id, "ui"))
    }

    @Test
    fun daoRoundTripAbortFromRunningSettlesAborted() {
        val id = start(uiOnly)
        accepted(engine.abort(id))
        assertEquals("aborting", status(id))
        pump()
        assertEquals("aborted", status(id))
        assertEquals(StepState.ABORTED, state(id, "ui"))
    }

    @Test
    fun requestRulesAndControlEvents() {
        val id = start(uiOnly)
        assertEquals("RUNTIME_INVALID_STATE", rejected(engine.resume(id)))
        assertEquals("RUNTIME_NOT_FOUND", rejected(engine.pause("nope")))
        accepted(engine.stop(id, reason = "line down", actor = JANE))
        val ev = store.transaction { controlEvents(id) }.single()
        assertEquals(listOf("stop", "request", "running", "stopping", "user", JANE, "line down"),
            listOf(ev.verb, ev.effect, ev.fromStatus, ev.toStatus, ev.actorKind, ev.actorLoginName, ev.reason))
        assertEquals("cannot pause from stopping", (engine.pause(id) as com.trajectorypro.solo.engine.core.SubmitOutcome.Rejected).message)
    }

    private fun setUpdatedAt(id: String, ms: Long) = store.transaction { updateInstance(instance(id)!!.copy(updatedAt = ms)) }
    private fun attempts(id: String) = (engineState(id)["controlPassAttempts"] as JsonPrimitive).int

    @Test
    fun aThrowingControlPassIsBoundedRetriedThenSettledErroredWithoutStarvingAHealthyInstance() {
        val poisonedSpec = spec("wf-poisoned", listOf(step("start", "START"), step("ui", "USER_INTERACTION"), step("end", "END")), emptyList())
        val poisoned = seedInstance(poisonedSpec, "stopping")
        // A row whose node_oid resolves to nothing: the stopping pass throws resolving it, every time.
        insertStep(poisoned, "BOGUS-NODE-OID", "ui", "USER_INTERACTION", StepState.WAITING_USER)
        setUpdatedAt(poisoned, T0 - 2_000_000) // oldest: claimed first
        val healthy = seedInstance(spec("wf-healthy", listOf(step("start", "START"), step("ui", "USER_INTERACTION"), step("end", "END")), emptyList()), "pausing")
        setUpdatedAt(healthy, T0 - 1_000_000)

        assertTrue(engine.runOnce())
        assertEquals("stopping", status(poisoned))
        assertEquals(1, attempts(poisoned))

        assertTrue(engine.runOnce()) // healthy is now the older one: not starved
        assertEquals("paused", status(healthy))

        assertTrue(engine.runOnce())
        assertTrue(engine.runOnce())
        assertEquals("errored", status(poisoned))
        assertEquals("errored", inst(poisoned).finalState)
        assertTrue(trace(poisoned).any { it.first == null && it.second == "ERRORED" && it.third!!.endsWith("(after 3 failed control-pass attempts)") })
    }

    @Test
    fun controlPassAttemptsResetsOnASuccessfulPass() {
        val s = spec("wf-i3", listOf(step("start", "START"), step("ui", "USER_INTERACTION"), step("end", "END")), emptyList())
        val id = seedInstance(s, "pausing", """{"controlPassAttempts":2}""")
        assertTrue(engine.runOnce())
        assertEquals("paused", status(id))
        assertEquals(0, attempts(id))

        accepted(engine.stop(id))
        insertStep(id, "BOGUS-NODE-OID", "ui", "USER_INTERACTION", StepState.WAITING_USER)
        assertTrue(engine.runOnce())
        assertEquals("stopping", status(id)) // recovering — not settled errored on the first blip
        assertEquals(1, attempts(id))
    }

    @Test
    fun givingUpOnAControlPassQuiescesNonTerminalStepRows() {
        val s = spec("wf-i4", listOf(step("start", "START"), step("act-bogus", "USER_INTERACTION"), step("act-live", "ACTION PROXY", actionCfg), step("end", "END")), emptyList(), ENV_SPECS)
        val id = seedInstance(s, "stopping")
        insertStep(id, "BOGUS-NODE-OID", "act-bogus", "USER_INTERACTION", StepState.WAITING_USER)
        insertStep(id, "wf-i4", "act-live", "ACTION PROXY", StepState.WAITING_ACTION) { copy(wakeAt = clock.nowMs) }

        repeat(3) { engine.runOnce() }

        assertEquals("errored", status(id))
        for (oid in listOf("act-bogus", "act-live")) {
            val r = row(id, oid)!!
            assertEquals(StepState.ERRORED, r.state, oid)
            assertNull(r.wakeAt, oid) // no wake_at survives on a terminal instance
        }
    }

    // ── DIVERGENCE (Solo v1): a step-level-paused screen never hangs Stop / Abort / resume ──

    private fun stepPaused(): String {
        val id = start(uiOnly)
        submit(id, "ui", com.trajectorypro.solo.engine.core.UserAction("pause"))
        assertEquals(StepState.PAUSED, state(id, "ui"))
        return id
    }

    @Test
    fun divergenceStopOverAStepPausedScreenSettlesStopped() {
        val id = stepPaused()
        accepted(engine.stop(id))
        pump()
        assertEquals("stopped", status(id))
        assertEquals(StepState.CANCELLED, state(id, "ui"))
        assertEquals("stopped", store.transaction { stepRuns(id) }.single { it.stepOid == "ui" }.result)
    }

    @Test
    fun divergenceInstanceResumeRestoresAStepPausedScreenToWaitingUserThenStopSettles() {
        val id = stepPaused()
        accepted(engine.pause(id)); pump()
        assertEquals("paused", status(id))
        accepted(engine.resume(id)); pump()
        assertEquals("running", status(id))
        val r = row(id, "ui")!!
        assertEquals(StepState.WAITING_USER, r.state)
        assertNull(r.wakeAt)
        assertEquals(listOf("ui"), engine.waitingSteps(id).map { it.stepOid })
        accepted(engine.stop(id)); pump()
        assertEquals("stopped", status(id))
    }

    @Test
    fun divergenceAbortOverAStepPausedScreenSettlesAborted() {
        val a = stepPaused()
        accepted(engine.abort(a)); pump()
        assertEquals("aborted", status(a))
        assertEquals(StepState.ABORTED, state(a, "ui"))
        val b = stepPaused()
        accepted(engine.pause(b)); pump()
        accepted(engine.resume(b)); pump()
        accepted(engine.abort(b)); pump()
        assertEquals("aborted", status(b))
        assertEquals(StepState.ABORTED, state(b, "ui"))
    }

    // ── WORKFLOW PROXY (Task 13) ──

    @Test
    fun deferredFailureInsideAChildContextReplaysThroughTheChildCatchAndBubblesUpToTheParent() {
        val child = childSpec(
            "ChildRef", "child-deferred-fail",
            listOf(
                stepL("c-start", "c-start", "START"),
                stepL("c-act", "c-act", "ACTION PROXY", """$actionCfg,"try_specifications":[{"mode":"ERROR","catch_id":"C1"}]"""),
                stepL("c-end", "c-end", "END"),
                stepL("c1", "c1", "CATCH", """"catch_id":"C1","output_parameter_specifications":[{"id":"Reason","target":"ChildCtx.Mode"}]"""),
                stepL("r1", "r1", "RETURN", ret("COMPLETE")),
            ),
            listOf(conn("c-start", "c-act"), conn("c-act", "c-end"), conn("c1", "r1")),
            """"value_property_specifications":[{"name":"ChildCtx","entries":[{"name":"Mode","value":""}]}]""",
        )
        val s = spec("wf-child-deferred-fail",
            listOf(stepL("start", "p-start", "START"), stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "proxy"), conn("proxy", "p-end")),
            "$ENV_SPECS,${children(child)}")
        // The reference defers the child's failure through applyActionTerminal while paused (v2); seeded directly.
        val id = seedInstance(s, "paused",
            """{"childActive":{"proxy":"child-deferred-fail"},"deferredFailures":[{"stepOid":"c-act","mode":"ERROR","message":"boom"}]}""")
        insertStep(id, "wf-child-deferred-fail", "proxy", "WORKFLOW PROXY", StepState.WAITING_ACTION)
        insertStep(id, "child-deferred-fail", "c-act", "ACTION PROXY", StepState.WAITING_ACTION)
        assertNull(row(id, "c1"))

        accepted(engine.resume(id))
        assertTrue(engine.runOnce())

        assertTrue(Triple<String?, String, String?>("c1", "COMPLETED", null) in trace(id))
        assertNull(row(id, "c1")) // cleaned up by cleanupCatchNetwork
        assertEquals(StepState.COMPLETED, state(id, "c-end"))
        assertEquals(StepState.COMPLETED, state(id, "proxy"))
        assertEquals(StepState.COMPLETED, state(id, "p-end"))
        assertEquals("completed", status(id))
        assertEquals(JsonArray(emptyList()), engineState(id)["deferredFailures"])
    }

    @Test
    fun critical3ChildVariantADeferredChildCompletionBubblesAllTheWayUpThroughCompleteChildWorkflow() {
        val child = childSpec(
            "ChildRef", "child-c3",
            listOf(stepL("c-start", "c-start", "START"), stepL("c-act", "c-act", "ACTION PROXY", actionCfg), stepL("c-end", "c-end", "END")),
            listOf(conn("c-start", "c-act"), conn("c-act", "c-end")),
        )
        val s = spec("wf-c3-child",
            listOf(stepL("start", "p-start", "START"), stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "proxy"), conn("proxy", "p-end")),
            children(child))
        val id = seedInstance(s, "resuming", """{"deferredRouting":["c-act"],"childActive":{"proxy":"child-c3"}}""")
        insertStep(id, "wf-c3-child", "proxy", "WORKFLOW PROXY", StepState.WAITING_ACTION)
        insertStep(id, "child-c3", "c-act", "ACTION PROXY", StepState.COMPLETED) { copy(completedAt = clock.nowMs) }

        assertTrue(engine.runOnce())
        assertEquals(StepState.COMPLETED, state(id, "c-end"))
        assertEquals(StepState.COMPLETED, state(id, "proxy")) // completeChildWorkflow ran — not stuck WAITING_ACTION
        assertEquals(StepState.COMPLETED, state(id, "p-end"))
        assertEquals("completed", status(id))
        assertEquals(emptyMap<String, String>(), childActiveOf(engineState(id)))
    }

    private val ctrlChildSpec = spec("wf-ctrl-child",
        listOf(stepL("start", "p-start", "START"), stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
        listOf(conn("p-start", "proxy"), conn("proxy", "p-end")),
        children(childSpec("ChildRef", "child-ctrl",
            listOf(stepL("c-start", "c-start", "START"), stepL("c-form", "c-form", "USER_INTERACTION"), stepL("c-end", "c-end", "END")),
            listOf(conn("c-start", "c-form"), conn("c-form", "c-end")))))

    private fun seedActiveChild(): String {
        val id = start(ctrlChildSpec)
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))
        assertNull(row(id, "proxy")!!.actionInstanceId) // a proxy row, never an action step
        assertEquals(StepState.WAITING_USER, state(id, "c-form"))
        return id
    }

    @Test
    fun pauseOverAnInstanceWithAnActiveChildLeavesProxyAndChildStepUntouchedAndSettlesPaused() {
        val id = seedActiveChild()
        accepted(engine.pause(id))
        pump()
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))
        assertEquals(StepState.WAITING_USER, state(id, "c-form"))
        assertEquals("paused", status(id))
    }

    @Test
    fun abortOverAnInstanceWithAnActiveChildAbortsBothTheProxyRowAndTheChildStep() {
        val id = seedActiveChild()
        accepted(engine.abort(id))
        pump()
        assertEquals(StepState.ABORTED, state(id, "proxy"))
        assertEquals(StepState.ABORTED, state(id, "c-form"))
        val t = trace(id)
        assertTrue(Triple<String?, String, String?>("proxy", "ABORTED", null) in t)
        assertTrue(Triple<String?, String, String?>("c-form", "ABORTED", null) in t)
        assertEquals("aborted", status(id))
    }

    @Test
    fun stopOverAnInstanceWithAnActiveChildCancelsTheChildFormAndTheProxyRowAndSettlesStopped() {
        val id = seedActiveChild()
        accepted(engine.stop(id))
        pump()
        assertEquals(StepState.CANCELLED, state(id, "c-form"))
        assertEquals(StepState.CANCELLED, state(id, "proxy"))
        val i = inst(id)
        assertEquals("stopped", i.status)
        assertEquals("stopped", i.finalState)
        assertNotNull(i.endedAt)
        assertEquals(emptyMap<String, String>(), childActiveOf(i.engineState))
        assertFalse(trace(id).any { it.second == "CANCELLED" })
    }

    @Test
    fun stopOverNestedChildWorkflowsCancelsBottomUpUntilTheInstanceSettlesStopped() {
        val grand = childSpec("GrandRef", "grand-stop-nested",
            listOf(stepL("g-start", "g-start", "START"), stepL("g-form", "g-form", "USER_INTERACTION"), stepL("g-end", "g-end", "END")),
            listOf(conn("g-start", "g-form"), conn("g-form", "g-end")))
        val mid = childSpec("ChildRef", "child-stop-nested",
            listOf(stepL("c-start", "c-start", "START"), stepL("GrandRef", "c-proxy", "WORKFLOW PROXY"), stepL("c-end", "c-end", "END")),
            listOf(conn("c-start", "c-proxy"), conn("c-proxy", "c-end")),
            children(grand))
        val id = start(spec("wf-stop-nested",
            listOf(stepL("start", "p-start", "START"), stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "proxy"), conn("proxy", "p-end")),
            children(mid)))
        assertEquals(StepState.WAITING_ACTION, state(id, "proxy"))
        assertEquals(StepState.WAITING_ACTION, state(id, "c-proxy"))
        assertEquals(StepState.WAITING_USER, state(id, "g-form"))

        accepted(engine.stop(id))
        pump()
        assertEquals(StepState.CANCELLED, state(id, "g-form"))
        assertEquals(StepState.CANCELLED, state(id, "c-proxy"))
        assertEquals(StepState.CANCELLED, state(id, "proxy"))
        assertEquals("stopped", status(id))
        assertEquals("stopped", inst(id).finalState)
        assertEquals(emptyMap<String, String>(), childActiveOf(engineState(id)))
    }

    @Test
    fun stopOverAProxyRowWithNoChildActiveEntryCancelsItOutrightAndSettlesStopped() {
        val s = spec("wf-stop-no-link",
            listOf(stepL("start", "p-start", "START"), stepL("ChildRef", "proxy", "WORKFLOW PROXY"), stepL("end", "p-end", "END")),
            listOf(conn("p-start", "proxy"), conn("proxy", "p-end")))
        val id = seedInstance(s, "stopping")
        insertStep(id, "wf-stop-no-link", "proxy", "WORKFLOW PROXY", StepState.WAITING_ACTION)
        assertTrue(engine.runOnce())
        assertEquals(StepState.CANCELLED, state(id, "proxy"))
        assertEquals("stopped", status(id))
        assertEquals("stopped", inst(id).finalState)
    }
}
