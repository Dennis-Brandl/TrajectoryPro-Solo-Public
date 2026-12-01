package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Final review items 5 and 6: while a unit of work holds an instance (here: a SCRIPT running
 * inside the unit's store transaction), submit / back / forceComplete are rejected INSTANCE_BUSY
 * (not NOT_RUNNING), and the engine's public reads do not wait for the running transaction.
 */
internal class BusyInstanceTest : EngineTestBase() {
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)

    override fun scripts(): ScriptRunner = object : ScriptRunner by GraalScriptRunner() {
        private val inner = GraalScriptRunner()
        override fun runOneShot(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?): ScriptResult<Map<String, String?>> {
            if ("BLOCK" in source) { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
            return inner.runOneShot(source, inputs, outputSpecIds)
        }
        override fun runRepeating(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?, stateJson: String): ScriptResult<RepeatingRun> =
            inner.runRepeating(source, inputs, outputSpecIds, stateJson)
        override fun runGate(source: String, inputs: LinkedHashMap<String, String>): ScriptResult<Boolean> = inner.runGate(source, inputs)
    }

    private val spec = wf(
        "wf-busy",
        listOf(
            step("s", "START"), step("ui", "USER_INTERACTION"),
            step("slow", "SCRIPT", """"script_config":{"source":"var BLOCK = 1;"}"""),
            step("ui2", "USER_INTERACTION"), step("e", "END"),
        ),
        listOf(conn("s", "ui"), conn("ui", "slow"), conn("slow", "ui2"), conn("ui2", "e")),
    )

    @Test
    fun aLockedInstanceRejectsInstanceBusyAndPublicReadsDoNotWait() {
        val id = run(spec)
        val uiRow = row(id, "ui")!!.id
        // The operator submits 'ui'; the cascade then runs the slow SCRIPT inside the submit's transaction.
        val worker = Thread { engine.submit(id, "ui", UserAction("submit")) }
        worker.start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the script started")

            // Reads served from committed state while the writer is still inside its transaction.
            assertEquals("running", engine.instance(id)!!.status)
            assertEquals(listOf("ui"), engine.waitingSteps(id).map { it.stepOid }, "the uncommitted completion is not visible")
            engine.properties(id); engine.nextWakeAt(); engine.resourceRegistry()

            val s = engine.submit(id, "ui", UserAction("submit"))
            assertEquals(INSTANCE_BUSY, (s as SubmitOutcome.Rejected).code)
            assertEquals(INSTANCE_BUSY, (engine.back(id, uiRow) as SubmitOutcome.Rejected).code)
            assertEquals(INSTANCE_BUSY, (engine.forceComplete(id, uiRow) as SubmitOutcome.Rejected).code)
        } finally {
            release.countDown()
            worker.join(10_000)
        }
        engine.pumpUntilQuiet()
        assertEquals(listOf("ui2"), engine.waitingSteps(id).map { it.stepOid })
    }
}
