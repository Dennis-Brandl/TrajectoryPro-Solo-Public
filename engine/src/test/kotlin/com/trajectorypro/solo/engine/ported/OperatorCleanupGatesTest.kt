package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.InstanceStatus
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.UserAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/operator-cleanup-gates.test.ts (spec 2026-11-06 §5.4): the running-like
 * gates admit stopping_cleanup / aborting_cleanup. Instances are seeded directly in the cleanup status.
 *
 * Not ported: "action is invoked in aborting_cleanup" (v2 — v1 never invokes an action).
 */
internal class OperatorCleanupGatesTest : ControlTestBase() {

    private val scriptSpec = spec("wf-oc-script", listOf(step("s", "START"), step("sc", "SCRIPT", """"script_config":{"source":""}"""), step("e", "END")), chain("s", "sc", "e"))

    @Test
    fun constantsRunningLikeIsRunningPlusBothCleanupStatusesOnly() {
        assertEquals(setOf("running", "stopping_cleanup", "aborting_cleanup"), InstanceStatus.RUNNING_LIKE)
        for (s in listOf("stopping", "aborting", "paused", "pausing", "resuming", "stopped")) assertFalse(InstanceStatus.isRunningLike(s))
    }

    @Test
    fun readyStepActivatesInStoppingCleanup() {
        val id = seedInstance(scriptSpec, "stopping_cleanup")
        insertStep(id, "wf-oc-script", "sc", "SCRIPT", StepState.READY)
        pump()
        assertEquals(StepState.COMPLETED, state(id, "sc"))
    }

    @Test
    fun stoppingInstanceStillDoesNotActivateReadyRows() {
        val id = seedInstance(scriptSpec, "stopping")
        insertStep(id, "wf-oc-script", "sc", "SCRIPT", StepState.READY)
        pump()
        // The control pass cancels READY rows of a stopping instance; they are never activated.
        assertEquals(StepState.CANCELLED, state(id, "sc"))
    }

    @Test
    fun pilotSubmitIsAcceptedInStoppingCleanup() {
        val ui = spec("wf-oc-ui", listOf(step("s", "START"), step("ui", "USER_INTERACTION"), step("e", "END")), chain("s", "ui", "e"))
        val id = seedInstance(ui, "stopping_cleanup")
        insertStep(id, "wf-oc-ui", "ui", "USER_INTERACTION", StepState.WAITING_USER)
        submit(id, "ui", UserAction("button_press", buttonOutput = "done"))
        assertEquals(StepState.COMPLETED, state(id, "ui"))
    }

    private val timerSpec = spec("wf-oc-gate", listOf(step("s", "START"), step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":5}"""), step("e", "END")),
        chain("s", "g", "e"), """"schemaVersion":"5.0"""")

    private fun parkedTimerGate(): String {
        val id = seedInstance(timerSpec, "running")
        insertStep(id, "wf-oc-gate", "g", "GATE", StepState.READY)
        pump()
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
        return id
    }

    private fun setStatus(id: String, s: String) = store.transaction { updateInstance(instance(id)!!.copy(status = s)) }

    @Test
    fun gatePollsInStoppingCleanup() {
        val id = parkedTimerGate()
        setStatus(id, "stopping_cleanup")
        advance(6)
        pump()
        assertEquals(StepState.COMPLETED, state(id, "g"))
    }

    @Test
    fun forceCompleteIsAcceptedInStoppingCleanup() {
        val id = parkedTimerGate()
        setStatus(id, "stopping_cleanup")
        accepted(engine.forceComplete(id, row(id, "g")!!.id, actor = "U"))
        assertEquals(StepState.COMPLETED, state(id, "g"))
    }

    @Test
    fun pauseIsRefusedFromStoppingCleanup() {
        val id = seedInstance(scriptSpec, "stopping_cleanup")
        assertEquals("RUNTIME_INVALID_STATE", rejected(engine.pause(id)))
    }
}
