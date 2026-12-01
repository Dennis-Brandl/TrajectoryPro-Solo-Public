package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of the non-HTTP cases of MissionEngine/test/submit.test.ts (C.4.3 submission, C.1.6
 * paused-submit-held), plus the Solo Stop-from-a-step entry point (C.7.3, the reference's
 * `POST /api/assignments/:id/stop` minus its claim check).
 *
 * Not ported (no multi-user — assignments / claims): the four "submitUserAction: claim guard" cases
 * (NOT_CLAIMANT ×3, the happy path with claim + assignment reconcile).
 */
internal class SubmitTest : ControlTestBase() {

    private val uiSpec = spec("wf-ui", listOf(
        step("s1", "START"),
        step("ui", "USER_INTERACTION", """"form_layout_config":[{"deviceType":"phone","canvasWidth":390,"canvasHeight":844,"elements":[""" +
            """{"type":"textInput","x":0,"y":0,"width":300,"height":40,"fieldName":"name","label":"Name","outputParameter":"Response.Name"},""" +
            """{"type":"button","x":0,"y":60,"width":300,"height":40,"label":"Submit","outputValue":"done"}]}],"output_parameter_specifications":[{"id":"Response.Name","target":"Response.Name"}]"""),
        step("e1", "END"),
    ), chain("s1", "ui", "e1"))

    private val done = UserAction("button_press", buttonOutput = "done")
    private fun withName(n: String) = UserAction("button_press", buttonOutput = "done", formValues = mapOf("name" to JsonPrimitive(n)))

    @Test
    fun userInteractionParksAndSubmitCompletesWithAfterAction() {
        val id = start(uiSpec)
        assertEquals(StepState.WAITING_USER, state(id, "ui"))
        assertTrue(Triple("ui", "EXECUTING", null) in trace(id))
        submit(id, "ui", withName("Alice"), 7)
        assertEquals(StepState.COMPLETED, state(id, "ui"))
        assertEquals(7, store.transaction { trace(id) }.single { it.stepOid == "ui" && it.state == "COMPLETED" }.afterAction)
        assertEquals("completed", status(id))
        assertEquals("Alice", prop(id, "Response.Name"))
    }

    @Test
    fun submitAgainstAStepThatIsNotParkedIsNotExecuting() {
        val id = start(spec("wf-non-parked", listOf(step("s1", "START"), step("m1", "MATH"), step("ui", "USER_INTERACTION"), step("e1", "END")), chain("s1", "m1", "ui", "e1")))
        assertEquals("running", status(id))
        assertEquals(StepState.COMPLETED, state(id, "m1"))
        val r = engine.submit(id, "m1", UserAction("submit"), 0) as SubmitOutcome.Rejected
        assertEquals("Step m1 is not EXECUTING", r.message)
    }

    @Test
    fun c1AScriptFailureDiscoveredMidPumpSettlesErroredAndIsNeverOverwritten() {
        val id = start(spec("wf-c1-probe", listOf(step("s1", "START"), step("ui", "USER_INTERACTION"), step("bad", "SCRIPT", THROW), step("good", "MATH"), step("e1", "END")),
            listOf(conn("s1", "ui"), conn("ui", "bad"), conn("ui", "good"), conn("bad", "e1"), conn("good", "e1"))))
        assertEquals(StepState.WAITING_USER, state(id, "ui"))
        submit(id, "ui")
        assertEquals("errored", status(id))
        assertEquals("errored", inst(id).finalState)
        assertEquals(StepState.ERRORED, state(id, "bad"))
        assertEquals(1, trace(id).count { it.second == "ERRORED" })
    }

    @Test
    fun submitWhilePausedCompletesTheStepHoldsRoutingAndResumeContinues() {
        val id = start(uiSpec)
        accepted(engine.pause(id))
        pump()
        assertEquals("paused", status(id))

        submit(id, "ui", withName("Alice"))
        pump()
        assertEquals(StepState.COMPLETED, state(id, "ui"))
        assertNull(row(id, "e1"))
        assertEquals("paused", status(id))
        assertEquals("Alice", prop(id, "Response.Name"))

        accepted(engine.resume(id))
        pump()
        assertEquals("completed", status(id))
    }

    @Test
    fun submitWhilePausingIsAlsoHeldUntilResume() {
        val id = start(uiSpec)
        accepted(engine.pause(id)) // 'pausing' until the control pass runs
        submit(id, "ui", done)
        assertEquals(StepState.COMPLETED, state(id, "ui"))
        assertNull(row(id, "e1"))
        pump()
        accepted(engine.resume(id))
        pump()
        assertEquals("completed", status(id))
    }

    @Test
    fun aFailActionWhilePausedIsStillRefusedWithNotRunning() {
        val id = start(uiSpec)
        store.transaction { updateInstance(instance(id)!!.copy(status = "paused")) }
        assertEquals("NOT_RUNNING", rejected(engine.submit(id, "ui", UserAction("fail", failureMode = "ERROR", error = "x"), 0)))
        assertEquals(StepState.WAITING_USER, state(id, "ui"))
    }

    @Test
    fun submitOnAStoppingInstanceStillIsNotRunning() {
        val id = start(uiSpec)
        store.transaction { updateInstance(instance(id)!!.copy(status = "stopping")) }
        assertEquals("NOT_RUNNING", rejected(engine.submit(id, "ui", done, 0)))
    }

    @Test
    fun pauseParksAStepAsPausedResumeRestoresItsExactParkState() {
        val id = start(uiSpec)
        submit(id, "ui", UserAction("pause"))
        assertEquals(StepState.PAUSED, state(id, "ui"))
        submit(id, "ui", UserAction("resume"))
        assertEquals(StepState.WAITING_USER, state(id, "ui"))
        assertTrue(Triple("ui", "PAUSED", null) in trace(id))
        submit(id, "ui", done, 1)
        assertEquals("completed", status(id))
    }

    private val resBlockSpec = spec("wf-res-block", listOf(
        step("s1", "START"), step("p1", "PARALLEL"),
        step("branch-a", "USER_INTERACTION", """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Lock"},{"command_type":"Release","resource_name":"Lock"}]"""),
        step("branch-b", "SCRIPT", """"script_config":{"source":"output.b = 'done';"},"output_parameter_specifications":[{"id":"b","target":"Result.B"}],""" +
            """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Lock"},{"command_type":"Release","resource_name":"Lock"}]"""),
        step("wa", "WAIT ALL"), step("e1", "END"),
    ), listOf(conn("s1", "p1"), conn("p1", "branch-a"), conn("p1", "branch-b"), conn("branch-a", "wa"), conn("branch-b", "wa"), conn("wa", "e1")),
        """"resource_property_specifications":[{"name":"Lock","resource_type":"binary exclusive use"}]""")

    @Test
    fun aResourceBlockRecordsAWaitingTraceAndStaysReadyReleasingReActivatesIt() {
        val id = start(resBlockSpec)
        assertEquals(StepState.WAITING_USER, state(id, "branch-a"))
        assertEquals(StepState.READY, state(id, "branch-b"))
        assertTrue(Triple("branch-b", "WAITING", null) in trace(id))
        assertNotNull((engineState(id)["blockedOnResources"] as JsonObject)["branch-b"])

        submit(id, "branch-a")

        assertEquals(StepState.COMPLETED, state(id, "branch-b"))
        assertEquals(listOf("WAITING", "COMPLETED"), trace(id).filter { it.first == "branch-b" }.map { it.second })
        assertEquals("completed", status(id))
        assertEquals("done", prop(id, "Result.B"))
        assertNull((engineState(id)["blockedOnResources"] as JsonObject)["branch-b"])
    }

    @Test
    fun i3AGrantProducedByAnEarlierCommandInABlockingActivationListIsFlushedNotStranded() {
        val s = spec("wf-i3-grant-strand", listOf(
            step("s1", "START"), step("p1", "PARALLEL"),
            step("holder", "MATH", """"resource_command_specifications":[{"command_type":"Acquire","resource_name":"Lock"}]"""),
            step("receiver", "MATH", """"resource_command_specifications":[{"command_type":"Receive","resource_name":"Chan","target":"Result.Data"}]"""),
            step("filler1", "MATH"), step("filler2", "MATH"),
            step("sender", "SCRIPT", """"script_config":{"source":"output.ok = 'yes';"},"output_parameter_specifications":[{"id":"ok","target":"Result.Sent"}],""" +
                """"resource_command_specifications":[{"command_type":"Send","resource_name":"Chan"},{"command_type":"Acquire","resource_name":"Lock"}]"""),
            step("wa", "WAIT ALL"), step("e1", "END"),
        ), listOf(conn("s1", "p1"), conn("p1", "holder"), conn("p1", "receiver"), conn("p1", "filler1"), conn("filler1", "filler2"), conn("filler2", "sender"),
            conn("holder", "wa"), conn("receiver", "wa"), conn("sender", "wa"), conn("wa", "e1")),
            """"resource_property_specifications":[{"name":"Chan","resource_type":"sync"},{"name":"Lock","resource_type":"binary exclusive use"}]""")
        val id = start(s)
        assertEquals(StepState.COMPLETED, state(id, "receiver"))
        val t = trace(id)
        assertTrue(Triple("receiver", "WAITING", null) in t)
        assertTrue(Triple("receiver", "COMPLETED", null) in t)
        assertEquals("completed", status(id))
    }

    @Test
    fun m5APermanentlyResourceBlockedInstanceDoesNotStarveAHealthyInstanceBehindIt() {
        val blocked = engine.createInstance(resBlockSpec, emptyMap())
        clock.advance(2)
        val chainOids = listOf("m1", "m2", "m3", "m4", "m5", "m6")
        val healthy = engine.createInstance(spec("wf-linear-m5", listOf(step("s1", "START")) + chainOids.map { step(it, "MATH") } + step("e1", "END"),
            chain("s1", *chainOids.toTypedArray(), "e1")), emptyMap())
        repeat(30) { engine.runOnce() }
        assertEquals("completed", status(healthy))
        assertEquals("running", status(blocked))
        assertEquals(StepState.READY, state(blocked, "branch-b"))
    }

    @Test
    fun i2ReleaseAndResumeRunAtDequeueTimeNotCompletionTime() {
        val fixture = Json.parseToJsonElement(javaClass.classLoader.getResource("conformance/resources/res-binary-002-exclusive-wait.json")!!.readText()) as JsonObject
        val id = start(fixture["workflow"]!!)
        assertEquals("completed", status(id))
        assertEquals("done", prop(id, "Result.A"))
        assertEquals("done", prop(id, "Result.B"))
        assertEquals(listOf(
            Triple("start", "COMPLETED", null), Triple("parallel", "COMPLETED", null), Triple("branch-a", "COMPLETED", null),
            Triple("branch-b", "WAITING", null), Triple("branch-b", "COMPLETED", null), Triple("wait", "COMPLETED", null), Triple("end", "COMPLETED", null),
        ), trace(id))
    }

    @Test
    fun autoNumberingTwoSequentialUiStepsCarryAfterAction0Then1() {
        val id = start(spec("wf-two-ui-a", listOf(step("s1", "START"), step("ui1", "USER_INTERACTION"), step("ui2", "USER_INTERACTION"), step("e1", "END")), chain("s1", "ui1", "ui2", "e1")))
        submit(id, "ui1", UserAction("submit"), null)
        fun afterOf(oid: String) = store.transaction { trace(id) }.single { it.stepOid == oid && it.state == "COMPLETED" }.afterAction
        assertEquals(0, afterOf("ui1"))
        assertEquals(StepState.WAITING_USER, state(id, "ui2"))
        submit(id, "ui2", UserAction("submit"), null)
        assertEquals(1, afterOf("ui2"))
        assertEquals("completed", status(id))
    }

    @Test
    fun numericActionIndexIsStillHonored() {
        val id = start(uiSpec)
        submit(id, "ui", UserAction("submit"), 5)
        assertEquals(5, store.transaction { trace(id) }.single { it.stepOid == "ui" && it.state == "COMPLETED" }.afterAction)
    }

    // ── C.7.3 Stop from a step (Solo entry point) ──

    private val stopSpec = spec("wf-stop-step", listOf(
        step("s1", "START"),
        step("ui", "USER_INTERACTION", """"button_bar":{"format":"fixed"},"allow_stop":true"""),
        step("plain", "USER_INTERACTION", """"allow_stop":true"""),
        step("e1", "END"),
    ), listOf(conn("s1", "ui"), conn("s1", "plain"), conn("ui", "e1")))

    @Test
    fun stopFromAStepRecordsTheStepOnTheControlEventAndStopsTheWorkflow() {
        val id = start(stopSpec)
        assertEquals("STOP_NOT_ALLOWED", rejected(engine.stopFromStep(id, row(id, "plain")!!.id)))
        assertEquals("STEP_NOT_FOUND", rejected(engine.stopFromStep(id, "nope")))
        accepted(engine.stopFromStep(id, row(id, "ui")!!.id, reason = "jam", actor = JANE))
        val ev = store.transaction { controlEvents(id) }.single()
        assertEquals(listOf("stop", "ui", "ui", JANE, "jam"), listOf(ev.verb, ev.stepOid, ev.stepName, ev.actorLoginName, ev.reason))
        assertEquals("NOT_RUNNING", rejected(engine.stopFromStep(id, row(id, "ui")!!.id)))
        pump()
        assertEquals("stopped", status(id))
    }

    @Test
    fun stopFromAStepRefusedWhilePausedOrForANonWaitingStep() {
        val id = start(stopSpec)
        val ui = row(id, "ui")!!.id
        submit(id, "ui", UserAction("pause"))
        assertEquals("STEP_NOT_WAITING", rejected(engine.stopFromStep(id, ui)))
        submit(id, "ui", UserAction("resume"))
        accepted(engine.pause(id))
        assertEquals("NOT_RUNNING", rejected(engine.stopFromStep(id, ui)))
    }
}
